//! Fresh NFT ownership validation and typed TEP-62 preview/send entry points.

use crate::domain::bounded_diagnostic;
use crate::wallet::nft_transfer::canonicalize_nft_transfer;
use crate::{
    NftItem, NftTransferPreviewRequest, NftTransferRequest, SendPreview, SendPreviewRequest,
    SendRequest, SendResult, TonAddressString, WalletClientError,
};

use super::WalletClient;
use super::nft::{build_nft_item_request, parse_single_nft_item};
use super::state::ensure_running;

#[uniffi::export]
impl WalletClient {
    /// Validates current ownership and emulates one typed TEP-62 NFT transfer.
    ///
    /// Reuse this request's operation ID for [`Self::send_nft_transfer`] after
    /// user confirmation so the TEP-62 query ID remains unchanged.
    pub async fn preview_nft_transfer(
        &self,
        request: NftTransferPreviewRequest,
    ) -> Result<SendPreview, WalletClientError> {
        let source = self.nft_transfer_source()?;
        let canonical = canonicalize_nft_transfer(&request.operation_id, &source, &request.intent)
            .map_err(|error| {
                nft_unavailable(format!("failed to build TEP-62 transfer: {error}"))
            })?;
        let item = self
            .load_fresh_nft_for_transfer(&request.intent.nft_address)
            .await?;
        validate_transferable_nft(&item, &source)?;

        let preview = self
            .preview_send(SendPreviewRequest {
                intent: canonical.intent,
                estimate_shortfall: false,
            })
            .await?;
        validate_nft_emulation(&preview, &request.intent.nft_address)?;
        Ok(preview)
    }

    /// Revalidates current ownership and signs/submits one typed TEP-62 transfer.
    ///
    /// Provider acceptance confirms the source wallet message, not final NFT
    /// ownership. Applications must refresh NFT state after confirmation.
    pub async fn send_nft_transfer(
        &self,
        request: NftTransferRequest,
    ) -> Result<SendResult, WalletClientError> {
        let source = self.nft_transfer_source()?;
        let canonical = canonicalize_nft_transfer(&request.operation_id, &source, &request.intent)
            .map_err(|error| {
                nft_unavailable(format!("failed to build TEP-62 transfer: {error}"))
            })?;
        let item = self
            .load_fresh_nft_for_transfer(&request.intent.nft_address)
            .await?;
        validate_transferable_nft(&item, &source)?;

        self.send(SendRequest {
            operation_id: request.operation_id,
            force: request.force,
            intent: canonical.intent,
        })
        .await
    }
}

impl WalletClient {
    fn nft_transfer_source(&self) -> Result<TonAddressString, WalletClientError> {
        let state = self.lock()?;
        ensure_running(&state)?;
        Ok(state.config.address.clone())
    }

    async fn load_fresh_nft_for_transfer(
        &self,
        address: &TonAddressString,
    ) -> Result<NftItem, WalletClientError> {
        let (request, network) = {
            let mut state = self.lock()?;
            ensure_running(&state)?;
            let request_id = state.allocate_request_id()?;
            let request = build_nft_item_request(&state.config, request_id, address)?;
            (request, state.config.network)
        };

        let body = self.transport.execute(&request).await.map_err(|error| {
            nft_unavailable(format!(
                "failed to load fresh NFT state: {}",
                error.developer_message
            ))
        })?;
        {
            let state = self.lock()?;
            ensure_running(&state)?;
        }
        parse_single_nft_item(&body, address, network).map_err(|error| {
            nft_unavailable(format!(
                "failed to parse fresh NFT state: {}",
                error.developer_message
            ))
        })
    }
}

fn validate_transferable_nft(
    item: &NftItem,
    source: &TonAddressString,
) -> Result<(), WalletClientError> {
    if !item.initialized {
        return Err(nft_unavailable("NFT item is not initialized"));
    }
    if item.owner_address.as_ref() != Some(source) {
        return Err(nft_unavailable(
            "the current wallet is not the NFT item's direct owner",
        ));
    }
    if item.on_sale
        || item.sale_contract_address.is_some()
        || item.auction_contract_address.is_some()
    {
        return Err(nft_unavailable(
            "NFT item is controlled by an active sale or auction",
        ));
    }
    Ok(())
}

fn validate_nft_emulation(
    preview: &SendPreview,
    nft_address: &TonAddressString,
) -> Result<(), WalletClientError> {
    if preview.emulation.is_incomplete {
        return Err(nft_emulation_rejected(
            "Toncenter returned an incomplete NFT transfer trace",
        ));
    }
    let item_succeeded = preview
        .emulation
        .transactions
        .iter()
        .any(|transaction| transaction.account == *nft_address && transaction.succeeded);
    if item_succeeded {
        Ok(())
    } else {
        Err(nft_emulation_rejected(
            "emulation did not contain a successful NFT item transaction",
        ))
    }
}

fn nft_unavailable(diagnostic: impl Into<String>) -> WalletClientError {
    WalletClientError::NftTransferUnavailable {
        diagnostic: bounded_diagnostic(diagnostic.into()),
    }
}

fn nft_emulation_rejected(diagnostic: impl Into<String>) -> WalletClientError {
    WalletClientError::NftTransferEmulationRejected {
        diagnostic: bounded_diagnostic(diagnostic.into()),
    }
}
