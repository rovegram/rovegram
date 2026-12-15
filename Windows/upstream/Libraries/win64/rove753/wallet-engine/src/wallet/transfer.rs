//! Wallet transfer construction and signing.
//!
//! The wallet client passes mnemonic bytes to this private module only after
//! host authorization. The module returns a signed BOC and its normalized
//! external-message hash in standard padded Base64.

use std::str::Utf8Error;

use ton::block_tlb::{
    CommonMsgInfo, CommonMsgInfoExtIn, CommonMsgInfoInt, Msg, SEND_MODE_CARRY_ALL_BALANCE,
    SEND_MODE_IGNORE_ERRORS, SEND_MODE_PAY_FEES_SEPARATELY, StateInit,
};
use ton::errors::TonError;
use ton::tep::snake_data::SnakeData;
use ton::ton_core::cell::TonCell;
use ton::ton_core::errors::TonCoreError;
use ton::ton_core::traits::tlb::TLB;
use ton::ton_core::types::TonAddress;
use ton::ton_core::types::tlb_core::{MsgAddressExt, TLBCoins, TLBEitherRef};
use ton::ton_wallet::{
    WALLET_SUBWALLET_ID_DEFAULT, WALLET_SUBWALLET_ID_DEFAULT_TESTNET, WalletVersion,
};

use crate::types::{Boc, BocError};
use crate::{
    Base64Hash, Base64HashError, Network, NonEmptyString, SendAmount, SendBocRequest,
    SendIntentError, SendMessage, SendMessageBody, SendPreviewRequest, SendRequest,
    TonAddressString,
};

use super::crypto::{WalletCryptoError, derive_wallet, derive_wallet_public_state};
use super::send::{FreshSendAccount, PreparedTransfer, SignedMessageKind};

const EXACT_AMOUNT_SEND_MODE: u8 = SEND_MODE_PAY_FEES_SEPARATELY | SEND_MODE_IGNORE_ERRORS;
const ALL_BALANCE_SEND_MODE: u8 = SEND_MODE_CARRY_ALL_BALANCE | SEND_MODE_IGNORE_ERRORS;
#[derive(Debug, thiserror::Error)]
pub(crate) enum TransferError {
    #[error("mnemonic is not valid UTF-8")]
    MnemonicEncoding(#[source] Utf8Error),
    #[error("wallet derivation failed")]
    WalletDerivation(#[source] WalletCryptoError),
    #[error("transfer amount exceeds the TON coin representation")]
    AmountOutOfRange,
    #[error(transparent)]
    InvalidIntent(#[from] SendIntentError),
    #[error("transfer expiration timestamp exceeds the wallet uint32 field")]
    ExpirationOutOfRange,
    #[error("wallet public key does not derive the configured source address")]
    PublicKeyMismatch,
    #[error("a rotated recovery phrase requires an already deployed wallet")]
    RotatedWalletRequiresActiveAccount,
    #[error("internal message construction failed")]
    InternalMessage(#[source] TonCoreError),
    #[error("external message signing failed")]
    ExternalMessage(#[source] TonError),
    #[error("signed message normalization failed")]
    MessageNormalization(#[source] TonCoreError),
    #[error("normalized message hash calculation failed")]
    MessageHash(#[source] TonCoreError),
    #[error("normalized message hash has an invalid size")]
    InvalidMessageHash(#[source] Base64HashError),
    #[error("signed BOC encoding failed")]
    BocEncoding(#[source] TonCoreError),
    #[error("signed BOC validation failed")]
    InvalidBoc(#[source] BocError),
    #[error("prepared BOC is not an incoming external message")]
    PreparedMessageNotExternal,
    #[error("prepared BOC destination does not match the configured wallet")]
    PreparedMessageDestinationMismatch,
}

/// Normalizes a caller-signed external message into the same durable material
/// used by locally signed transfers.
pub(crate) fn prepare_signed_boc(
    record_id: &NonEmptyString,
    source: &TonAddressString,
    request: &SendBocRequest,
) -> Result<PreparedTransfer, TransferError> {
    let _ = u32::try_from(request.valid_until).map_err(|_| TransferError::ExpirationOutOfRange)?;
    let root = TonCell::from_boc(request.signed_boc.as_bytes().to_vec())
        .map_err(TransferError::MessageNormalization)?;
    let normalized =
        Msg::<TonCell>::from_cell(&root).map_err(TransferError::MessageNormalization)?;
    let CommonMsgInfo::ExtIn(info) = &normalized.info else {
        return Err(TransferError::PreparedMessageNotExternal);
    };
    if info.dst != source.as_address().to_msg_address_int() {
        return Err(TransferError::PreparedMessageDestinationMismatch);
    }

    let message_hash_bytes = normalized
        .cell_hash_normalized()
        .map_err(TransferError::MessageHash)?;
    let message_hash = Base64Hash::from_bytes(message_hash_bytes.as_slice())
        .map_err(TransferError::InvalidMessageHash)?;

    Ok(PreparedTransfer {
        operation_id: request.operation_id.clone(),
        record_id: record_id.clone(),
        source: source.clone(),
        kind: SignedMessageKind::External,
        messages: Vec::new(),
        seqno: request.seqno,
        needs_state_init: normalized.state_init().is_some(),
        valid_until: request.valid_until,
        signed_boc: request.signed_boc.clone(),
        message_hash,
    })
}

pub(crate) fn prepare_transfer(
    mnemonic_bytes: &[u8],
    record_id: &NonEmptyString,
    source: &TonAddressString,
    network: Network,
    request: &SendRequest,
    account: &FreshSendAccount,
    valid_until: u64,
) -> Result<PreparedTransfer, TransferError> {
    let mnemonic = std::str::from_utf8(mnemonic_bytes).map_err(TransferError::MnemonicEncoding)?;
    let wallet = derive_wallet(mnemonic, network).map_err(TransferError::WalletDerivation)?;
    if account.needs_state_init() && !wallet.is_pre_rotation() {
        return Err(TransferError::RotatedWalletRequiresActiveAccount);
    }
    let _ = request.intent.exact_value_total_for_external()?;
    let messages = request.intent.messages.clone();
    let (internal, send_modes) = build_internal_messages(&messages)?;

    // Provider and journal timestamps remain u64. Narrow only at the protocol
    // boundary because wallet V5 serializes valid_until as uint32.
    let wallet_valid_until =
        u32::try_from(valid_until).map_err(|_| TransferError::ExpirationOutOfRange)?;

    let external = wallet
        .create_ext_in_msg_with_modes(
            internal,
            send_modes,
            account.seqno,
            wallet_valid_until,
            account.needs_state_init(),
        )
        .map_err(TransferError::ExternalMessage)?;

    let normalized =
        Msg::<TonCell>::from_cell(&external).map_err(TransferError::MessageNormalization)?;
    let message_hash_bytes = normalized
        .cell_hash_normalized()
        .map_err(TransferError::MessageHash)?;
    let message_hash = Base64Hash::from_bytes(message_hash_bytes.as_slice())
        .map_err(TransferError::InvalidMessageHash)?;
    let signed_boc = Boc::try_from(external.to_boc().map_err(TransferError::BocEncoding)?)
        .map_err(TransferError::InvalidBoc)?;

    Ok(PreparedTransfer {
        operation_id: request.operation_id.clone(),
        record_id: record_id.clone(),
        source: source.clone(),
        kind: SignedMessageKind::External,
        messages,
        seqno: account.seqno,
        needs_state_init: account.needs_state_init(),
        valid_until,
        signed_boc,
        message_hash,
    })
}

/// Builds a complete owner-signed internal message without submitting it.
///
/// The returned BOC can be handed to a TON Connect dApp or another relayer
/// client. It contains the wallet destination, signed body, and deployment
/// `StateInit` when fresh account state requires it.
pub(crate) fn prepare_internal_signed_transfer(
    mnemonic_bytes: &[u8],
    record_id: &NonEmptyString,
    source: &TonAddressString,
    network: Network,
    request: &SendRequest,
    account: &FreshSendAccount,
    valid_until: u64,
) -> Result<PreparedTransfer, TransferError> {
    let mnemonic = std::str::from_utf8(mnemonic_bytes).map_err(TransferError::MnemonicEncoding)?;
    let wallet = derive_wallet(mnemonic, network).map_err(TransferError::WalletDerivation)?;
    if account.needs_state_init() && !wallet.is_pre_rotation() {
        return Err(TransferError::RotatedWalletRequiresActiveAccount);
    }
    let _ = request.intent.exact_value_total()?;
    let messages = request.intent.messages.clone();
    let (internal, send_modes) = build_internal_messages(&messages)?;
    let wallet_valid_until =
        u32::try_from(valid_until).map_err(|_| TransferError::ExpirationOutOfRange)?;

    let signed = wallet
        .create_internal_signed_msg_with_modes(
            internal,
            send_modes,
            account.seqno,
            wallet_valid_until,
            account.needs_state_init(),
        )
        .map_err(TransferError::ExternalMessage)?;
    let message =
        Msg::<TonCell>::from_cell(&signed).map_err(TransferError::MessageNormalization)?;
    let message_hash = Base64Hash::from_bytes(
        message
            .cell_hash()
            .map_err(TransferError::MessageHash)?
            .as_slice(),
    )
    .map_err(TransferError::InvalidMessageHash)?;
    let signed_boc = Boc::try_from(signed.to_boc().map_err(TransferError::BocEncoding)?)
        .map_err(TransferError::InvalidBoc)?;

    Ok(PreparedTransfer {
        operation_id: request.operation_id.clone(),
        record_id: record_id.clone(),
        source: source.clone(),
        kind: SignedMessageKind::Internal,
        messages,
        seqno: account.seqno,
        needs_state_init: account.needs_state_init(),
        valid_until,
        signed_boc,
        message_hash,
    })
}

/// Builds both supported delivery forms from one account snapshot and expiry.
///
/// The internal form signs `gasless_request` when given, otherwise `request`.
#[allow(
    clippy::too_many_arguments,
    reason = "both delivery forms must be signed from one explicit account snapshot and expiry"
)]
pub(crate) fn prepare_transfer_pair(
    mnemonic_bytes: &[u8],
    record_id: &NonEmptyString,
    source: &TonAddressString,
    network: Network,
    request: &SendRequest,
    gasless_request: Option<&SendRequest>,
    account: &FreshSendAccount,
    valid_until: u64,
) -> Result<(PreparedTransfer, PreparedTransfer), TransferError> {
    let external = prepare_transfer(
        mnemonic_bytes,
        record_id,
        source,
        network,
        request,
        account,
        valid_until,
    )?;
    let internal = prepare_internal_signed_transfer(
        mnemonic_bytes,
        record_id,
        source,
        network,
        gasless_request.unwrap_or(request),
        account,
        valid_until,
    )?;
    Ok((external, internal))
}

/// Builds a complete wallet transfer with a placeholder signature.
///
/// Toncenter validates the message body and actions with `ignore_chksig=true`.
/// An uninitialized wallet also receives its deterministic `StateInit`, derived
/// from the persisted public key. The mnemonic is never needed for this step.
pub(crate) fn prepare_transfer_emulation(
    source: &TonAddressString,
    public_key: &[u8],
    network: Network,
    request: &SendPreviewRequest,
    account: &FreshSendAccount,
    valid_until: u64,
) -> Result<Boc, TransferError> {
    let _ = request.intent.exact_value_total_for_external()?;
    let (internal, send_modes) = build_internal_messages(&request.intent.messages)?;
    let wallet_id = match network {
        Network::Mainnet => WALLET_SUBWALLET_ID_DEFAULT,
        Network::Testnet => WALLET_SUBWALLET_ID_DEFAULT_TESTNET,
    };

    // Keep the preview path identical to real signing: only wallet message
    // serialization narrows the provider-derived timestamp to uint32.
    let wallet_valid_until =
        u32::try_from(valid_until).map_err(|_| TransferError::ExpirationOutOfRange)?;

    let body = WalletVersion::build_ext_in_body_with_modes(
        WalletVersion::Wallet,
        wallet_valid_until,
        account.seqno,
        wallet_id,
        internal,
        send_modes,
    )
    .map_err(TransferError::ExternalMessage)?;

    // Wallet stores the signature before the request. Zero bytes are deliberate:
    // the Emulate API skips only this cryptographic check and executes everything else.
    let mut signed = TonCell::builder();
    signed
        .write_bits([0_u8; 64], 512)
        .map_err(TransferError::InternalMessage)?;
    signed
        .write_cell(&body)
        .map_err(TransferError::InternalMessage)?;
    let signed = signed.build().map_err(TransferError::InternalMessage)?;
    let info = CommonMsgInfo::ExtIn(CommonMsgInfoExtIn {
        src: MsgAddressExt::NONE,
        dst: source.as_address().to_msg_address_int(),
        import_fee: TLBCoins::ZERO,
    });

    let mut external = Msg::new(info, signed);
    if account.needs_state_init() {
        let (derived_source, state_init) = derive_wallet_public_state(public_key, network)
            .map_err(TransferError::WalletDerivation)?;
        if &derived_source != source.as_address() {
            return Err(TransferError::PublicKeyMismatch);
        }
        external.init = Some(TLBEitherRef::new(state_init));
    }
    let external = external.to_cell().map_err(TransferError::InternalMessage)?;

    Boc::try_from(external.to_boc().map_err(TransferError::BocEncoding)?)
        .map_err(TransferError::InvalidBoc)
}

/// Composes a contract `StateInit` from serialized `code` and `data` cells.
///
/// Each argument must be one single-root BOC. The result holds exactly these
/// two cells, with no split depth, special flag or library, and can be passed
/// as [`SendMessage::state_init`]. The message destination is not derived from
/// it. Returns `None` when an argument or the composed `StateInit` is not a
/// valid single-root BOC.
#[uniffi::export]
#[must_use]
pub fn build_contract_state_init(code: Vec<u8>, data: Vec<u8>) -> Option<Boc> {
    let code = Boc::try_from(code).ok()?;
    let data = Boc::try_from(data).ok()?;
    let code = TonCell::from_boc(code.as_bytes().to_vec()).ok()?;
    let data = TonCell::from_boc(data.as_bytes().to_vec()).ok()?;
    let state_init = StateInit::new(code, data);
    Boc::try_from(state_init.to_boc().ok()?).ok()
}

/// Serializes one ordered message batch and selects each wallet send mode.
fn build_internal_messages(
    send_messages: &[SendMessage],
) -> Result<(Vec<TonCell>, Vec<u8>), TransferError> {
    let mut messages = Vec::with_capacity(send_messages.len());
    let mut modes = Vec::with_capacity(send_messages.len());
    for message in send_messages {
        let (message, mode) = build_internal_message(message)?;
        messages.push(message);
        modes.push(mode);
    }
    Ok((messages, modes))
}

/// Serializes one complete send message and selects its wallet send mode.
fn build_internal_message(send_message: &SendMessage) -> Result<(TonCell, u8), TransferError> {
    let explicit_mode = send_message.explicit_send_mode()?;
    let (amount_nanograms, default_mode) = match &send_message.amount {
        SendAmount::Exact { nanograms } => {
            let amount = nanograms
                .try_to::<u128>()
                .map_err(|_| TransferError::AmountOutOfRange)?;
            (amount, EXACT_AMOUNT_SEND_MODE)
        }
        SendAmount::All => (0, ALL_BALANCE_SEND_MODE),
    };
    let send_mode = explicit_mode.unwrap_or(default_mode);
    let mut info = CommonMsgInfoInt::new(
        send_message.destination.as_address().to_msg_address(),
        TLBCoins::new(amount_nanograms),
    );

    info.bounce = send_message.bounce;

    let body = match &send_message.body {
        SendMessageBody::Empty => TonCell::empty().to_owned(),
        SendMessageBody::Comment { text } => build_comment_body(text)?,
        SendMessageBody::RawPayload { boc } => {
            TonCell::from_boc(boc.as_bytes().to_vec()).map_err(TransferError::InternalMessage)?
        }
    };
    let mut message = Msg::new(info, body);
    if let Some(state_init) = &send_message.state_init {
        let state_init = StateInit::from_boc(state_init.as_bytes().to_vec())
            .map_err(TransferError::InternalMessage)?;
        message.init = Some(TLBEitherRef::new(state_init));
    }
    let message = message.to_cell().map_err(TransferError::InternalMessage)?;

    Ok((message, send_mode))
}

/// Encodes one plaintext comment as zero-opcode TON snake data.
pub(super) fn build_comment_body(comment: &str) -> Result<TonCell, TransferError> {
    let mut body = TonCell::builder();
    body.write_bits([0_u8; 4], 32)
        .map_err(TransferError::InternalMessage)?;
    SnakeData::from(comment)
        .write(&mut body)
        .map_err(TransferError::InternalMessage)?;
    body.build().map_err(TransferError::InternalMessage)
}

/// Derives the configured wallet address from protected mnemonic bytes.
pub(crate) fn derive_source(
    mnemonic_bytes: &[u8],
    network: Network,
) -> Result<TonAddress, TransferError> {
    let mnemonic = std::str::from_utf8(mnemonic_bytes).map_err(TransferError::MnemonicEncoding)?;
    let wallet = derive_wallet(mnemonic, network).map_err(TransferError::WalletDerivation)?;
    Ok(wallet.address.clone())
}
