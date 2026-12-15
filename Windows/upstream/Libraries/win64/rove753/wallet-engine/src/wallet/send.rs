//! The private reducer for durable signed-message submission.
//!
//! The reducer produces directives for the wallet client. It never performs
//! callbacks itself. Its journal record prevents a second signature after an
//! ambiguous submission result.

use serde::{Deserialize, Serialize};

use crate::domain::{
    AccountStatus, JournalCompareExchange, JournalCompareExchangeResult, JournalKey, JournalRecord,
    PendingReason, ProtectedSecretRead, ProtectedSecretRef, ResolutionInfo, SecretAccessReason,
    SendIntent, SendPhase, SendRequest, SendSnapshot, bounded_diagnostic,
};
use crate::types::Boc;
use crate::{
    Base64Hash, NonEmptyString, SendExpiration, SendMessage, TonAddressString,
    UnsignedDecimalString,
};

const JOURNAL_SCHEMA_VERSION: u32 = 5;
const FIRST_JOURNAL_VERSION: u64 = 1;
// Keep the historical slot value so existing transfer journals remain readable.
pub(crate) const SEND_SLOT: &str = "outgoing-transfer";

/// Fresh chain state used to build a wallet transfer.
///
/// It is deliberately supplied to this reducer by the engine. Fetching and
/// parsing provider responses belongs to the HTTP workflow, not to the send
/// state machine.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct FreshSendAccount {
    /// The account state from the same fresh provider response used for this send.
    /// Frozen and unknown states stop the operation before secret authorization.
    pub status: AccountStatus,

    /// The current wallet contract sequence number.
    /// A new send after a submitted operation requires this value to increase.
    /// Nonexistent and uninitialized accounts can send only with a zero value.
    pub seqno: u32,
}

impl FreshSendAccount {
    /// Reports whether fresh chain state permits construction of a transfer.
    ///
    /// Active wallets can use any provider seqno. A wallet that does not yet
    /// have executable code can only send its deployment message at seqno zero.
    pub(crate) const fn permits_send(&self) -> bool {
        matches!(self.status, AccountStatus::Active)
            || (self.seqno == 0
                && matches!(
                    self.status,
                    AccountStatus::Nonexistent | AccountStatus::Uninitialized
                ))
    }

    pub(crate) const fn needs_state_init(&self) -> bool {
        !matches!(self.status, AccountStatus::Active)
    }
}

/// Signed material produced inside Rust after the host authorizes access to
/// the protected mnemonic. Secret bytes must not be retained in this value.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct PreparedTransfer {
    /// The caller identity for this send attempt.
    /// It links the prepared message to the immutable [`SendRequest`].
    pub operation_id: NonEmptyString,

    /// The application record that owns the source wallet and journal slot.
    pub record_id: NonEmptyString,

    /// The configured source address after the mnemonic-derived wallet matches it.
    pub source: TonAddressString,

    /// The Wallet V5 authenticated entry point used by the signed body.
    pub kind: SignedMessageKind,

    /// The complete ordered outgoing internal-message batch encoded into wallet actions.
    /// Caller-signed external BOCs use an empty batch.
    pub messages: Vec<SendMessage>,

    /// The fresh wallet sequence number signed into the wallet request.
    pub seqno: u32,

    /// Reports whether the complete message contains the wallet `StateInit`.
    /// Only an allowed nonactive account with sequence number zero uses it.
    pub needs_state_init: bool,

    /// The unsigned Unix expiration time signed into the wallet message.
    /// The engine derives it from provider time and the configured validity interval.
    pub valid_until: u64,

    /// The validated complete signed-message BOC.
    /// The journal preserves it after submission or handoff becomes irreversible.
    pub signed_boc: Boc,

    /// The complete signed-message hash in standard padded Base64.
    pub message_hash: Base64Hash,
}

/// Selects the Wallet V5 authenticated entry point and delivery channel.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum SignedMessageKind {
    /// `external_signed`, submitted through the configured provider.
    External,
    /// `internal_signed`, returned to a caller that supplies a relayer.
    Internal,
}

/// Full internal state. Public `SendPhase` intentionally remains a compact
/// UI projection while the engine coordinates host work.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum SendStage {
    /// The reducer validates the immutable request before it reads persistent state.
    Validating,
    /// The reducer waits for the shared wallet send slot from the durable journal.
    LoadingJournal,
    /// The engine fetches fresh status, synchronization time, and sequence number.
    FetchingFreshAccount,
    /// The platform requests user authorization and reads the protected mnemonic.
    Authorizing,
    /// Rust derives the source wallet and creates the signed external message.
    Preparing,
    /// The platform commits the exact signed BOC before any network submission.
    /// Cancellation becomes too late immediately before this stage starts.
    PersistingPrepared,
    /// The durable commit succeeded, but the submit HTTP request has not started.
    /// Cancellation remains too late because the BOC now survives a process failure.
    ReadyToSubmit,
    /// Toncenter can have received the submitted BOC.
    /// Cancellation is too late in this stage.
    Submitting,
    /// The submit result is ambiguous.
    /// This terminal stage blocks another signature until an external process resolves it.
    SubmissionUnknown,
    /// Toncenter returned an explicit success and the journal stores the terminal result.
    Submitted,
    /// The signed internal message is durable and has been returned to its caller.
    HandedOff,
    /// The signed external message was executed by an on-chain transaction.
    Confirmed,
    /// Another external message consumed the signed sequence number.
    Replaced,
    /// The sequence number of an internal signed request advanced without
    /// provider evidence identifying the exact competing request.
    SequenceNumberConsumed,
    /// The signed validity window and indexer margin elapsed without execution.
    Expired,
    /// An explicit same-sequence-number resend replaced this attempt.
    Superseded,
    /// A definite error stopped the operation or Toncenter explicitly rejected the BOC.
    Failed,
    /// Cancellation completed before the durable send boundary.
    Cancelled,
}

/// Events that can change the pure send reducer stage.
///
/// Host work and payload validation happen around this transition table. Keeping
/// stage movement here lets runtime code and bounded verification share one
/// authoritative model of the workflow order.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum SendEvent {
    Begin,
    JournalLoaded,
    FreshAccountLoaded,
    PreparedAccountLoaded,
    AuthorizationSucceeded,
    TransferPrepared,
    PreparedJournalPersisted,
    InternalMessageJournalPersisted,
    SubmissionStarted,
    SubmissionSucceeded,
    SubmissionUnknown,
    SubmissionRejected,
    TerminalJournalPersisted,
    JournalConflict,
    Cancel,
}

impl SendStage {
    /// Applies one reducer event without performing host work.
    ///
    /// `None` means that the event is out of order. Terminal submission results
    /// are absorbing until the separate resolver writes on-chain evidence.
    const fn transition(self, event: SendEvent) -> Option<Self> {
        match (self, event) {
            (Self::Validating, SendEvent::Begin) => Some(Self::LoadingJournal),
            (Self::LoadingJournal, SendEvent::JournalLoaded) => Some(Self::FetchingFreshAccount),
            (Self::FetchingFreshAccount, SendEvent::FreshAccountLoaded) => Some(Self::Authorizing),
            (Self::FetchingFreshAccount, SendEvent::PreparedAccountLoaded)
            | (Self::Authorizing, SendEvent::AuthorizationSucceeded) => Some(Self::Preparing),
            (Self::Preparing, SendEvent::TransferPrepared) => Some(Self::PersistingPrepared),
            (Self::PersistingPrepared, SendEvent::PreparedJournalPersisted) => {
                Some(Self::ReadyToSubmit)
            }
            (Self::PersistingPrepared, SendEvent::InternalMessageJournalPersisted) => {
                Some(Self::HandedOff)
            }
            (Self::ReadyToSubmit, SendEvent::SubmissionStarted) => Some(Self::Submitting),
            (Self::Submitting, SendEvent::SubmissionSucceeded) => Some(Self::Submitted),
            (Self::Submitting, SendEvent::SubmissionUnknown) => Some(Self::SubmissionUnknown),
            (Self::Submitting, SendEvent::SubmissionRejected) => Some(Self::Failed),
            (
                stage @ (Self::SubmissionUnknown
                | Self::Submitted
                | Self::HandedOff
                | Self::Failed
                | Self::Cancelled),
                SendEvent::TerminalJournalPersisted,
            ) => Some(stage),
            (stage, SendEvent::JournalConflict) if !stage.is_terminal() => Some(Self::Failed),
            (stage, SendEvent::Cancel) => Some(stage.after_cancellation()),
            _ => None,
        }
    }

    const fn public_phase(self) -> SendPhase {
        match self {
            Self::Validating | Self::LoadingJournal | Self::FetchingFreshAccount => {
                SendPhase::Validating
            }
            Self::Authorizing => SendPhase::Authorizing,
            Self::Preparing => SendPhase::Preparing,
            Self::PersistingPrepared => SendPhase::Persisting,
            Self::ReadyToSubmit => SendPhase::ReadyToSubmit,
            Self::Submitting => SendPhase::Submitting,
            Self::SubmissionUnknown => SendPhase::SubmissionUnknown,
            Self::Submitted => SendPhase::Submitted,
            Self::HandedOff => SendPhase::HandedOff,
            Self::Confirmed => SendPhase::Confirmed,
            Self::Replaced => SendPhase::Replaced,
            Self::SequenceNumberConsumed => SendPhase::SequenceNumberConsumed,
            Self::Expired => SendPhase::Expired,
            Self::Superseded => SendPhase::Superseded,
            Self::Failed => SendPhase::Failed,
            Self::Cancelled => SendPhase::Cancelled,
        }
    }

    const fn is_terminal(self) -> bool {
        matches!(
            self,
            Self::SubmissionUnknown
                | Self::Submitted
                | Self::HandedOff
                | Self::Confirmed
                | Self::Replaced
                | Self::SequenceNumberConsumed
                | Self::Expired
                | Self::Superseded
                | Self::Failed
                | Self::Cancelled
        )
    }

    const fn permits_replacement(self) -> bool {
        matches!(
            self,
            Self::Confirmed
                | Self::Replaced
                | Self::SequenceNumberConsumed
                | Self::Expired
                | Self::Superseded
                | Self::Failed
                | Self::Cancelled
        )
    }

    /// Reports whether an explicit caller override may replace this durable send.
    ///
    /// These stages all contain a complete signed BOC that can still execute.
    /// Earlier workflow stages indicate an invalid journal record and cannot be
    /// bypassed by a caller policy flag.
    const fn permits_forced_replacement(self) -> bool {
        matches!(
            self,
            Self::ReadyToSubmit
                | Self::Submitting
                | Self::SubmissionUnknown
                | Self::Submitted
                | Self::HandedOff
        )
    }

    /// Returns the stage produced by a cancellation request.
    ///
    /// A terminal result is immutable. Every nonterminal stage can still move
    /// to `Cancelled`; the coordinator separately enforces the earlier durable
    /// commit boundary before it invokes the reducer.
    const fn after_cancellation(self) -> Self {
        if self.is_terminal() {
            self
        } else {
            Self::Cancelled
        }
    }
}

/// The next capability the coordinator must perform without holding the
/// wallet-state mutex.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum SendDirective {
    LoadJournal(JournalKey),
    FetchFreshAccount,
    ReadProtectedSecret(ProtectedSecretRead),
    PrepareTransfer {
        request: SendRequest,
        account: FreshSendAccount,
    },
    PersistJournal(JournalCompareExchange),
    Submit {
        signed_boc: Boc,
        /// The normalized external-message hash in standard padded Base64.
        message_hash: Base64Hash,
    },
    HandOff {
        /// The complete signed internal message returned to a relayer client.
        internal_boc: Boc,
        /// The signed Unix expiration boundary.
        valid_until: u64,
    },
    Finished,
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub(crate) enum SendWorkflowError {
    #[error("invalid send transition from {from:?}: {event}")]
    InvalidTransition {
        from: SendStage,
        event: &'static str,
    },
    #[error("prepared transfer does not match the active send request")]
    PreparedTransferMismatch,
    #[error("send journal was changed by another operation")]
    JournalConflict,
    #[error("the previous submission outcome is unresolved")]
    PreviousSubmissionUnresolved,
    #[error("wallet account state {status:?} does not permit sending")]
    AccountUnavailable { status: AccountStatus },
    #[error("send journal record is invalid: {0}")]
    InvalidJournal(String),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
struct DurableSendRecord {
    /// The durable JSON schema version.
    /// A reader rejects unknown versions before it uses any other field.
    schema_version: u32,
    /// The caller identity of the send attempt.
    operation_id: NonEmptyString,
    /// The application record that owns the wallet-wide send slot.
    record_id: NonEmptyString,
    /// The validated source TON address.
    source: TonAddressString,
    /// The wallet-contract entry point and delivery channel.
    kind: SignedMessageKind,
    /// The complete ordered outgoing internal-message batch stored with the signed message.
    /// Caller-signed external BOCs use an empty batch.
    messages: Vec<SendMessage>,
    /// The wallet sequence number signed into the external message.
    seqno: u32,
    /// Reports whether the signed message contains the wallet `StateInit`.
    needs_state_init: bool,
    /// The unsigned Unix expiration time signed into the wallet message.
    valid_until: u64,
    /// The validated signed BOC.
    /// JSON clients receive it as standard padded Base64.
    #[serde(rename = "signed_boc_base64")]
    signed_boc: Boc,
    /// The normalized external-message hash in standard padded Base64.
    message_hash: Base64Hash,
    /// The reducer stage stored by the latest successful journal CAS.
    stage: SendStage,
    /// The optional receipt returned by the provider after submission.
    provider_reference: Option<String>,
    /// A bounded diagnostic for a failed or ambiguous terminal result.
    /// This value contains no recovery phrase, signed BOC, or host credential.
    diagnostic: Option<String>,
    /// Confirmed transaction hash retained as terminal evidence.
    #[serde(default)]
    confirmed_transaction_hash: Option<Base64Hash>,
    /// Confirmed transaction logical time retained as terminal evidence.
    #[serde(default)]
    confirmed_transaction_lt: Option<UnsignedDecimalString>,
}

/// Durable signed send that still needs chain evidence before replacement is safe.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) struct PendingSendRecord {
    pub(crate) journal_version: u64,
    pub(crate) operation_id: NonEmptyString,
    pub(crate) record_id: NonEmptyString,
    pub(crate) source: TonAddressString,
    pub(crate) kind: SignedMessageKind,
    pub(crate) seqno: u32,
    pub(crate) valid_until: u64,
    pub(crate) message_hash: Base64Hash,
    stage: SendStage,
    durable: DurableSendRecord,
    journal: JournalRecord,
}

/// One read-only resolution result for a durable signed send.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum SendResolution {
    Confirmed {
        transaction_hash: Base64Hash,
        transaction_lt: UnsignedDecimalString,
    },
    Replaced,
    SequenceNumberConsumed,
    Expired,
    StillPending(PendingReason),
}

impl PendingSendRecord {
    /// Returns the exact journal version inspected by the resolver for a
    /// non-terminal result that must not mutate durable state.
    pub(crate) fn current_journal(&self) -> JournalRecord {
        self.journal.clone()
    }

    /// Converts internal evidence into the public send snapshot while retaining
    /// the original operation identity and bounded submission diagnostic.
    pub(crate) fn snapshot(&self, resolution: &SendResolution) -> SendSnapshot {
        let (phase, transaction_hash, transaction_lt, pending_reason) = match resolution {
            SendResolution::Confirmed {
                transaction_hash,
                transaction_lt,
            } => (
                SendPhase::Confirmed,
                Some(transaction_hash.clone()),
                Some(transaction_lt.clone()),
                None,
            ),
            SendResolution::Replaced => (SendPhase::Replaced, None, None, None),
            SendResolution::SequenceNumberConsumed => {
                (SendPhase::SequenceNumberConsumed, None, None, None)
            }
            SendResolution::Expired => (SendPhase::Expired, None, None, None),
            SendResolution::StillPending(reason) => {
                (self.stage.public_phase(), None, None, Some(*reason))
            }
        };

        SendSnapshot {
            operation_id: Some(self.operation_id.clone()),
            phase,
            error_message: self.durable.diagnostic.clone(),
            resolution: Some(ResolutionInfo {
                transaction_hash,
                transaction_lt,
                pending_reason,
                can_force_retry: pending_reason.is_some()
                    && self.stage.permits_forced_replacement(),
                retry_after_hint_ms: pending_reason.map(|_| 4_000),
            }),
        }
    }

    /// Reports whether a new send can explicitly replace this unresolved record.
    pub(crate) const fn can_force_retry(&self) -> bool {
        self.stage.permits_forced_replacement()
    }

    /// Builds a forward-only CAS mutation for terminal evidence.
    ///
    /// `StillPending` intentionally produces no mutation: lack of evidence must
    /// never rewrite the durable record or unlock replacement signing.
    pub(crate) fn terminal_mutation(
        &self,
        resolution: &SendResolution,
    ) -> Result<Option<JournalCompareExchange>, SendWorkflowError> {
        // Resolution augments the existing forensic record instead of replacing
        // it with a smaller status object. The original signed BOC, seqno, and
        // intent remain available after a crash or a future schema migration.
        let (stage, transaction_hash, transaction_lt) = match resolution {
            SendResolution::Confirmed {
                transaction_hash,
                transaction_lt,
            } => (
                SendStage::Confirmed,
                Some(transaction_hash.clone()),
                Some(transaction_lt.clone()),
            ),
            SendResolution::Replaced => (SendStage::Replaced, None, None),
            SendResolution::SequenceNumberConsumed => {
                (SendStage::SequenceNumberConsumed, None, None)
            }
            SendResolution::Expired => (SendStage::Expired, None, None),
            SendResolution::StillPending(_) => return Ok(None),
        };

        let mut durable = self.durable.clone();
        durable.stage = stage;
        durable.diagnostic = None;
        durable.confirmed_transaction_hash = transaction_hash;
        durable.confirmed_transaction_lt = transaction_lt;
        let replacement_version = next_journal_version(Some(self.journal_version))?;

        Ok(Some(JournalCompareExchange {
            key: JournalKey {
                record_id: self.record_id.to_string(),
                slot: SEND_SLOT.to_owned(),
            },
            expected_version: Some(self.journal_version),
            replacement: JournalRecord {
                version: replacement_version,
                payload: serde_json::to_vec(&durable)
                    .map_err(|error| SendWorkflowError::InvalidJournal(error.to_string()))?,
            },
        }))
    }
}

/// Validates a journal record's wallet ownership and returns it only when its
/// stage still blocks replacement signing.
pub(crate) fn pending_send_record(
    record: &JournalRecord,
    record_id: &NonEmptyString,
    source: &TonAddressString,
) -> Result<Option<PendingSendRecord>, SendWorkflowError> {
    let durable = decode_durable_record(record)?;
    if &durable.record_id != record_id || &durable.source != source {
        return Err(SendWorkflowError::InvalidJournal(
            "record belongs to another wallet".to_owned(),
        ));
    }
    if durable.stage.permits_replacement() {
        return Ok(None);
    }

    Ok(Some(PendingSendRecord {
        journal_version: record.version,
        operation_id: durable.operation_id.clone(),
        record_id: durable.record_id.clone(),
        source: durable.source.clone(),
        kind: durable.kind,
        seqno: durable.seqno,
        valid_until: durable.valid_until,
        message_hash: durable.message_hash.clone(),
        stage: durable.stage,
        durable,
        journal: record.clone(),
    }))
}

/// Reads a resolver terminal from a competing CAS winner, requiring complete
/// transaction evidence for `Confirmed` records.
pub(crate) fn terminal_send_resolution(
    record: &JournalRecord,
    record_id: &NonEmptyString,
    source: &TonAddressString,
) -> Result<Option<SendResolution>, SendWorkflowError> {
    let durable = decode_durable_record(record)?;
    if &durable.record_id != record_id || &durable.source != source {
        return Err(SendWorkflowError::InvalidJournal(
            "record belongs to another wallet".to_owned(),
        ));
    }

    match durable.stage {
        SendStage::Confirmed => Ok(Some(SendResolution::Confirmed {
            transaction_hash: durable.confirmed_transaction_hash.ok_or_else(|| {
                SendWorkflowError::InvalidJournal(
                    "confirmed record has no transaction hash".to_owned(),
                )
            })?,
            transaction_lt: durable.confirmed_transaction_lt.ok_or_else(|| {
                SendWorkflowError::InvalidJournal(
                    "confirmed record has no transaction logical time".to_owned(),
                )
            })?,
        })),
        SendStage::Replaced => Ok(Some(SendResolution::Replaced)),
        SendStage::SequenceNumberConsumed => Ok(Some(SendResolution::SequenceNumberConsumed)),
        SendStage::Expired => Ok(Some(SendResolution::Expired)),
        SendStage::Validating
        | SendStage::LoadingJournal
        | SendStage::FetchingFreshAccount
        | SendStage::Authorizing
        | SendStage::Preparing
        | SendStage::PersistingPrepared
        | SendStage::ReadyToSubmit
        | SendStage::Submitting
        | SendStage::SubmissionUnknown
        | SendStage::Submitted
        | SendStage::HandedOff
        | SendStage::Superseded
        | SendStage::Failed
        | SendStage::Cancelled => Ok(None),
    }
}

/// Reconstructs observable send state during restart even when the journal is
/// already terminal and no provider request is necessary.
pub(crate) fn send_snapshot_from_journal(
    record: &JournalRecord,
    record_id: &NonEmptyString,
    source: &TonAddressString,
) -> Result<SendSnapshot, SendWorkflowError> {
    let durable = decode_durable_record(record)?;
    if &durable.record_id != record_id || &durable.source != source {
        return Err(SendWorkflowError::InvalidJournal(
            "record belongs to another wallet".to_owned(),
        ));
    }

    let resolution = match durable.stage {
        SendStage::Confirmed => Some(ResolutionInfo {
            transaction_hash: durable.confirmed_transaction_hash,
            transaction_lt: durable.confirmed_transaction_lt,
            pending_reason: None,
            can_force_retry: false,
            retry_after_hint_ms: None,
        }),
        SendStage::Replaced
        | SendStage::SequenceNumberConsumed
        | SendStage::Expired
        | SendStage::Superseded => Some(ResolutionInfo {
            transaction_hash: None,
            transaction_lt: None,
            pending_reason: None,
            can_force_retry: false,
            retry_after_hint_ms: None,
        }),
        SendStage::Validating
        | SendStage::LoadingJournal
        | SendStage::FetchingFreshAccount
        | SendStage::Authorizing
        | SendStage::Preparing
        | SendStage::PersistingPrepared => Some(ResolutionInfo {
            transaction_hash: None,
            transaction_lt: None,
            pending_reason: Some(PendingReason::AwaitingWindow),
            can_force_retry: false,
            retry_after_hint_ms: Some(4_000),
        }),
        SendStage::ReadyToSubmit
        | SendStage::Submitting
        | SendStage::SubmissionUnknown
        | SendStage::Submitted
        | SendStage::HandedOff => Some(ResolutionInfo {
            transaction_hash: None,
            transaction_lt: None,
            pending_reason: Some(PendingReason::AwaitingWindow),
            can_force_retry: true,
            retry_after_hint_ms: Some(4_000),
        }),
        SendStage::Failed | SendStage::Cancelled => None,
    };

    Ok(SendSnapshot {
        operation_id: Some(durable.operation_id),
        phase: durable.stage.public_phase(),
        error_message: durable.diagnostic,
        resolution,
    })
}

/// Pure send reducer. The owning coordinator invokes callbacks between reducer
/// calls. It invokes no callback while the reducer is borrowed.
#[derive(Debug, Clone)]
pub(crate) struct SendWorkflow {
    /// The application record that owns the source wallet and shared send journal slot.
    record_id: NonEmptyString,

    /// The expected wallet address from the client configuration.
    /// Secret authorization succeeds only when mnemonic derivation produces this address.
    source: TonAddressString,

    /// The immutable caller intent for this operation.
    request: SendRequest,

    /// The authenticated wallet entry point and delivery channel for this operation.
    kind: SignedMessageKind,

    /// The wallet-level protected secret used only by the local signing path.
    local_secret_ref: Option<ProtectedSecretRef>,

    /// The current reducer stage.
    /// Each reducer method accepts only its documented predecessor stage.
    stage: SendStage,

    /// Fresh provider state captured before secret authorization.
    /// Preparation uses the same status and sequence number that passed reducer validation.
    fresh_account: Option<FreshSendAccount>,

    /// The signed message produced after authorization.
    /// If this value exists, cancellation must persist a terminal journal record.
    prepared: Option<PreparedTransfer>,

    /// The journal version used by the next compare-and-swap operation.
    /// A missing value means that the shared wallet slot did not exist.
    journal_version: Option<u64>,

    /// The optional provider receipt stored with a successful terminal record.
    provider_reference: Option<String>,

    /// A bounded developer diagnostic for failed or ambiguous terminal states.
    /// This value must not contain the mnemonic, signed BOC, or host credential.
    diagnostic: Option<String>,
}

impl SendWorkflow {
    pub(crate) const fn new(
        record_id: NonEmptyString,
        source: TonAddressString,
        request: SendRequest,
        local_secret_ref: ProtectedSecretRef,
    ) -> Self {
        Self::new_with_kind(
            record_id,
            source,
            request,
            Some(local_secret_ref),
            SignedMessageKind::External,
        )
    }

    /// Creates a workflow that durably hands an internal signed message to its caller.
    pub(crate) const fn new_internal(
        record_id: NonEmptyString,
        source: TonAddressString,
        request: SendRequest,
        local_secret_ref: ProtectedSecretRef,
    ) -> Self {
        Self::new_with_kind(
            record_id,
            source,
            request,
            Some(local_secret_ref),
            SignedMessageKind::Internal,
        )
    }

    /// Creates a workflow for a caller-signed external BOC that still uses the
    /// wallet-wide journal, submission, and resolution state machine.
    pub(crate) const fn new_prepared_external(
        record_id: NonEmptyString,
        source: TonAddressString,
        operation_id: NonEmptyString,
        force: bool,
        valid_until: u64,
    ) -> Self {
        Self::new_with_kind(
            record_id,
            source,
            SendRequest {
                operation_id,
                force,
                intent: SendIntent {
                    expiration: SendExpiration::Exact {
                        unix_timestamp: valid_until,
                    },
                    messages: Vec::new(),
                },
            },
            None,
            SignedMessageKind::External,
        )
    }

    /// Initializes the reducer for one explicit signed-message delivery channel.
    const fn new_with_kind(
        record_id: NonEmptyString,
        source: TonAddressString,
        request: SendRequest,
        local_secret_ref: Option<ProtectedSecretRef>,
        kind: SignedMessageKind,
    ) -> Self {
        Self {
            record_id,
            source,
            request,
            kind,
            local_secret_ref,
            stage: SendStage::Validating,
            fresh_account: None,
            prepared: None,
            journal_version: None,
            provider_reference: None,
            diagnostic: None,
        }
    }

    pub(crate) fn snapshot(&self) -> SendSnapshot {
        SendSnapshot {
            operation_id: Some(self.request.operation_id.clone()),
            phase: self.stage.public_phase(),
            error_message: self.diagnostic.clone(),
            resolution: None,
        }
    }

    pub(crate) fn begin(&mut self) -> Result<SendDirective, SendWorkflowError> {
        self.apply_event(SendEvent::Begin, "begin")?;

        Ok(SendDirective::LoadJournal(self.journal_key()))
    }

    /// Seeds the compare-and-swap version of the wallet-level send slot.
    ///
    /// Only an absent slot, a safely terminal prior operation, or an explicit
    /// override for a complete signed BOC can seed the next journal version.
    pub(crate) fn journal_loaded(
        &mut self,
        record: Option<JournalRecord>,
    ) -> Result<SendDirective, SendWorkflowError> {
        let next_stage = self.next_stage(SendEvent::JournalLoaded, "journal_loaded")?;

        self.journal_version = match record {
            None => None,
            Some(record) => {
                let durable = decode_durable_record(&record)?;
                if durable.record_id != self.record_id || durable.source != self.source {
                    return Err(SendWorkflowError::InvalidJournal(
                        "record belongs to another wallet".to_owned(),
                    ));
                }

                if durable.stage.permits_replacement()
                    || (self.request.force && durable.stage.permits_forced_replacement())
                {
                    Some(record.version)
                } else {
                    return Err(SendWorkflowError::PreviousSubmissionUnresolved);
                }
            }
        };

        self.stage = next_stage;

        Ok(SendDirective::FetchFreshAccount)
    }

    pub(crate) fn fresh_account_loaded(
        &mut self,
        account: FreshSendAccount,
    ) -> Result<SendDirective, SendWorkflowError> {
        let next_stage = self.next_stage(SendEvent::FreshAccountLoaded, "fresh_account_loaded")?;

        if !account.permits_send() {
            return Err(SendWorkflowError::AccountUnavailable {
                status: account.status,
            });
        }

        self.fresh_account = Some(account);
        self.stage = next_stage;
        self.read_secret_directive()
    }

    /// Validates fresh chain state for an already signed external BOC without
    /// requesting a protected secret or creating another signed message.
    pub(crate) fn prepared_account_loaded(
        &mut self,
        account: FreshSendAccount,
    ) -> Result<(), SendWorkflowError> {
        let next_stage =
            self.next_stage(SendEvent::PreparedAccountLoaded, "prepared_account_loaded")?;

        if !account.permits_send() {
            return Err(SendWorkflowError::AccountUnavailable {
                status: account.status,
            });
        }

        self.fresh_account = Some(account);
        self.stage = next_stage;
        Ok(())
    }

    /// Marks successful host authorization.
    ///
    /// The reducer does not accept or retain the secret. The coordinator passes
    /// it directly to the wallet transfer builder and zeroizes its temporary buffer.
    pub(crate) fn authorization_succeeded(&mut self) -> Result<SendDirective, SendWorkflowError> {
        let next_stage =
            self.next_stage(SendEvent::AuthorizationSucceeded, "authorization_succeeded")?;
        let account = self
            .fresh_account
            .clone()
            .ok_or(SendWorkflowError::InvalidTransition {
                from: self.stage,
                event: "authorization_without_fresh_account",
            })?;

        self.stage = next_stage;

        Ok(SendDirective::PrepareTransfer {
            request: self.request.clone(),
            account,
        })
    }

    pub(crate) fn transfer_prepared(
        &mut self,
        prepared: PreparedTransfer,
    ) -> Result<SendDirective, SendWorkflowError> {
        let next_stage = self.next_stage(SendEvent::TransferPrepared, "transfer_prepared")?;
        self.validate_prepared(&prepared)?;

        self.prepared = Some(prepared);
        self.stage = next_stage;

        self.persist_directive()
    }

    pub(crate) fn journal_persisted(
        &mut self,
        result: &JournalCompareExchangeResult,
    ) -> Result<SendDirective, SendWorkflowError> {
        if !result.applied {
            self.apply_event(SendEvent::JournalConflict, "journal_conflict")?;
            self.diagnostic = Some(bounded_diagnostic(
                "Another send operation changed the journal",
            ));
            return Err(SendWorkflowError::JournalConflict);
        }

        let event = if self.stage == SendStage::PersistingPrepared {
            match self.kind {
                SignedMessageKind::External => SendEvent::PreparedJournalPersisted,
                SignedMessageKind::Internal => SendEvent::InternalMessageJournalPersisted,
            }
        } else {
            SendEvent::TerminalJournalPersisted
        };
        let next_stage = self.next_stage(event, "journal_persisted")?;
        let next_version = next_journal_version(self.journal_version)?;
        self.journal_version = Some(next_version);
        self.stage = next_stage;

        match next_stage {
            SendStage::ReadyToSubmit => {
                let prepared = self.prepared_ref()?;
                Ok(SendDirective::Submit {
                    signed_boc: prepared.signed_boc.clone(),
                    message_hash: prepared.message_hash.clone(),
                })
            }
            SendStage::HandedOff => {
                let prepared = self.prepared_ref()?;
                Ok(SendDirective::HandOff {
                    internal_boc: prepared.signed_boc.clone(),
                    valid_until: prepared.valid_until,
                })
            }
            SendStage::SubmissionUnknown
            | SendStage::Submitted
            | SendStage::Failed
            | SendStage::Cancelled => Ok(SendDirective::Finished),
            stage @ (SendStage::Validating
            | SendStage::LoadingJournal
            | SendStage::FetchingFreshAccount
            | SendStage::Authorizing
            | SendStage::Preparing
            | SendStage::PersistingPrepared
            | SendStage::Submitting
            | SendStage::Confirmed
            | SendStage::Replaced
            | SendStage::SequenceNumberConsumed
            | SendStage::Expired
            | SendStage::Superseded) => Err(SendWorkflowError::InvalidTransition {
                from: stage,
                event: "journal_persisted",
            }),
        }
    }

    pub(crate) fn submission_started(&mut self) -> Result<(), SendWorkflowError> {
        self.apply_event(SendEvent::SubmissionStarted, "submission_started")?;

        Ok(())
    }

    pub(crate) fn submission_succeeded(
        &mut self,
        provider_reference: Option<String>,
    ) -> Result<SendDirective, SendWorkflowError> {
        self.apply_event(SendEvent::SubmissionSucceeded, "submission_succeeded")?;

        self.provider_reference = provider_reference;
        self.diagnostic = None;

        self.persist_directive()
    }

    /// A timeout or connection loss after submission is not a definite
    /// failure. The provider can have accepted the exact persisted BOC.
    /// This remains pending until the resolver records chain evidence. A new
    /// transfer cannot be signed while this journal record is unresolved.
    pub(crate) fn submission_unknown(
        &mut self,
        diagnostic: String,
    ) -> Result<SendDirective, SendWorkflowError> {
        self.apply_event(SendEvent::SubmissionUnknown, "submission_unknown")?;

        self.diagnostic = Some(bounded_diagnostic(diagnostic));

        self.persist_directive()
    }

    pub(crate) fn submission_rejected(
        &mut self,
        diagnostic: String,
    ) -> Result<SendDirective, SendWorkflowError> {
        self.apply_event(SendEvent::SubmissionRejected, "submission_rejected")?;
        self.diagnostic = Some(bounded_diagnostic(diagnostic));

        self.persist_directive()
    }

    pub(crate) fn cancel(&mut self) -> Result<SendDirective, SendWorkflowError> {
        let cancelled_stage = self.stage.transition(SendEvent::Cancel).ok_or(
            SendWorkflowError::InvalidTransition {
                from: self.stage,
                event: "cancel",
            },
        )?;
        if cancelled_stage == self.stage {
            return Ok(SendDirective::Finished);
        }

        self.stage = cancelled_stage;

        if self.prepared.is_some() {
            self.persist_directive()
        } else {
            Ok(SendDirective::Finished)
        }
    }

    fn persist_directive(&self) -> Result<SendDirective, SendWorkflowError> {
        let record = self.journal_record()?;

        Ok(SendDirective::PersistJournal(JournalCompareExchange {
            key: self.journal_key(),
            expected_version: self.journal_version,
            replacement: JournalRecord {
                version: next_journal_version(self.journal_version)?,
                payload: serde_json::to_vec(&record)
                    .map_err(|error| SendWorkflowError::InvalidJournal(error.to_string()))?,
            },
        }))
    }

    fn journal_record(&self) -> Result<DurableSendRecord, SendWorkflowError> {
        let prepared = self.prepared_ref()?;

        Ok(DurableSendRecord {
            schema_version: JOURNAL_SCHEMA_VERSION,
            operation_id: prepared.operation_id.clone(),
            record_id: prepared.record_id.clone(),
            source: prepared.source.clone(),
            kind: prepared.kind,
            messages: prepared.messages.clone(),
            seqno: prepared.seqno,
            needs_state_init: prepared.needs_state_init,
            valid_until: prepared.valid_until,
            signed_boc: prepared.signed_boc.clone(),
            message_hash: prepared.message_hash.clone(),
            stage: match (self.stage, self.kind) {
                (SendStage::PersistingPrepared, SignedMessageKind::External) => {
                    SendStage::ReadyToSubmit
                }
                (SendStage::PersistingPrepared, SignedMessageKind::Internal) => {
                    SendStage::HandedOff
                }
                (stage, _) => stage,
            },
            provider_reference: self.provider_reference.clone(),
            diagnostic: self.diagnostic.clone(),
            confirmed_transaction_hash: None,
            confirmed_transaction_lt: None,
        })
    }

    fn journal_key(&self) -> JournalKey {
        JournalKey {
            record_id: self.record_id.to_string(),
            slot: SEND_SLOT.to_owned(),
        }
    }

    fn read_secret_directive(&self) -> Result<SendDirective, SendWorkflowError> {
        let secret_ref =
            self.local_secret_ref
                .clone()
                .ok_or(SendWorkflowError::InvalidTransition {
                    from: self.stage,
                    event: "protected_secret_required",
                })?;
        Ok(SendDirective::ReadProtectedSecret(ProtectedSecretRead {
            secret_ref,
            reason: SecretAccessReason::SignTransfer,
            prompt: "Authenticate to sign this wallet transaction".to_owned(),
        }))
    }

    fn prepared_ref(&self) -> Result<&PreparedTransfer, SendWorkflowError> {
        self.prepared
            .as_ref()
            .ok_or(SendWorkflowError::InvalidTransition {
                from: self.stage,
                event: "prepared_transfer_required",
            })
    }

    fn validate_prepared(&self, prepared: &PreparedTransfer) -> Result<(), SendWorkflowError> {
        let account = self
            .fresh_account
            .as_ref()
            .ok_or(SendWorkflowError::PreparedTransferMismatch)?;
        if prepared.operation_id != self.request.operation_id
            || prepared.record_id != self.record_id
            || prepared.source != self.source
            || prepared.kind != self.kind
            || prepared.messages != self.request.intent.messages
            || matches!(
                &self.request.intent.expiration,
                SendExpiration::Exact { unix_timestamp }
                    if prepared.valid_until != *unix_timestamp
            )
            || prepared.seqno != account.seqno
            || prepared.needs_state_init != account.needs_state_init()
        {
            return Err(SendWorkflowError::PreparedTransferMismatch);
        }

        Ok(())
    }

    fn next_stage(
        &self,
        event: SendEvent,
        event_name: &'static str,
    ) -> Result<SendStage, SendWorkflowError> {
        self.stage
            .transition(event)
            .ok_or(SendWorkflowError::InvalidTransition {
                from: self.stage,
                event: event_name,
            })
    }

    fn apply_event(
        &mut self,
        event: SendEvent,
        event_name: &'static str,
    ) -> Result<(), SendWorkflowError> {
        self.stage = self.next_stage(event, event_name)?;
        Ok(())
    }
}

fn decode_durable_record(record: &JournalRecord) -> Result<DurableSendRecord, SendWorkflowError> {
    if record.version == 0 {
        return Err(SendWorkflowError::InvalidJournal(
            "version must be positive".to_owned(),
        ));
    }

    let durable: DurableSendRecord = serde_json::from_slice(&record.payload)
        .map_err(|error| SendWorkflowError::InvalidJournal(error.to_string()))?;

    if durable.schema_version != JOURNAL_SCHEMA_VERSION {
        return Err(SendWorkflowError::InvalidJournal(
            "unsupported schema version".to_owned(),
        ));
    }

    if durable.stage == SendStage::Confirmed
        && (durable.confirmed_transaction_hash.is_none()
            || durable
                .confirmed_transaction_lt
                .as_ref()
                .is_none_or(|lt| lt.try_to::<u64>().is_err()))
    {
        return Err(SendWorkflowError::InvalidJournal(
            "confirmed record evidence is invalid".to_owned(),
        ));
    }

    Ok(durable)
}

fn next_journal_version(current: Option<u64>) -> Result<u64, SendWorkflowError> {
    match current {
        Some(version) => version
            .checked_add(1)
            .ok_or_else(|| SendWorkflowError::InvalidJournal("version exhausted".to_owned())),
        None => Ok(FIRST_JOURNAL_VERSION),
    }
}
