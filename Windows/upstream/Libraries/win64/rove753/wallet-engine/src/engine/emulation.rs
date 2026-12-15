//! Toncenter Emulate API request construction and response parsing.

use std::collections::HashMap;
use std::str::FromStr;

use num_bigint::BigUint;
use serde::Deserialize;
use ton::ton_core::types::TonAddress;

use crate::domain::bounded_diagnostic;
use crate::transport::build_toncenter_url;
use crate::types::Boc;
use crate::{
    Base64Hash, DomainError, ErrorCategory, ErrorCode, HttpHeader, HttpMethod, HttpRequest,
    HttpRequestId, NonEmptyString, RetryAdvice, SendEmulation, SendEmulationAction,
    SendEmulationTransaction, TonAddressString, UnsignedDecimalString, WalletClientConfig,
    WalletClientError,
};

#[derive(Debug)]
pub(super) struct EvaluatedEmulation {
    pub(super) summary: SendEmulation,
    pub(super) wallet_succeeded: bool,
    pub(super) compute_exit_code: Option<i32>,
    pub(super) action_result_code: Option<i32>,
    /// The root wallet transaction's message delivery, when its counters are usable.
    pub(super) delivery: Option<RootDelivery>,
    /// The length of the root wallet transaction's `out_msgs` list, when it is
    /// a list: one entry for each outgoing message the wallet created.
    pub(super) out_messages: Option<usize>,
    /// The root wallet transaction's fee components, when all of them are usable.
    pub(super) composition: Option<RootComposition>,
    /// The root wallet transaction's forwarding fees, when both are usable.
    pub(super) forwarding: Option<RootForwarding>,
}

impl EvaluatedEmulation {
    /// How the root wallet transaction delivered `messages` outgoing messages.
    ///
    /// The action counters decide when they are usable; only otherwise does
    /// the length of the root's `out_msgs` list. `None` means that neither
    /// records the delivery, never that nothing was created.
    pub(super) fn message_creation(&self, messages: usize) -> Option<MessageCreation> {
        let creation = if let Some(delivery) = self.delivery {
            if delivery.created_all(messages) {
                MessageCreation::Every
            } else if delivery.skipped_all(messages) {
                MessageCreation::Nothing
            } else {
                MessageCreation::Partial
            }
        } else {
            match self.out_messages? {
                created if created == messages => MessageCreation::Every,
                0 => MessageCreation::Nothing,
                _ => MessageCreation::Partial,
            }
        };
        Some(creation)
    }
}

/// How the root wallet transaction delivered the requested outgoing messages.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) enum MessageCreation {
    /// It created every message and skipped none.
    Every,
    /// It created none of them.
    Nothing,
    /// Any other delivery, such as only some of the messages.
    Partial,
}

/// How the root wallet transaction's action phase handled its actions.
///
/// Read leniently from the answer: unusable counters leave this absent and
/// never change how the rest of the answer parses.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(super) struct RootDelivery {
    /// `tot_actions`: every action in the wallet's action list.
    pub(super) total_actions: u16,
    /// `skipped_actions`: actions skipped under send mode +2.
    pub(super) skipped_actions: u16,
    /// `msgs_created`: outgoing messages the action phase created.
    pub(super) messages_created: u16,
}

impl RootDelivery {
    /// Whether the wallet created each of `messages` outgoing messages and skipped none.
    pub(super) fn created_all(self, messages: usize) -> bool {
        usize::from(self.total_actions) == messages
            && usize::from(self.messages_created) == messages
            && self.skipped_actions == 0
    }

    /// Whether the wallet skipped each of `messages` outgoing messages and created none.
    pub(super) fn skipped_all(self, messages: usize) -> bool {
        usize::from(self.total_actions) == messages
            && usize::from(self.skipped_actions) == messages
            && self.messages_created == 0
    }
}

/// Root wallet transaction fee components that only a shortfall quote reads.
///
/// Read leniently from the answer, separately from [`RootDelivery`], so a
/// created operation keeps its fee even when one of these is unusable.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct RootComposition {
    /// `total_action_fees`; the protocol omits it when it is zero.
    pub(super) total_action_fees: BigUint,
    /// The compute phase's `gas_used`.
    pub(super) gas_used: BigUint,
    /// `storage_fees_collected`; zero only when the storage phase is absent.
    pub(super) storage_fees: BigUint,
}

/// Root wallet transaction forwarding fees, from which a preview prices the
/// wallet's spend on the messages that this transaction created.
///
/// Read leniently from the answer, separately from [`RootComposition`]: a
/// created operation needs neither its gas nor its storage fee. Whether the
/// values can price a message is decided where they are used.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) struct RootForwarding {
    /// `total_action_fees`: the forwarding fees' part that the action phase
    /// keeps; the protocol omits it when it is zero.
    pub(super) total_action_fees: BigUint,
    /// `total_fwd_fees`: the whole forwarding fees of the created messages,
    /// which includes the action fees; the protocol omits it when it is zero.
    pub(super) total_fwd_fees: BigUint,
}

/// Builds the Emulate API request; `mc_block_seqno` pins the emulated state
/// to that masterchain block, and `None` asks for the current state.
pub(super) fn build_emulation_request(
    config: &WalletClientConfig,
    id: HttpRequestId,
    signed_boc: &Boc,
    mc_block_seqno: Option<u32>,
) -> Result<HttpRequest, WalletClientError> {
    let body = serde_json::to_vec(&serde_json::json!({
        "boc": signed_boc,
        "ignore_chksig": true,
        "include_code_data": false,
        "include_address_book": false,
        "include_metadata": false,
        "with_actions": true,
        "mc_block_seqno": mc_block_seqno,
    }))
    .map_err(|_| WalletClientError::StateUnavailable)?;

    Ok(HttpRequest {
        id,
        method: HttpMethod::Post,
        url: build_toncenter_url(config, &["api", "emulate", "v1", "emulateTrace"], &[])?,
        headers: vec![
            HttpHeader {
                name: "Accept".to_owned(),
                value: "application/json".to_owned(),
            },
            HttpHeader {
                name: "Content-Type".to_owned(),
                value: "application/json".to_owned(),
            },
        ],
        body,
        timeout_ms: config.providers.request_timeout_ms,
    })
}

pub(super) fn parse_emulation(
    body: &[u8],
    expected_source: &TonAddressString,
) -> Result<EvaluatedEmulation, DomainError> {
    let response: EmulateTraceResponse =
        serde_json::from_slice(body).map_err(|error| invalid_response(error.to_string()))?;

    let wallet = response
        .transactions
        .get(&response.trace.tx_hash)
        .ok_or_else(|| invalid_response("emulation trace root transaction is missing"))?;

    let wallet_address = TonAddress::from_str(&wallet.account)
        .map_err(|error| invalid_response(format!("invalid emulated wallet address: {error}")))?;

    if &wallet_address != expected_source.as_address() {
        return Err(invalid_response(
            "emulation trace root belongs to another account",
        ));
    }

    let wallet_fees = parse_nanograms(&wallet.total_fees, "wallet transaction fees")?;
    let trace_fees =
        response
            .transactions
            .values()
            .try_fold(BigUint::default(), |total, transaction| {
                parse_nanograms(&transaction.total_fees, "trace transaction fees").map(|fees| {
                    #[allow(
                        clippy::arithmetic_side_effects,
                        reason = "BigUint addition cannot overflow"
                    )]
                    let total = total + fees;
                    total
                })
            })?;

    #[allow(
        clippy::as_conversions,
        reason = "usize fits into u64 on every supported Rust target"
    )]
    let transaction_count = response.transactions.len() as u64;

    let actions = response
        .actions
        .into_iter()
        .map(parse_action)
        .collect::<Result<Vec<_>, _>>()?;

    let mut transactions = response
        .transactions
        .iter()
        .map(|(hash, transaction)| {
            let account =
                TonAddressString::try_from(transaction.account.clone()).map_err(|error| {
                    invalid_response(format!("invalid emulated transaction account: {error}"))
                })?;
            let is_root = hash == &response.trace.tx_hash;
            Ok(SendEmulationTransaction {
                account,
                succeeded: transaction_succeeded(transaction, is_root),
                is_root,
            })
        })
        .collect::<Result<Vec<_>, DomainError>>()?;
    transactions.sort_by(|left, right| {
        right
            .is_root
            .cmp(&left.is_root)
            .then_with(|| left.account.as_str().cmp(right.account.as_str()))
    });

    let wallet_succeeded = transaction_succeeded(wallet, true);

    let trace_succeeded = response
        .transactions
        .values()
        .all(|transaction| transaction_succeeded(transaction, false))
        && actions.iter().all(|action| action.succeeded);

    Ok(EvaluatedEmulation {
        summary: SendEmulation {
            mc_block_seqno: response.mc_block_seqno,
            wallet_fees_nanograms: wallet_fees.into(),
            trace_fees_nanograms: trace_fees.into(),
            transaction_count,
            actions,
            transactions,
            trace_succeeded,
            is_incomplete: response.is_incomplete,
        },
        wallet_succeeded,
        compute_exit_code: wallet
            .description
            .compute_ph
            .as_ref()
            .and_then(|phase| phase.exit_code),
        action_result_code: wallet
            .description
            .action
            .as_ref()
            .and_then(|phase| phase.result_code),
        delivery: root_delivery(&wallet.description),
        out_messages: wallet.out_msgs.as_array().map(Vec::len),
        composition: root_composition(&wallet.description),
        forwarding: root_forwarding(&wallet.description),
    })
}

fn root_delivery(description: &EmulatedTransactionDescription) -> Option<RootDelivery> {
    let action = description.action.as_ref()?;
    let count = |value: &serde_json::Value| u16::try_from(&lenient_unsigned(value)?).ok();
    Some(RootDelivery {
        total_actions: count(&action.tot_actions)?,
        skipped_actions: count(&action.skipped_actions)?,
        messages_created: count(&action.msgs_created)?,
    })
}

fn root_composition(description: &EmulatedTransactionDescription) -> Option<RootComposition> {
    let action = description.action.as_ref()?;
    let compute = description.compute_ph.as_ref()?;
    Some(RootComposition {
        total_action_fees: maybe_nanograms(&action.total_action_fees)?,
        gas_used: lenient_unsigned(&compute.gas_used)?,
        storage_fees: match &description.storage_ph {
            // `storage_ph:(Maybe TrStoragePhase)` absent: nothing was collected.
            serde_json::Value::Null => BigUint::default(),
            serde_json::Value::Object(phase) => {
                lenient_unsigned(phase.get("storage_fees_collected")?)?
            }
            serde_json::Value::Bool(_)
            | serde_json::Value::Number(_)
            | serde_json::Value::String(_)
            | serde_json::Value::Array(_) => return None,
        },
    })
}

fn root_forwarding(description: &EmulatedTransactionDescription) -> Option<RootForwarding> {
    let action = description.action.as_ref()?;
    Some(RootForwarding {
        total_action_fees: maybe_nanograms(&action.total_action_fees)?,
        total_fwd_fees: maybe_nanograms(&action.total_fwd_fees)?,
    })
}

/// Reads a `(Maybe Grams)` fee that the protocol stores only when nonzero:
/// an absent or `null` value is zero, any other value reads as
/// [`lenient_unsigned`] does.
fn maybe_nanograms(value: &serde_json::Value) -> Option<BigUint> {
    if value.is_null() {
        Some(BigUint::default())
    } else {
        lenient_unsigned(value)
    }
}

/// Reads a nonnegative integer that Toncenter encodes as a JSON number or as
/// a canonical decimal string; any other value is unusable.
fn lenient_unsigned(value: &serde_json::Value) -> Option<BigUint> {
    match value {
        serde_json::Value::Number(number) => number.as_u64().map(BigUint::from),
        serde_json::Value::String(text) => UnsignedDecimalString::try_from(text.as_str())
            .ok()
            .map(UnsignedDecimalString::into_biguint),
        serde_json::Value::Null
        | serde_json::Value::Bool(_)
        | serde_json::Value::Array(_)
        | serde_json::Value::Object(_) => None,
    }
}

pub(super) fn is_message_not_accepted(error: &DomainError) -> bool {
    let diagnostic = error.developer_message.to_ascii_lowercase();
    diagnostic.contains("external message") && diagnostic.contains("not accepted")
}

fn parse_action(action: RawEmulationAction) -> Result<SendEmulationAction, DomainError> {
    let accounts = action
        .accounts
        .into_iter()
        .map(|account| {
            TonAddressString::try_from(account).map_err(|error| {
                invalid_response(format!("invalid emulation action account: {error}"))
            })
        })
        .collect::<Result<Vec<_>, _>>()?;

    let transaction_hashes = action
        .transactions
        .into_iter()
        .map(|hash| {
            Base64Hash::try_from(hash).map_err(|error| {
                invalid_response(format!(
                    "invalid emulation action transaction hash: {error}"
                ))
            })
        })
        .collect::<Result<Vec<_>, _>>()?;

    let details_json = serde_json::to_string(&action.details)
        .map_err(|error| invalid_response(format!("invalid emulation action details: {error}")))?;

    Ok(SendEmulationAction {
        action_id: Base64Hash::try_from(action.action_id)
            .map_err(|error| invalid_response(format!("invalid emulation action id: {error}")))?,
        kind: NonEmptyString::try_from(action.kind)
            .map_err(|_| invalid_response("emulation action type is empty"))?,
        succeeded: action.success,
        accounts,
        transaction_hashes,
        details_json,
    })
}

fn transaction_succeeded(transaction: &EmulatedTransaction, require_phases: bool) -> bool {
    if transaction.description.aborted != Some(false) {
        return false;
    }

    let compute = transaction.description.compute_ph.as_ref();
    let action = transaction.description.action.as_ref();
    let compute_succeeded =
        compute.map(|phase| phase.success == Some(true) && matches!(phase.exit_code, Some(0 | 1)));
    let action_succeeded =
        action.map(|phase| phase.success == Some(true) && phase.result_code == Some(0));

    if require_phases {
        compute_succeeded == Some(true) && action_succeeded == Some(true)
    } else {
        compute_succeeded != Some(false) && action_succeeded != Some(false)
    }
}

fn parse_nanograms(value: &str, field: &str) -> Result<BigUint, DomainError> {
    BigUint::from_str(value).map_err(|error| invalid_response(format!("invalid {field}: {error}")))
}

fn invalid_response(message: impl Into<String>) -> DomainError {
    DomainError {
        code: ErrorCode::InvalidProviderResponse,
        category: ErrorCategory::ProviderProtocol,
        retry: RetryAdvice::None,
        developer_message: bounded_diagnostic(message.into()),
        provider_status: None,
        retry_after_ms: None,
        host_kind: None,
    }
}

#[derive(Deserialize)]
struct EmulateTraceResponse {
    mc_block_seqno: u32,
    trace: EmulatedTraceNode,
    transactions: HashMap<String, EmulatedTransaction>,
    #[serde(default)]
    actions: Vec<RawEmulationAction>,
    #[serde(default)]
    is_incomplete: bool,
}

#[derive(Deserialize)]
struct RawEmulationAction {
    action_id: String,
    #[serde(rename = "type")]
    kind: String,
    success: bool,
    #[serde(default)]
    accounts: Vec<String>,
    #[serde(default)]
    transactions: Vec<String>,
    #[serde(default)]
    details: serde_json::Value,
}

#[derive(Deserialize)]
struct EmulatedTraceNode {
    tx_hash: String,
}

#[derive(Deserialize)]
struct EmulatedTransaction {
    account: String,
    total_fees: String,
    description: EmulatedTransactionDescription,
    /// Read only for its length, leniently like the fields below.
    #[serde(default)]
    out_msgs: serde_json::Value,
}

// The raw `serde_json::Value` fields are read leniently by `root_delivery`,
// `root_composition`, `root_forwarding` and `parse_emulation`: any JSON value
// deserializes, so they never change whether or how the rest of an answer
// parses.
#[derive(Deserialize)]
struct EmulatedTransactionDescription {
    aborted: Option<bool>,
    compute_ph: Option<EmulatedComputePhase>,
    action: Option<EmulatedActionPhase>,
    #[serde(default)]
    storage_ph: serde_json::Value,
}

#[derive(Deserialize)]
struct EmulatedComputePhase {
    success: Option<bool>,
    exit_code: Option<i32>,
    #[serde(default)]
    gas_used: serde_json::Value,
}

#[derive(Deserialize)]
struct EmulatedActionPhase {
    success: Option<bool>,
    result_code: Option<i32>,
    #[serde(default)]
    tot_actions: serde_json::Value,
    #[serde(default)]
    skipped_actions: serde_json::Value,
    #[serde(default)]
    msgs_created: serde_json::Value,
    #[serde(default)]
    total_action_fees: serde_json::Value,
    #[serde(default)]
    total_fwd_fees: serde_json::Value,
}
