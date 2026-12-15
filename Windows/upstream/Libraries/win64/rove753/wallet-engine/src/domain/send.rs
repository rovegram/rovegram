//! Public transfer requests, phases, snapshots, and results.

use std::ops::Add;

use ton::block_tlb::{
    SEND_MODE_CARRY_ALL_BALANCE, SEND_MODE_CARRY_ALL_REMAINING_MESSAGE_VALUE,
    SEND_MODE_DESTROY_ACCOUNT, SEND_MODE_IGNORE_ERRORS,
};

use crate::{
    Base64Hash, Boc, NonEmptyString, TonAddressString, UnsignedDecimalString,
    UnsignedDecimalStringError,
};

/// The transfer value policy applied by the wallet contract.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Enum)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SendAmount {
    /// Send one exact nonnegative value and pay network fees separately.
    Exact {
        /// The exact value, in nanograms.
        nanograms: UnsignedDecimalString,
    },
    /// Send the complete remaining wallet balance after network fees.
    All,
}

impl SendAmount {
    /// Creates an exact-value transfer intent.
    ///
    /// Validation rejects signed, noncanonical, and nonnumeric values before
    /// they can become part of the transfer intent. Zero is valid.
    pub fn exact(nanograms: impl Into<String>) -> Result<Self, UnsignedDecimalStringError> {
        Ok(Self::Exact {
            nanograms: UnsignedDecimalString::try_from(nanograms.into())?,
        })
    }
}

/// The body encoded into one outgoing internal TON message.
///
/// Select `Empty` for a value-only transfer, `Comment` for a standard text
/// comment, or `RawPayload` for a pre-serialized contract call.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Enum)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SendMessageBody {
    /// Encode no body bits or references.
    Empty,
    /// Encode a zero opcode followed by the UTF-8 text as TON snake data.
    Comment {
        /// The plaintext UTF-8 comment, including an intentionally empty one.
        text: String,
    },
    /// Preserve one caller-built cell as the internal-message body.
    RawPayload {
        /// The complete body cell encoded as a validated BOC.
        boc: Boc,
    },
}

/// One outgoing internal TON message before wallet-contract serialization.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendMessage {
    /// A friendly or raw TON destination address.
    pub destination: TonAddressString,
    /// The exact-value or whole-balance transfer policy.
    pub amount: SendAmount,
    /// The single body representation encoded into the message.
    pub body: SendMessageBody,
    /// Whether a failed destination-contract call returns the remaining value.
    ///
    /// Ordinary account transfers normally keep this false. Contract calls,
    /// including NFT item transfers, must enable it.
    #[serde(default)]
    pub bounce: bool,
    /// Optional destination-contract `StateInit` attached independently of the body.
    pub state_init: Option<Boc>,
    /// Optional wallet send mode signed exactly as given for this message.
    ///
    /// `None` keeps the engine's modes: 3 for an exact value and 130 for
    /// [`SendAmount::All`]. An explicit mode needs an exact value and can combine
    /// only +1 (pay fees separately), +2 (ignore errors) and +16 (bounce on action
    /// failure); an external message also needs +2. The engine never changes a
    /// given mode and refuses any other value with
    /// [`crate::WalletClientError::UnsupportedSendMode`].
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[uniffi(default = None)]
    pub send_mode: Option<i32>,
}

/// Flags that no send mode defines.
const UNDEFINED_SEND_MODE_FLAGS: u8 = 4 | 8;

impl SendMessage {
    /// Validates the explicit send mode accepted by every delivery form.
    ///
    /// `None` means the message keeps the engine's mode for its amount.
    pub(crate) fn explicit_send_mode(&self) -> Result<Option<u8>, SendIntentError> {
        let Some(mode) = self.send_mode else {
            return Ok(None);
        };
        let refuse = |reason| SendIntentError::UnsupportedSendMode { mode, reason };
        let Ok(flags) = u8::try_from(mode) else {
            return Err(refuse(SendModeRefusal::OutOfRange));
        };
        if matches!(self.amount, SendAmount::All) {
            return Err(refuse(SendModeRefusal::WholeBalanceAmount));
        }
        if flags & UNDEFINED_SEND_MODE_FLAGS != 0 {
            return Err(refuse(SendModeRefusal::UndefinedFlag));
        }
        if flags & SEND_MODE_CARRY_ALL_BALANCE != 0 {
            return Err(refuse(SendModeRefusal::CarryAllBalance));
        }
        if flags & SEND_MODE_CARRY_ALL_REMAINING_MESSAGE_VALUE != 0 {
            return Err(refuse(SendModeRefusal::CarryInboundValue));
        }
        if flags & SEND_MODE_DESTROY_ACCOUNT != 0 {
            return Err(refuse(SendModeRefusal::DestroyAccount));
        }
        Ok(Some(flags))
    }
}

/// The policy used to select the wallet message expiration boundary.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Enum)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum SendExpiration {
    /// Derive expiration from fresh provider time and engine configuration.
    EngineDefault,
    /// Preserve a caller-selected Unix expiration timestamp.
    Exact {
        /// The Unix expiration timestamp in seconds.
        #[serde(rename = "unixTimestamp", alias = "unix_timestamp")]
        unix_timestamp: u64,
    },
}

/// The complete transfer intent shared by preview and signed-send operations.
///
/// Applications can preview this value and then pass the same value to a
/// signed send after the user confirms it.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendIntent {
    /// The expiration policy for the wallet message.
    pub expiration: SendExpiration,
    /// The non-empty ordered outgoing internal-message batch.
    ///
    /// Wallet V5 accepts at most 255 actions. The engine validates that limit
    /// before emulation or secret authorization.
    pub messages: Vec<SendMessage>,
}

impl SendIntent {
    /// Validates wallet-level constraints and returns the sum of exact message values.
    ///
    /// `None` identifies the single whole-balance form, whose final value can
    /// only be determined by the wallet contract after fees are charged.
    /// Every explicit send mode must pass the checks shared by both delivery
    /// forms; [`Self::exact_value_total_for_external`] adds the external rule.
    pub(crate) fn exact_value_total(
        &self,
    ) -> Result<Option<UnsignedDecimalString>, SendIntentError> {
        if self.messages.is_empty() || self.messages.len() > 255 {
            return Err(SendIntentError::InvalidMessageCount);
        }
        for message in &self.messages {
            let _ = message.explicit_send_mode()?;
        }
        if self.messages.len() > 1
            && self
                .messages
                .iter()
                .any(|message| matches!(message.amount, SendAmount::All))
        {
            return Err(SendIntentError::WholeBalanceInBatch);
        }

        let mut total = UnsignedDecimalString::from(0_u64);
        for message in &self.messages {
            let SendAmount::Exact { nanograms } = &message.amount else {
                return Ok(None);
            };
            total = Add::add(&total, nanograms);
        }
        Ok(Some(total))
    }

    /// Validates an intent signed as an incoming external message.
    ///
    /// External requests also need +2 (ignore errors) in every explicit mode:
    /// a failed action would otherwise abort the request with its seqno
    /// uncommitted, so the same request would be processed again until it
    /// expires.
    pub(crate) fn exact_value_total_for_external(
        &self,
    ) -> Result<Option<UnsignedDecimalString>, SendIntentError> {
        let total = self.exact_value_total()?;
        for message in &self.messages {
            if let Some(flags) = message.explicit_send_mode()?
                && flags & SEND_MODE_IGNORE_ERRORS == 0
            {
                return Err(SendIntentError::UnsupportedSendMode {
                    mode: i32::from(flags),
                    reason: SendModeRefusal::MissingIgnoreErrors,
                });
            }
        }
        Ok(total)
    }
}

/// Reports a transfer batch that Wallet V5 cannot represent unambiguously.
#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub(crate) enum SendIntentError {
    /// Wallet V5 action lists contain between one and 255 outgoing messages.
    #[error("wallet message batch must contain between 1 and 255 messages")]
    InvalidMessageCount,
    /// Carry-all-balance mode cannot be combined with another outgoing message.
    #[error("whole-balance transfer must be the only message in its batch")]
    WholeBalanceInBatch,
    /// An explicit message send mode cannot be signed exactly as given.
    #[error("send mode {mode} is not supported: {reason}")]
    UnsupportedSendMode {
        /// The explicit mode exactly as the caller supplied it.
        mode: i32,
        /// The first refusal rule the mode matched.
        reason: SendModeRefusal,
    },
}

/// Why an explicit send mode is refused, in checking order.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum SendModeRefusal {
    /// The value does not fit the wallet action's 8-bit mode.
    OutOfRange,
    /// The whole-balance amount keeps its own carry-all mode.
    WholeBalanceAmount,
    /// Flag 4 or 8 is not a send-mode flag.
    UndefinedFlag,
    /// +128 sends the whole balance instead of the message value.
    CarryAllBalance,
    /// +64 adds the remaining inbound value to the message value.
    CarryInboundValue,
    /// +32 requests destruction of the wallet account.
    DestroyAccount,
    /// An external message needs +2, which keeps a failed action replay-safe.
    MissingIgnoreErrors,
}

impl std::fmt::Display for SendModeRefusal {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter.write_str(match self {
            Self::OutOfRange => "the mode does not fit the wallet action's 8-bit field",
            Self::WholeBalanceAmount => "a whole-balance transfer keeps its own send mode",
            Self::UndefinedFlag => "the mode sets flag 4 or 8, which no send mode defines",
            Self::CarryAllBalance => {
                "flag 128 would send the whole balance instead of the message value"
            }
            Self::CarryInboundValue => {
                "flag 64 would add the remaining inbound value to the message value"
            }
            Self::DestroyAccount => "flag 32 would request destruction of the wallet account",
            Self::MissingIgnoreErrors => "an external wallet message needs flag 2 (ignore errors)",
        })
    }
}

/// Requests one signed wallet transfer.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendRequest {
    /// A unique idempotency identifier chosen by the application.
    pub operation_id: NonEmptyString,
    /// Allows this send to replace an earlier signed send whose on-chain outcome is unresolved.
    ///
    /// The earlier send can still execute. Require explicit user confirmation
    /// before setting this flag because both transfers can affect the balance.
    #[serde(default)]
    pub force: bool,
    /// The immutable message and expiration choices for this operation.
    pub intent: SendIntent,
}

/// Requests both signed delivery forms for one wallet transfer.
///
/// The engine resolves one fresh wallet sequence number and one expiration
/// timestamp, then signs the transfer as both an incoming external message and
/// an owner-signed internal message, the latter with [`Self::gasless_messages`]
/// when given. It does not submit or persist either BOC.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct PrepareTransferRequest {
    /// A unique identifier chosen by the application for the prepared transfer.
    pub operation_id: NonEmptyString,
    /// The immutable external-form messages and the expiration policy of both
    /// forms. The internal form signs these messages too unless
    /// [`Self::gasless_messages`] is given.
    pub intent: SendIntent,
    /// Optional messages for the internal form instead of the intent's.
    ///
    /// `None` signs the intent's messages in both forms. Given messages are
    /// signed exactly, in the internal form only, under the same `seqno` and
    /// `valid_until` as the external form. Their explicit send modes need not
    /// include +2, and an empty list is refused. The exact total of each form
    /// must fit the fresh balance, fees excluded; a whole-balance form has no
    /// exact total to check.
    #[serde(default)]
    #[uniffi(default = None)]
    pub gasless_messages: Option<Vec<SendMessage>>,
}

/// Two signed delivery forms prepared from the same wallet state.
///
/// Both BOCs cover the same `seqno` and `valid_until`, so they are alternative
/// forms of one operation, possibly with different messages. The caller may
/// send both to its server to select one for on-chain execution. This result
/// is not written to the send journal.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct PreparedTransfer {
    /// The application operation identifier.
    pub operation_id: NonEmptyString,
    /// Complete incoming external message for direct provider submission.
    pub external_boc: Boc,
    /// Complete owner-signed internal message for a gas-paying relayer.
    pub internal_boc: Boc,
    /// Fresh wallet sequence number covered by both signed messages.
    pub seqno: u32,
    /// Unix expiration timestamp covered by both signed messages.
    pub valid_until: u64,
}

/// Requests durable submission of an already signed external wallet message.
///
/// `seqno` and `valid_until` must be the exact values covered by `signed_boc`.
/// They let the engine reconcile an ambiguous submission without parsing a
/// wallet-version-specific body.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendBocRequest {
    /// A unique idempotency identifier chosen by the application.
    pub operation_id: NonEmptyString,
    /// Allows this submission to replace an unresolved durable send after confirmation.
    #[serde(default)]
    pub force: bool,
    /// The complete signed external-message BOC.
    pub signed_boc: Boc,
    /// The wallet sequence number covered by the signed message.
    pub seqno: u32,
    /// The Unix expiration timestamp covered by the signed message.
    pub valid_until: u64,
}

/// Requests an owner-signed Wallet V5 message for delivery by a relayer.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SignMessageRequest {
    /// A unique idempotency identifier chosen by the application.
    pub operation_id: NonEmptyString,
    /// Allows this request to replace an earlier signed message whose outcome is unresolved.
    ///
    /// The earlier message remains valid until its expiration time and can win
    /// the sequence-number race. Require explicit user confirmation before use.
    #[serde(default)]
    pub force: bool,
    /// The immutable messages and expiration boundary covered by the signature.
    pub intent: SendIntent,
}

/// A durable owner-signed internal message returned to its caller for relaying.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SignMessageResult {
    /// The application operation identifier.
    pub operation_id: NonEmptyString,
    /// The complete relaxed internal message encoded as a validated BOC.
    pub internal_boc: Boc,
    /// The Unix expiration timestamp covered by the signature.
    pub valid_until: u64,
    /// The durable workflow phase after the message becomes available to the caller.
    pub phase: SendPhase,
}

/// Public transfer intent used to preview a send without unlocking its secret.
///
/// A preview uses fresh account state and a fake signature. It does not reserve
/// an operation identifier, read the send journal, or request the mnemonic.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendPreviewRequest {
    /// The same immutable intent accepted by the signed-send operation.
    pub intent: SendIntent,
    /// Whether a funds refusal of an exact-value intent may carry the wallet
    /// fee of this exact operation.
    ///
    /// `false` previews exactly as before. With `true`, a value above the
    /// fresh balance is still refused, but only after the engine tried to
    /// establish the fee from the provider's emulations, and an emulation in
    /// which the wallet does not create every message is never a successful
    /// preview. A refusal carries the fee only when the emulations established
    /// it. Intents with a whole-balance message ignore this field.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    #[uniffi(default = false)]
    pub estimate_shortfall: bool,
}

/// An informational transfer preview produced without unlocking the wallet secret.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendPreview {
    /// The complete ordered outgoing message batch that was emulated.
    ///
    /// This is empty for [`crate::WalletClient::preview_send_boc`] because a
    /// caller-supplied signed message is preserved as an opaque BOC.
    pub messages: Vec<SendMessage>,
    /// The resolved wallet message expiration timestamp used by this emulation.
    /// A signed send resolves `EngineDefault` again from fresh provider time
    /// and preserves the same timestamp for `Exact`.
    pub valid_until: u64,
    /// The complete external message submitted for emulation.
    ///
    /// Intent previews use a fake signature; BOC previews preserve the caller's
    /// exact signed message.
    /// The value is a standard padded Base64-encoded BOC. Clients can pass it
    /// to an independent emulator or explorer without reconstructing the message.
    pub message_boc_base64: Boc,
    /// The bounded Toncenter emulation summary shown before authorization.
    pub emulation: SendEmulation,
    /// What the wallet spends beyond the exact message values, in nanograms.
    ///
    /// Present only on a preview that asked for the operation's fee with
    /// [`SendPreviewRequest::estimate_shortfall`] for an exact-value intent;
    /// such a preview succeeds only when the engine established this amount.
    /// It is not [`SendEmulation::wallet_fees_nanograms`], the root wallet
    /// transaction fee: with send mode +1 (pay fees separately: modes 3 and
    /// 19, and the mode-less exact value) it adds the part of the forwarding
    /// fee that travels with each message, and without +1 (modes 2 and 18)
    /// the forwarding fee comes out of the message value instead, so it is
    /// that fee less the action fee. The values plus this amount fit the
    /// fresh balance, equality included; one nanogram less refuses.
    ///
    /// `None` means the amount is unknown, never zero: every default preview,
    /// every whole-balance intent and every BOC preview leaves it absent.
    /// Default intent previews also refuse an emulation in which the wallet
    /// did not create every outgoing message.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    #[uniffi(default = None)]
    pub operation_spend_nanograms: Option<UnsignedDecimalString>,
}

/// A validated internal-message signing preview without submission fee claims.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SignMessagePreview {
    /// The complete ordered outgoing message batch covered by the future signature.
    pub messages: Vec<SendMessage>,
    /// The resolved Unix expiration timestamp that the signer will preserve.
    pub valid_until: u64,
    /// Whether fresh account state requires the relayed message to carry wallet `StateInit`.
    pub needs_state_init: bool,
}

/// The public phase of the current or last send workflow.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Enum)]
#[serde(rename_all = "camelCase")]
pub enum SendPhase {
    /// No send has started.
    Idle,
    /// The engine validates the request, journal, and chain state.
    Validating,
    /// The host authorizes protected-secret access.
    Authorizing,
    /// Rust constructs and signs the transfer.
    Preparing,
    /// The host writes a durable journal record.
    Persisting,
    /// The exact signed BOC is durable and ready for submission.
    ReadyToSubmit,
    /// The HTTP host submits the signed BOC.
    Submitting,
    /// Submission can have succeeded, but the engine has no definite response.
    SubmissionUnknown,
    /// The provider accepted the signed BOC.
    Submitted,
    /// A signed internal message was durably returned for submission by a relayer.
    HandedOff,
    /// The external message was found as the inbound message of an on-chain transaction.
    Confirmed,
    /// Another external message consumed the sequence number reserved by this send.
    Replaced,
    /// The signed sequence number was consumed, but available provider evidence
    /// cannot identify which competing internal request executed.
    SequenceNumberConsumed,
    /// Provider time passed the signed validity window and the message was not observed.
    Expired,
    /// An explicit same-sequence-number resend replaced this journal attempt.
    Superseded,
    /// The send failed before an ambiguous submission result.
    Failed,
    /// The send was cancelled before its durable commit boundary.
    Cancelled,
}

/// Why a durable outgoing message cannot yet be resolved to a final outcome.
#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Enum)]
#[serde(rename_all = "camelCase")]
pub enum PendingReason {
    /// Toncenter still exposes an emulated pending transaction for the message.
    InMempool,
    /// No terminal evidence exists and the signed validity window is still open.
    AwaitingWindow,
}

/// Chain evidence and retry guidance for a durable outgoing message.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct ResolutionInfo {
    /// The confirmed transaction hash, when the message was executed.
    pub transaction_hash: Option<Base64Hash>,
    /// The confirmed transaction logical time.
    pub transaction_lt: Option<UnsignedDecimalString>,
    /// Why the message remains unresolved, when no terminal evidence exists.
    pub pending_reason: Option<PendingReason>,
    /// Whether a new send with `force` can replace this unresolved signed send.
    pub can_force_retry: bool,
    /// A UI polling hint. This is not a correctness deadline.
    pub retry_after_hint_ms: Option<u64>,
}

/// The observable state of the send workflow.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendSnapshot {
    /// The active or last operation identifier, if a send started.
    pub operation_id: Option<NonEmptyString>,
    /// The current public phase.
    pub phase: SendPhase,
    /// A sanitized diagnostic for failed or unknown submission states.
    pub error_message: Option<String>,
    /// Resolution evidence or pending guidance for the durable outgoing message.
    #[serde(default)]
    pub resolution: Option<ResolutionInfo>,
}

/// A bounded summary of the Toncenter trace emulated before authorization.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendEmulation {
    /// The masterchain block used as the emulation state snapshot.
    pub mc_block_seqno: u32,
    /// Fees charged by the source wallet transaction, in nanograms.
    pub wallet_fees_nanograms: UnsignedDecimalString,
    /// Sum of fees across every transaction currently present in the trace.
    pub trace_fees_nanograms: UnsignedDecimalString,
    /// Number of transactions currently present in the emulated trace.
    pub transaction_count: u64,
    /// High-level actions recognized by Toncenter in the emulated trace.
    pub actions: Vec<SendEmulationAction>,
    /// Per-account transaction outcomes observed before optional action parsing.
    ///
    /// This evidence lets typed contract flows validate execution even when a
    /// Toncenter deployment does not recognize the corresponding high-level action.
    #[serde(default)]
    pub transactions: Vec<SendEmulationTransaction>,
    /// Whether every returned transaction completed without an observed phase failure.
    ///
    /// A false value does not by itself block submission. A recipient can
    /// reject or bounce after the source wallet transaction succeeds.
    pub trace_succeeded: bool,
    /// Whether Toncenter reports that the trace still has unresolved messages.
    pub is_incomplete: bool,
}

/// One account transaction observed in an emulated message trace.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendEmulationTransaction {
    /// Account whose contract executed this transaction.
    pub account: TonAddressString,
    /// Whether the observed compute and action phases contain no explicit failure.
    pub succeeded: bool,
    /// Whether this is the source wallet transaction at the root of the trace.
    pub is_root: bool,
}

/// One high-level action recognized by Toncenter during emulation.
///
/// `details_json` preserves action-specific fields without making the stable
/// wallet API depend on Toncenter's growing list of action schemas.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendEmulationAction {
    /// The validated action identifier in standard padded Base64.
    pub action_id: Base64Hash,
    /// Toncenter's action kind, for example `ton_transfer` or `call_contract`.
    pub kind: NonEmptyString,
    /// Whether Toncenter considers the complete high-level action successful.
    pub succeeded: bool,
    /// Validated TON account addresses involved in the action.
    pub accounts: Vec<TonAddressString>,
    /// Validated transaction hashes associated with the action.
    pub transaction_hashes: Vec<Base64Hash>,
    /// Action-specific details serialized as a JSON object.
    pub details_json: String,
}

/// The result returned after the send workflow reaches a terminal phase.
#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize, serde::Deserialize, uniffi::Record)]
#[serde(rename_all = "camelCase")]
pub struct SendResult {
    /// The application operation identifier.
    pub operation_id: NonEmptyString,
    /// The normalized signed external-message hash in standard padded Base64.
    pub message_hash: Base64Hash,
    /// The exact signed external-message `BoC` submitted to the provider.
    pub signed_boc: Boc,
    /// The terminal phase. This can be [`SendPhase::SubmissionUnknown`].
    pub phase: SendPhase,
}
