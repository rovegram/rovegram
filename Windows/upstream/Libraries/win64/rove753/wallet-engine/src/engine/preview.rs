//! Pre-authorization transfer previews built from fresh provider state.

use num_bigint::BigUint;

use crate::domain::bounded_diagnostic;
use crate::transport::build_toncenter_v2_request;
use crate::wallet::send::FreshSendAccount;
use crate::wallet::transfer::{prepare_signed_boc, prepare_transfer_emulation};
use crate::{
    AccountStatus, Boc, DomainError, HttpRequest, HttpRequestId, SendAmount, SendBocRequest,
    SendEmulation, SendIntent, SendMessage, SendPreview, SendPreviewRequest, SendRequest,
    SignMessagePreview, TonAddressString, UnsignedDecimalString, WalletClientConfig,
    WalletClientError,
};

use super::WalletClient;
use super::emulation::{
    EvaluatedEmulation, MessageCreation, RootComposition, build_emulation_request,
    is_message_not_accepted, parse_emulation,
};
use super::expiration::resolve_send_expiration;
use super::provider::parse_account;
use super::send_http::{build_seqno_request, parse_seqno};
use super::state::{OperationFamily, ensure_running};

#[uniffi::export]
impl WalletClient {
    /// Emulates a transfer without reading the journal or protected secret.
    ///
    /// The engine fetches fresh account state and seqno, builds a complete
    /// Wallet message with a fake signature, and asks Toncenter to execute it.
    /// Calling [`Self::send`] later repeats the chain-state checks and builds a
    /// new message from fresh state before the real signature is created.
    pub async fn preview_send(
        &self,
        request: SendPreviewRequest,
    ) -> Result<SendPreview, WalletClientError> {
        let (
            generation,
            config,
            expected_source,
            account_request,
            seqno_request,
            emulation_request_id,
        ) = {
            let mut state = self.lock()?;
            ensure_running(&state)?;

            if state.active_send.is_some() {
                return Err(WalletClientError::SendAlreadyInProgress);
            }
            if state.active_preview.is_some() {
                return Err(WalletClientError::SendPreviewAlreadyInProgress);
            }

            state.preview_generation = state
                .preview_generation
                .checked_add(1)
                .ok_or(WalletClientError::IdentifierExhausted)?;
            let generation = state.preview_generation;
            let config = state.config.clone();
            let expected_source = config.address.clone();
            let account_request = build_toncenter_v2_request(
                &config,
                state.allocate_request_id()?,
                "getAddressInformation",
                &[("address", config.address.as_str())],
            )?;
            let seqno_request = build_seqno_request(&config, state.allocate_request_id()?)?;
            let emulation_request_id = state.allocate_request_id()?;

            state.active_preview = Some((generation, Vec::new()));

            (
                generation,
                config,
                expected_source,
                account_request,
                seqno_request,
                emulation_request_id,
            )
        };

        let account = self
            .execute_tracked_preview_request(generation, &account_request)
            .await?
            .and_then(|body| parse_account(&body))
            .map_err(|error| {
                self.preview_error(
                    generation,
                    WalletClientError::SendPreviewFailed {
                        diagnostic: bounded_diagnostic(error.developer_message),
                    },
                )
            })?;

        let available = account.balance_nanograms.clone();
        let requested = request
            .intent
            .exact_value_total_for_external()
            .map_err(|error| self.preview_error(generation, WalletClientError::from(error)))?;

        // A preview that asks for the operation's fee defers this refusal to
        // attempt the quote; any failure of that attempt keeps it, without a fee.
        let deferred_refusal = match &requested {
            Some(nanograms) if nanograms > &available => {
                let refusal = WalletClientError::InsufficientBalance {
                    available_nanograms: available.clone(),
                    requested_nanograms: nanograms.clone(),
                    operation_fee_nanograms: None,
                    operation_spend_nanograms: None,
                };
                if !request.estimate_shortfall {
                    return Err(self.preview_error(generation, refusal));
                }
                Some(refusal)
            }
            Some(_) | None => None,
        };
        let refuse = |error| deferred_refusal.clone().unwrap_or(error);

        let seqno = match account.status {
            AccountStatus::Active => self
                .execute_tracked_preview_request(generation, &seqno_request)
                .await?
                .and_then(|body| parse_seqno(&body))
                .map_err(|error| {
                    self.preview_error(
                        generation,
                        refuse(WalletClientError::SendPreviewFailed {
                            diagnostic: bounded_diagnostic(error.developer_message),
                        }),
                    )
                })?,
            AccountStatus::Nonexistent | AccountStatus::Uninitialized => 0,
            status @ (AccountStatus::Frozen | AccountStatus::Unknown) => {
                return Err(self.preview_error(
                    generation,
                    refuse(WalletClientError::SendAccountUnavailable { status }),
                ));
            }
        };

        let provider_time = account.sync_utime;
        let valid_until = resolve_send_expiration(
            &request.intent.expiration,
            provider_time,
            config.send_validity_seconds,
        )
        .map_err(|error| {
            self.preview_error(
                generation,
                refuse(WalletClientError::SendPreviewFailed {
                    diagnostic: error.to_string(),
                }),
            )
        })?;

        let fresh = FreshSendAccount {
            status: account.status,
            seqno,
        };

        let boc = prepare_transfer_emulation(
            &expected_source,
            &config.public_key,
            config.network,
            &request,
            &fresh,
            valid_until,
        )
        .map_err(|error| {
            self.preview_error(
                generation,
                refuse(WalletClientError::SendPreviewFailed {
                    diagnostic: bounded_diagnostic(format!("failed to prepare preview: {error}")),
                }),
            )
        })?;

        let (emulation, operation_fee, operation_spend, undelivered) = match &requested {
            Some(nanograms) if request.estimate_shortfall => {
                let companion = || {
                    prepare_transfer_emulation(
                        &expected_source,
                        &config.public_key,
                        config.network,
                        &shortfall_companion(&request.intent, valid_until),
                        &fresh,
                        valid_until,
                    )
                    .ok()
                };
                match self
                    .quote_operation(
                        generation,
                        &config,
                        emulation_request_id,
                        &boc,
                        &request.intent.messages,
                        companion,
                    )
                    .await?
                {
                    Ok(OperationQuote::Created { emulation, spend }) => {
                        let fee = emulation.wallet_fees_nanograms.clone();
                        (emulation, Some(fee), Some(spend), None)
                    }
                    Ok(OperationQuote::Unusable(quote)) => {
                        return Err(
                            self.preview_error(generation, quote.refusal(&available, nanograms))
                        );
                    }
                    Err(error) => return Err(self.preview_error(generation, refuse(error))),
                }
            }
            Some(_) | None => {
                let evaluated = self
                    .emulate_preview_boc(
                        generation,
                        &config,
                        &expected_source,
                        emulation_request_id,
                        &boc,
                    )
                    .await?;
                let undelivered = delivery_refusal(&evaluated, request.intent.messages.len());
                (evaluated.summary, None, None, undelivered)
            }
        };

        if let Some(nanograms) = &requested {
            // Only a preview that asked for the operation's fee gets here
            // above the balance, with the fee and the spend of its created
            // operation.
            if let Some(refusal) = funds_refusal(
                &available,
                nanograms,
                &emulation.wallet_fees_nanograms,
                operation_fee,
                operation_spend.clone(),
            ) {
                return Err(self.preview_error(generation, refusal));
            }
        }
        // A default preview whose wallet did not create every message is
        // refused only after the funds checks above, which keep their outcome.
        if let Some(refusal) = undelivered {
            return Err(self.preview_error(generation, refusal));
        }

        let preview = SendPreview {
            messages: request.intent.messages,
            valid_until,
            message_boc_base64: boc,
            emulation,
            operation_spend_nanograms: operation_spend,
        };
        self.finish_preview(generation)?;
        Ok(preview)
    }

    /// Emulates an already signed external-message BOC without submitting it.
    ///
    /// The request is validated against the configured source and fresh wallet
    /// seqno and provider time. The exact BOC is sent only to the emulation
    /// endpoint; this operation does not read or write the journal and does not
    /// publish the message to the network. The operation identifier and force
    /// flag are ignored, so the same request can be reused with [`Self::send_boc`].
    pub async fn preview_send_boc(
        &self,
        request: SendBocRequest,
    ) -> Result<SendPreview, WalletClientError> {
        let (
            generation,
            config,
            expected_source,
            account_request,
            seqno_request,
            emulation_request_id,
        ) = {
            let mut state = self.lock()?;
            ensure_running(&state)?;

            if state.active_send.is_some() {
                return Err(WalletClientError::SendAlreadyInProgress);
            }
            if state.active_preview.is_some() {
                return Err(WalletClientError::SendPreviewAlreadyInProgress);
            }

            state.preview_generation = state
                .preview_generation
                .checked_add(1)
                .ok_or(WalletClientError::IdentifierExhausted)?;
            let generation = state.preview_generation;
            let config = state.config.clone();
            let expected_source = config.address.clone();
            let account_request = build_toncenter_v2_request(
                &config,
                state.allocate_request_id()?,
                "getAddressInformation",
                &[("address", config.address.as_str())],
            )?;
            let seqno_request = build_seqno_request(&config, state.allocate_request_id()?)?;
            let emulation_request_id = state.allocate_request_id()?;

            state.active_preview = Some((generation, Vec::new()));

            (
                generation,
                config,
                expected_source,
                account_request,
                seqno_request,
                emulation_request_id,
            )
        };

        let prepared =
            prepare_signed_boc(&config.record_id, &expected_source, &request).map_err(|error| {
                self.preview_error(
                    generation,
                    WalletClientError::SendPreviewFailed {
                        diagnostic: bounded_diagnostic(format!("invalid prepared BOC: {error}")),
                    },
                )
            })?;

        let account = self
            .execute_tracked_preview_request(generation, &account_request)
            .await?
            .and_then(|body| parse_account(&body))
            .map_err(|error| {
                self.preview_error(
                    generation,
                    WalletClientError::SendPreviewFailed {
                        diagnostic: bounded_diagnostic(error.developer_message),
                    },
                )
            })?;

        let seqno = match account.status {
            AccountStatus::Active => self
                .execute_tracked_preview_request(generation, &seqno_request)
                .await?
                .and_then(|body| parse_seqno(&body))
                .map_err(|error| {
                    self.preview_error(
                        generation,
                        WalletClientError::SendPreviewFailed {
                            diagnostic: bounded_diagnostic(error.developer_message),
                        },
                    )
                })?,
            AccountStatus::Nonexistent | AccountStatus::Uninitialized => 0,
            status @ (AccountStatus::Frozen | AccountStatus::Unknown) => {
                return Err(self.preview_error(
                    generation,
                    WalletClientError::SendAccountUnavailable { status },
                ));
            }
        };
        if seqno != request.seqno {
            return Err(self.preview_error(
                generation,
                WalletClientError::SendPreviewFailed {
                    diagnostic: format!(
                        "prepared BOC seqno {} does not match current wallet seqno {seqno}",
                        request.seqno
                    ),
                },
            ));
        }

        let valid_until = resolve_send_expiration(
            &crate::SendExpiration::Exact {
                unix_timestamp: request.valid_until,
            },
            account.sync_utime,
            config.send_validity_seconds,
        )
        .map_err(|error| {
            self.preview_error(
                generation,
                WalletClientError::SendPreviewFailed {
                    diagnostic: error.to_string(),
                },
            )
        })?;

        // The signed BOC stays opaque, so no message count is checked here.
        let emulation = self
            .emulate_preview_boc(
                generation,
                &config,
                &expected_source,
                emulation_request_id,
                &prepared.signed_boc,
            )
            .await?
            .summary;

        let preview = SendPreview {
            messages: prepared.messages,
            valid_until,
            message_boc_base64: prepared.signed_boc,
            emulation,
            operation_spend_nanograms: None,
        };
        self.finish_preview(generation)?;
        Ok(preview)
    }

    /// Emulates the exact transfer fields supplied by a TON Connect request.
    ///
    /// The preview preserves the dApp validity boundary, payload, and
    /// destination `StateInit`. It does not consume the operation identifier.
    pub async fn preview_ton_connect(
        &self,
        request: SendRequest,
    ) -> Result<SendPreview, WalletClientError> {
        self.preview_send(SendPreviewRequest {
            intent: request.intent,
            estimate_shortfall: false,
        })
        .await
    }

    /// Validates an internal-message signing request from fresh public state.
    ///
    /// No wallet-paid fee estimate is returned because a relayer supplies the
    /// TON attached to the internal request. Signing repeats these checks and
    /// reads the protected secret only after host approval.
    pub async fn preview_sign_message(
        &self,
        request: SendPreviewRequest,
    ) -> Result<SignMessagePreview, WalletClientError> {
        let (generation, config, account_request) = {
            let mut state = self.lock()?;
            ensure_running(&state)?;
            if state.active_send.is_some() {
                return Err(WalletClientError::SendAlreadyInProgress);
            }
            if state.active_preview.is_some() {
                return Err(WalletClientError::SendPreviewAlreadyInProgress);
            }

            state.preview_generation = state
                .preview_generation
                .checked_add(1)
                .ok_or(WalletClientError::IdentifierExhausted)?;
            let generation = state.preview_generation;
            let config = state.config.clone();
            let account_request = build_toncenter_v2_request(
                &config,
                state.allocate_request_id()?,
                "getAddressInformation",
                &[("address", config.address.as_str())],
            )?;
            state.active_preview = Some((generation, Vec::new()));
            (generation, config, account_request)
        };

        let _ = request
            .intent
            .exact_value_total()
            .map_err(|error| self.preview_error(generation, WalletClientError::from(error)))?;
        let account = self
            .execute_tracked_preview_request(generation, &account_request)
            .await?
            .and_then(|body| parse_account(&body))
            .map_err(|error| {
                self.preview_error(
                    generation,
                    WalletClientError::SendPreviewFailed {
                        diagnostic: bounded_diagnostic(error.developer_message),
                    },
                )
            })?;
        if matches!(
            account.status,
            AccountStatus::Frozen | AccountStatus::Unknown
        ) {
            return Err(self.preview_error(
                generation,
                WalletClientError::SendAccountUnavailable {
                    status: account.status,
                },
            ));
        }
        let valid_until = resolve_send_expiration(
            &request.intent.expiration,
            account.sync_utime,
            config.send_validity_seconds,
        )
        .map_err(|error| {
            self.preview_error(
                generation,
                WalletClientError::SendPreviewFailed {
                    diagnostic: error.to_string(),
                },
            )
        })?;
        let preview = SignMessagePreview {
            messages: request.intent.messages,
            valid_until,
            needs_state_init: !matches!(account.status, AccountStatus::Active),
        };
        self.finish_preview(generation)?;
        Ok(preview)
    }

    /// Cancels the current send preview and its active provider request.
    pub async fn cancel_send_preview(&self) -> Result<(), WalletClientError> {
        let request_ids = {
            let mut state = self.lock()?;
            ensure_running(&state)?;
            state
                .active_preview
                .take()
                .map_or_else(Vec::new, |active| active.1)
        };

        for request_id in request_ids {
            self.transport.cancel(request_id).await;
        }

        Ok(())
    }
}

/// What a preview that asked for the operation's fee learned from emulating it.
enum OperationQuote {
    /// The wallet created every message and paid a positive root fee, which
    /// is the operation's fee in `emulation`, and the answer established the
    /// operation's `spend` beyond the message values.
    Created {
        emulation: SendEmulation,
        spend: UnsignedDecimalString,
    },
    /// The emulation cannot stand for the operation.
    Unusable(UnusableQuote),
}

/// An emulation of the exact operation that is not a successful preview.
struct UnusableQuote {
    /// This emulation's root wallet fee, which is not the operation's fee
    /// unless the wallet created every message.
    raw_fee: UnsignedDecimalString,
    /// The operation's fee, when the emulations established it.
    operation_fee: Option<UnsignedDecimalString>,
    /// The operation's spend beyond the message values, when the emulations
    /// established it; never without `operation_fee`.
    operation_spend: Option<UnsignedDecimalString>,
    /// The emulation error that stands when no funds check refuses.
    error: WalletClientError,
}

impl UnusableQuote {
    /// Resolves the preview with the funds checks of [`funds_refusal`], never
    /// as a success.
    ///
    /// An established spend decides like a created emulation's spend, and an
    /// established fee without one is compared like the default preview's
    /// fee; both are reported. Without either, the raw fee keeps only the
    /// refusal that the default preview would give and is never reported as
    /// the operation's fee. When no check refuses, the emulation error stands,
    /// even where the spend fits: the wallet did not create the messages.
    fn refusal(
        self,
        available: &UnsignedDecimalString,
        requested: &UnsignedDecimalString,
    ) -> WalletClientError {
        let Self {
            raw_fee,
            operation_fee,
            operation_spend,
            error,
        } = self;
        let fee = operation_fee.clone().unwrap_or(raw_fee);
        funds_refusal(available, requested, &fee, operation_fee, operation_spend).unwrap_or(error)
    }
}

/// The funds refusal of an emulated exact-value preview, if any.
///
/// A value above the balance is refused first. With `operation_spend`, the
/// operation's spend beyond the value that the preview established, the
/// value plus that spend must fit the balance, equality included: exactly
/// then can the wallet create the messages. Without it, exact sends must
/// leave a positive remainder after `fee`, the emulated wallet fee that the
/// check compares; use `SendAmount::All` to drain the wallet with
/// carry-all-balance mode instead. Either refusal reports `operation_fee`
/// and `operation_spend`, the operation's fee and spend when the preview
/// established them.
fn funds_refusal(
    available: &UnsignedDecimalString,
    requested: &UnsignedDecimalString,
    fee: &UnsignedDecimalString,
    operation_fee: Option<UnsignedDecimalString>,
    operation_spend: Option<UnsignedDecimalString>,
) -> Option<WalletClientError> {
    if requested > available {
        return Some(WalletClientError::InsufficientBalance {
            available_nanograms: available.clone(),
            requested_nanograms: requested.clone(),
            operation_fee_nanograms: operation_fee,
            operation_spend_nanograms: operation_spend,
        });
    }
    #[allow(
        clippy::arithmetic_side_effects,
        reason = "UnsignedDecimalString uses arbitrary-precision BigUint addition"
    )]
    let refused = match &operation_spend {
        Some(spend) => &(requested + spend) > available,
        None => &(requested + fee) >= available,
    };
    refused.then(|| WalletClientError::InsufficientBalanceForFees {
        available_nanograms: available.clone(),
        requested_nanograms: requested.clone(),
        estimated_fee_nanograms: fee.clone(),
        operation_fee_nanograms: operation_fee,
        operation_spend_nanograms: operation_spend,
    })
}

/// What the wallet spends beyond the exact values of `messages`, priced
/// from `created`, an emulation in which the wallet created every one of
/// them, and `fee`, the operation's root wallet fee.
///
/// The action phase keeps the first part of each message's forwarding fee,
/// A (`total_action_fees`), inside the root fee; the rest travels with the
/// message. With send mode +1 the wallet pays the whole forwarding fee T
/// (`total_fwd_fees`) beside the value, otherwise the value pays it, so the
/// spend is `fee - A + T` or `fee - A`. `None` mode is the engine's mode 3
/// for an exact value. The messages must share one fee kind among the
/// external modes 2, 3, 18 and 19, and A must be positive, within T and
/// within `fee`; otherwise, or for a zero spend, nothing is established.
fn operation_spend(
    fee: &UnsignedDecimalString,
    created: &EvaluatedEmulation,
    messages: &[SendMessage],
) -> Option<UnsignedDecimalString> {
    let pays_forwarding = |message: &SendMessage| match (&message.amount, message.send_mode) {
        (SendAmount::Exact { .. }, None) => Some(true),
        (SendAmount::Exact { .. }, Some(mode @ (2 | 3 | 18 | 19))) => Some(mode & 1 != 0),
        (SendAmount::Exact { .. } | SendAmount::All, _) => None,
    };
    let (first, rest) = messages.split_first()?;
    let pays = pays_forwarding(first)?;
    if rest
        .iter()
        .any(|message| pays_forwarding(message) != Some(pays))
    {
        return None;
    }
    let forwarding = created.forwarding.as_ref()?;
    let action = &forwarding.total_action_fees;
    let fee = fee.as_biguint();
    if action == &BigUint::default() || &forwarding.total_fwd_fees < action || fee < action {
        return None;
    }
    #[allow(
        clippy::arithmetic_side_effects,
        reason = "the action fee is within the fee, which rules out BigUint underflow, and addition cannot overflow"
    )]
    let spend = if pays {
        fee - action + &forwarding.total_fwd_fees
    } else {
        fee - action
    };
    (spend != BigUint::default()).then(|| spend.into())
}

/// The zero-value companion of an exact-value operation.
///
/// Each message keeps its destination, body, `StateInit`, bounce flag and
/// send mode, with value 0; modes 2 and 18, which take forwarding fees from
/// the message value, become 3 and 19 so that a zero-value message pays them
/// from the balance. Neither change touches the cells outside the message
/// root, from which the network prices the action fee.
fn shortfall_companion(intent: &SendIntent, valid_until: u64) -> SendPreviewRequest {
    SendPreviewRequest {
        intent: SendIntent {
            expiration: crate::SendExpiration::Exact {
                unix_timestamp: valid_until,
            },
            messages: intent
                .messages
                .iter()
                .map(|message| SendMessage {
                    amount: SendAmount::Exact {
                        nanograms: UnsignedDecimalString::from(0_u64),
                    },
                    send_mode: match message.send_mode {
                        Some(2) => Some(3),
                        Some(18) => Some(19),
                        mode => mode,
                    },
                    ..message.clone()
                })
                .collect(),
        },
        estimate_shortfall: false,
    }
}

/// `total_fees(M) - total_action_fees(M) + total_action_fees(C)`, when the
/// companion C proves the action fee of the skipped messages of operation M.
///
/// Both answers already belong to the configured wallet. They must come from
/// one block, run the wallet successfully with equal gas and storage fees,
/// and M must have skipped every message that C created. Each root fee must
/// be positive and contain its own action fee. The result is never zero.
fn composite_fee(
    operation: &EvaluatedEmulation,
    companion: &EvaluatedEmulation,
    messages: usize,
) -> Option<UnsignedDecimalString> {
    let operation_parts = consistent_composition(operation)?;
    let companion_parts = consistent_composition(companion)?;
    let proved = operation.wallet_succeeded
        && companion.wallet_succeeded
        && operation
            .delivery
            .is_some_and(|delivery| delivery.skipped_all(messages))
        && companion
            .delivery
            .is_some_and(|delivery| delivery.created_all(messages))
        && companion.summary.mc_block_seqno == operation.summary.mc_block_seqno
        && companion_parts.gas_used == operation_parts.gas_used
        && companion_parts.storage_fees == operation_parts.storage_fees;
    if !proved {
        return None;
    }
    #[allow(
        clippy::arithmetic_side_effects,
        reason = "a consistent composition rules out BigUint underflow and addition cannot overflow"
    )]
    let fee = operation.summary.wallet_fees_nanograms.as_biguint()
        - &operation_parts.total_action_fees
        + &companion_parts.total_action_fees;
    (fee != BigUint::default()).then(|| fee.into())
}

/// The root fee components of `emulation` when its root fee is positive and
/// contains the action fee; no other answer can price a message.
fn consistent_composition(emulation: &EvaluatedEmulation) -> Option<&RootComposition> {
    let parts = emulation.composition.as_ref()?;
    let total = emulation.summary.wallet_fees_nanograms.as_biguint();
    (total != &BigUint::default() && total >= &parts.total_action_fees).then_some(parts)
}

/// The refusal for an emulation in which the source wallet did not complete.
fn rejected_emulation(evaluated: &EvaluatedEmulation, diagnostic: &str) -> WalletClientError {
    WalletClientError::EmulationRejected {
        diagnostic: diagnostic.to_owned(),
        compute_exit_code: evaluated.compute_exit_code,
        action_result_code: evaluated.action_result_code,
    }
}

const CREATED_NONE: &str = "emulated wallet created none of the messages";
const CREATED_ONLY_SOME: &str = "emulated wallet created only some of the messages";
const DELIVERY_UNREPORTED: &str = "emulation did not report the wallet's message delivery";
const SPEND_UNPROVED: &str = "emulation did not establish the wallet's spend beyond the values";

/// The refusal of a default preview whose successful wallet transaction did
/// not create each of its `messages` outgoing messages, if any.
///
/// A skipped message alone does not prove insufficient funds, so this is an
/// emulation refusal; an answer that records the delivery nowhere fails.
fn delivery_refusal(evaluated: &EvaluatedEmulation, messages: usize) -> Option<WalletClientError> {
    match evaluated.message_creation(messages) {
        Some(MessageCreation::Every) => None,
        Some(MessageCreation::Nothing) => Some(rejected_emulation(evaluated, CREATED_NONE)),
        Some(MessageCreation::Partial) => Some(rejected_emulation(evaluated, CREATED_ONLY_SOME)),
        None => Some(WalletClientError::EmulationFailed {
            diagnostic: DELIVERY_UNREPORTED.to_owned(),
        }),
    }
}

impl WalletClient {
    /// Emulates `boc` for a preview and returns the emulation of a successful
    /// wallet transaction.
    ///
    /// Every error ends the preview: a provider, parse or wallet failure
    /// finishes it here, and after a lifecycle failure it has already ended.
    async fn emulate_preview_boc(
        &self,
        generation: u64,
        config: &WalletClientConfig,
        expected_source: &TonAddressString,
        emulation_request_id: HttpRequestId,
        boc: &Boc,
    ) -> Result<EvaluatedEmulation, WalletClientError> {
        let evaluated = self
            .evaluate_preview_boc(
                generation,
                config,
                expected_source,
                emulation_request_id,
                boc,
                None,
            )
            .await?
            .map_err(|error| self.preview_error(generation, error))?;

        if !evaluated.wallet_succeeded {
            return Err(self.preview_error(
                generation,
                rejected_emulation(
                    &evaluated,
                    "emulated transfer did not complete successfully",
                ),
            ));
        }

        Ok(evaluated)
    }

    /// Emulates one message for a preview without finishing the preview.
    ///
    /// The outer error is a lifecycle failure: the preview was replaced or
    /// cancelled, or the client shut down. The inner error is the public
    /// provider or parse failure, which the caller reports and finishes.
    /// `mc_block_seqno` pins the emulated state to that block.
    async fn evaluate_preview_boc(
        &self,
        generation: u64,
        config: &WalletClientConfig,
        expected_source: &TonAddressString,
        emulation_request_id: HttpRequestId,
        boc: &Boc,
        mc_block_seqno: Option<u32>,
    ) -> Result<Result<EvaluatedEmulation, WalletClientError>, WalletClientError> {
        let emulation_request =
            match build_emulation_request(config, emulation_request_id, boc, mc_block_seqno) {
                Ok(request) => request,
                Err(error) => {
                    return Ok(Err(WalletClientError::SendPreviewFailed {
                        diagnostic: bounded_diagnostic(error.to_string()),
                    }));
                }
            };

        Ok(self
            .execute_tracked_preview_request(generation, &emulation_request)
            .await?
            .and_then(|body| parse_emulation(&body, expected_source))
            .map_err(|error| {
                let not_accepted = is_message_not_accepted(&error);
                let diagnostic = bounded_diagnostic(error.developer_message);
                if not_accepted {
                    WalletClientError::EmulationMessageNotAccepted { diagnostic }
                } else {
                    WalletClientError::EmulationFailed { diagnostic }
                }
            }))
    }

    /// Emulates the exact operation of a preview that asked for its fee.
    ///
    /// A created operation is the default preview, and it is a quote only
    /// with the spend its answer establishes for `messages`. When the wallet
    /// skipped every message, `companion` is emulated in the same preview,
    /// pinned to the operation's block, to establish the operation's fee and
    /// spend. The outer error is a lifecycle failure; the inner one is the
    /// emulation error of the operation itself.
    async fn quote_operation(
        &self,
        generation: u64,
        config: &WalletClientConfig,
        emulation_request_id: HttpRequestId,
        boc: &Boc,
        messages: &[SendMessage],
        companion: impl FnOnce() -> Option<Boc>,
    ) -> Result<Result<OperationQuote, WalletClientError>, WalletClientError> {
        let evaluated = match self
            .evaluate_preview_boc(
                generation,
                config,
                &config.address,
                emulation_request_id,
                boc,
                None,
            )
            .await?
        {
            Ok(evaluated) => evaluated,
            Err(error) => return Ok(Err(error)),
        };
        if !evaluated.wallet_succeeded {
            return Ok(Err(rejected_emulation(
                &evaluated,
                "emulated transfer did not complete successfully",
            )));
        }

        let raw_fee = evaluated.summary.wallet_fees_nanograms.clone();
        let unusable = |operation_fee, operation_spend, error| {
            Ok(Ok(OperationQuote::Unusable(UnusableQuote {
                raw_fee: raw_fee.clone(),
                operation_fee,
                operation_spend,
                error,
            })))
        };
        match evaluated.delivery {
            Some(delivery) if delivery.created_all(messages.len()) => {
                if raw_fee.as_biguint() == &BigUint::default() {
                    return unusable(
                        None,
                        None,
                        WalletClientError::EmulationFailed {
                            diagnostic: "emulated wallet fee is zero".to_owned(),
                        },
                    );
                }
                match operation_spend(&raw_fee, &evaluated, messages) {
                    Some(spend) => Ok(Ok(OperationQuote::Created {
                        emulation: evaluated.summary,
                        spend,
                    })),
                    // The created operation's fee stands; without its spend
                    // the preview is no quote.
                    None => unusable(
                        Some(raw_fee.clone()),
                        None,
                        WalletClientError::EmulationFailed {
                            diagnostic: SPEND_UNPROVED.to_owned(),
                        },
                    ),
                }
            }
            Some(delivery) if delivery.skipped_all(messages.len()) => {
                let (operation_fee, operation_spend) = match companion() {
                    Some(companion) => self
                        .quote_companion(generation, config, &evaluated, messages, &companion)
                        .await?
                        .map_or((None, None), |(fee, spend)| (Some(fee), spend)),
                    None => (None, None),
                };
                unusable(
                    operation_fee,
                    operation_spend,
                    rejected_emulation(&evaluated, CREATED_NONE),
                )
            }
            Some(_) => unusable(
                None,
                None,
                rejected_emulation(&evaluated, CREATED_ONLY_SOME),
            ),
            None => unusable(
                None,
                None,
                WalletClientError::EmulationFailed {
                    diagnostic: DELIVERY_UNREPORTED.to_owned(),
                },
            ),
        }
    }

    /// Emulates the zero-value companion at the operation's block and returns
    /// the operation's fee when the two answers establish it, with the
    /// operation's spend on `messages` when the companion's forwarding fees
    /// establish that too.
    ///
    /// The companion request belongs to the same preview, so cancelling the
    /// preview cancels it too. Only lifecycle failures are errors; any other
    /// failure leaves the fee and the spend unknown.
    async fn quote_companion(
        &self,
        generation: u64,
        config: &WalletClientConfig,
        operation: &EvaluatedEmulation,
        messages: &[SendMessage],
        companion: &Boc,
    ) -> Result<Option<(UnsignedDecimalString, Option<UnsignedDecimalString>)>, WalletClientError>
    {
        if operation.composition.is_none() {
            return Ok(None);
        }
        let Ok(request_id) = self.allocate_preview_request_id(generation)? else {
            return Ok(None);
        };
        let evaluated = self
            .evaluate_preview_boc(
                generation,
                config,
                &config.address,
                request_id,
                companion,
                Some(operation.summary.mc_block_seqno),
            )
            .await?;
        Ok(evaluated.ok().and_then(|companion| {
            // The companion created the same messages outside their roots, so
            // its forwarding fees are the operation's own (see
            // `shortfall_companion`); the modes stay the operation's.
            let fee = composite_fee(operation, &companion, messages.len())?;
            let spend = operation_spend(&fee, &companion, messages);
            Some((fee, spend))
        }))
    }

    /// Allocates the identifier of a further request of the current preview.
    ///
    /// The outer error is a lifecycle failure; an exhausted identifier space
    /// is returned inside.
    fn allocate_preview_request_id(
        &self,
        generation: u64,
    ) -> Result<Result<HttpRequestId, WalletClientError>, WalletClientError> {
        let mut state = self.lock()?;
        ensure_running(&state)?;
        if !state.is_current(OperationFamily::Preview, generation) {
            return Err(WalletClientError::StateUnavailable);
        }
        Ok(state.allocate_request_id())
    }

    fn preview_error(&self, generation: u64, error: WalletClientError) -> WalletClientError {
        match self.finish_preview(generation) {
            Ok(()) => error,
            Err(state_error) => state_error,
        }
    }

    fn finish_preview(&self, generation: u64) -> Result<(), WalletClientError> {
        let mut state = self.lock()?;
        if state.is_current(OperationFamily::Preview, generation) {
            state.active_preview = None;
            Ok(())
        } else if state.shutdown {
            Err(WalletClientError::Shutdown)
        } else {
            Err(WalletClientError::StateUnavailable)
        }
    }

    fn start_preview_request(
        &self,
        generation: u64,
        request_id: HttpRequestId,
    ) -> Result<(), WalletClientError> {
        let mut state = self.lock()?;
        ensure_running(&state)?;
        let Some((active_generation, request_ids)) = state.active_preview.as_mut() else {
            return Err(WalletClientError::StateUnavailable);
        };
        if *active_generation != generation {
            return Err(WalletClientError::StateUnavailable);
        }
        request_ids.push(request_id);
        Ok(())
    }

    /// Executes a preview-owned provider request and returns its checked body.
    ///
    /// Tracking is finished after the transport completes and before its result
    /// is propagated, including for rejected responses.
    async fn execute_tracked_preview_request(
        &self,
        generation: u64,
        request: &HttpRequest,
    ) -> Result<Result<Vec<u8>, DomainError>, WalletClientError> {
        self.start_preview_request(generation, request.id)?;
        let result = self.transport.execute(request).await;
        self.finish_preview_request(generation, request.id)?;
        Ok(result)
    }

    fn finish_preview_request(
        &self,
        generation: u64,
        request_id: HttpRequestId,
    ) -> Result<(), WalletClientError> {
        let mut state = self.lock()?;
        ensure_running(&state)?;
        let Some((active_generation, request_ids)) = state.active_preview.as_mut() else {
            return Err(WalletClientError::StateUnavailable);
        };
        if *active_generation != generation {
            return Err(WalletClientError::StateUnavailable);
        }
        request_ids.retain(|active| *active != request_id);
        Ok(())
    }
}
