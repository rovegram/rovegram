//! Canonical TEP-62 NFT transfer construction.

use ton::tep::nft::NFTTransferMsg;
use ton::ton_core::cell::TonCell;
use ton::ton_core::errors::TonCoreError;
use ton::ton_core::traits::tlb::TLB as _;
use ton::ton_core::types::tlb_core::{TLBCoins, TLBEitherRef};

use crate::{
    Boc, BocError, NftTransferFunding, NftTransferIntent, NftTransferPayload, NonEmptyString,
    SendAmount, SendIntent, SendMessage, SendMessageBody, TonAddressString,
};

use super::transfer::{TransferError, build_comment_body};

/// The canonical generic send intent for one TEP-62 ownership transfer.
#[derive(Debug)]
pub(crate) struct CanonicalNftTransfer {
    pub(crate) intent: SendIntent,
}

#[derive(Debug, thiserror::Error)]
pub(crate) enum NftTransferBuildError {
    #[error("NFT attached amount exceeds the TON coin representation")]
    AttachedAmountOutOfRange,
    #[error("NFT forward amount exceeds the TON coin representation")]
    ForwardAmountOutOfRange,
    #[error("NFT attached amount must be greater than the forward amount")]
    AttachedAmountTooSmall,
    #[error("NFT forward payload construction failed")]
    ForwardPayload(#[source] TransferError),
    #[error("NFT raw forward payload is invalid")]
    InvalidRawPayload(#[source] TonCoreError),
    #[error("NFT transfer body serialization failed")]
    BodySerialization(#[source] TonCoreError),
    #[error("NFT transfer body BOC is invalid")]
    InvalidBodyBoc(#[source] BocError),
}

pub(crate) fn canonicalize_nft_transfer(
    operation_id: &NonEmptyString,
    source: &TonAddressString,
    nft: &NftTransferIntent,
) -> Result<CanonicalNftTransfer, NftTransferBuildError> {
    let NftTransferFunding::Exact {
        attached_nanograms,
        forward_nanograms,
    } = &nft.funding;
    let attached = attached_nanograms
        .try_to::<u128>()
        .map_err(|_| NftTransferBuildError::AttachedAmountOutOfRange)?;
    let forward = forward_nanograms
        .try_to::<u128>()
        .map_err(|_| NftTransferBuildError::ForwardAmountOutOfRange)?;
    if attached <= forward {
        return Err(NftTransferBuildError::AttachedAmountTooSmall);
    }

    let forward_payload = match &nft.payload {
        NftTransferPayload::Empty => TonCell::empty().to_owned(),
        NftTransferPayload::Comment { text } => {
            build_comment_body(text).map_err(NftTransferBuildError::ForwardPayload)?
        }
        NftTransferPayload::RawPayload { boc } => TonCell::from_boc(boc.as_bytes().to_vec())
            .map_err(NftTransferBuildError::InvalidRawPayload)?,
    };
    let query_id = operation_query_id(operation_id);
    let transfer = NFTTransferMsg {
        query_id,
        new_owner: nft.recipient.as_address().clone(),
        response_dst: source.as_address().clone(),
        custom_payload: None,
        forward_ton_amount: TLBCoins::new(forward),
        forward_payload: TLBEitherRef::new(forward_payload),
    };
    let body = Boc::try_from(
        transfer
            .to_boc()
            .map_err(NftTransferBuildError::BodySerialization)?,
    )
    .map_err(NftTransferBuildError::InvalidBodyBoc)?;

    Ok(CanonicalNftTransfer {
        intent: SendIntent {
            expiration: nft.expiration.clone(),
            messages: vec![SendMessage {
                destination: nft.nft_address.clone(),
                amount: SendAmount::Exact {
                    nanograms: attached_nanograms.clone(),
                },
                body: SendMessageBody::RawPayload { boc: body },
                bounce: true,
                state_init: None,
                send_mode: None,
            }],
        },
    })
}

/// Derives a stable non-secret query ID from the application's idempotency key.
fn operation_query_id(operation_id: &NonEmptyString) -> u64 {
    const FNV_OFFSET: u64 = 0xcbf29ce484222325;
    const FNV_PRIME: u64 = 0x00000100000001b3;

    operation_id
        .as_str()
        .bytes()
        .fold(FNV_OFFSET, |hash, byte| {
            (hash ^ u64::from(byte)).wrapping_mul(FNV_PRIME)
        })
}
