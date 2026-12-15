//! `MTProto`-relayed TON Connect sessions with server-nonce-derived keys.
//!
//! The server relays opaque `nonce || box` ciphertext between a dApp and every
//! device of the user. Each device derives the same session key pair from the
//! wallet's current signing key, the dApp client id, and a per-session server
//! nonce, so no session material is persisted anywhere. The server issues
//! event identifiers and orders requests; the session object here keeps no
//! replay state and no event counter.

use std::sync::Arc;

use serde::Serialize;
use serde_json::Value;
use ton_connect_core::{
    AccountAddress, AppRequest, Base64Value, CellBoc, ClientId, ConnectEvent, ConnectEventError,
    ConnectEventErrorCode, ConnectEventPayload, ConnectItemReply, DeviceInfo, Ed25519PublicKey,
    Ed25519Signature, EmptyObject, Feature, KnownAppRequest, NetworkId, RawAccountAddress,
    SendTransactionFeature, SessionCrypto, SignDataFeature, SignDataPayload, SignDataResult,
    SignDataType, TonProofItemReply, WalletResponse, WalletResponseError, WalletResponseSuccess,
    WalletResult,
};
use zeroize::Zeroizing;

use super::{
    RequestContext, TON_CONNECT_MAX_MESSAGES, TransactionRequestKind, account_reply,
    decode_transaction_request, device_platform, failed, proof_reply, rpc_error_code,
    session_error, unsupported_request,
};
use crate::{
    TonConnectAccountInfo, TonConnectDevice, TonConnectIncomingRequest, TonConnectProofReply,
    TonConnectRpcErrorCode, TonConnectSessionError, WalletDescriptor, bounded_diagnostic,
};

/// Inputs of one derived `MTProto` TON Connect session.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TonConnectDerivedSessionRequest {
    /// Wallet whose current signing key derives the session key.
    pub descriptor: WalletDescriptor,
    /// The dApp client id `A`: exactly 64 lowercase hex characters.
    pub dapp_client_id: String,
    /// The raw per-session nonce issued by the server. It must not be empty.
    pub nonce: Vec<u8>,
}

/// Connect-event error codes a wallet reports for a failed connection.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum TonConnectConnectErrorCode {
    /// The dApp manifest could not be fetched (protocol code 2).
    ManifestNotFound,
    /// The dApp manifest is malformed (protocol code 3).
    ManifestContent,
    /// The user declined the connection (protocol code 300).
    UserDeclined,
}

/// One authenticated dApp request relayed by the server.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TonConnectDerivedRequest {
    /// The validated request. Only a derived session reports `SignData`; the
    /// classic bridge session reports `signData` as `Unsupported`.
    pub request: TonConnectIncomingRequest,
    /// The request `id` as a signed 64-bit value.
    ///
    /// `None` when `id` is not a canonical decimal that fits a signed 64-bit
    /// value; `request` is still decoded so the host can answer with the exact
    /// id string.
    pub request_id: Option<i64>,
}

/// The data of one `signData` request, exactly as the dApp sent it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum TonConnectSignDataPayload {
    /// UTF-8 text shown to the user and signed verbatim.
    Text {
        /// The text to sign.
        text: String,
    },
    /// Opaque bytes.
    Binary {
        /// The bytes in base64, exactly as the dApp sent them.
        bytes: String,
    },
    /// A TVM cell described by a TL-B schema; the engine does not decode it.
    Cell {
        /// The TL-B schema whose last declared type is the root, exactly as sent.
        schema: String,
        /// The one-root cell `BoC` in base64, exactly as the dApp sent it.
        cell: String,
    },
}

/// A `signData` request already validated against the session's wallet.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TonConnectSignDataRequest {
    /// The data to show and sign.
    pub payload: TonConnectSignDataPayload,
    /// The network global ID the dApp named, exactly as sent; it matches the wallet.
    pub network: Option<String>,
    /// The signer address the dApp named, exactly as sent; it is the wallet's address.
    pub from: Option<String>,
}

/// Requests a TON Connect `signData` signature with the wallet's current signing key.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TonConnectSignDataSignRequest {
    /// Wallet whose protected key must sign the data.
    pub descriptor: WalletDescriptor,
    /// The decoded request to sign.
    pub request: TonConnectSignDataRequest,
    /// Exact dApp manifest domain shown to and approved by the user.
    pub domain: String,
    /// Unix signing time in seconds.
    pub timestamp: u64,
}

/// A signed TON Connect `signData` request, ready for the success response.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TonConnectSignedData {
    /// The signed request.
    pub request: TonConnectSignDataRequest,
    /// The domain bound into the signature.
    pub domain: String,
    /// The Unix signing time in seconds bound into the signature.
    pub timestamp: u64,
    /// Exact 64-byte Ed25519 signature.
    pub signature: Vec<u8>,
    /// The current 32-byte Ed25519 signing public key that made the signature.
    pub public_key: Vec<u8>,
}

/// `ephemeral_pk(32) || nonce(24) || box(48)`: a 32-byte answer sealed to `W`.
const CHALLENGE_LENGTH: usize = 104;

/// Length of the plaintext a challenge box must open to.
const CHALLENGE_ANSWER_LENGTH: usize = 32;

/// Longest `signData` domain accepted: a DNS name is at most 253 bytes, plus a port.
const MAX_SIGN_DATA_DOMAIN_BYTES: usize = 259;

/// One `MTProto`-relayed TON Connect session whose key pair was derived from the wallet key.
///
/// The object keeps no replay state and no event counter: the server issues event
/// identifiers and enforces request ordering. Nothing here is persisted.
#[derive(uniffi::Object)]
pub struct TonConnectDerivedSession {
    crypto: SessionCrypto,
    peer: ClientId,
    signing_public_key: [u8; 32],
    address: RawAccountAddress,
    network: NetworkId,
}

impl TonConnectDerivedSession {
    /// Builds the session from a derived secret, which is wiped before this returns.
    #[allow(
        clippy::needless_pass_by_value,
        reason = "taking the caller's only copy of the secret wipes it as soon as the session key exists"
    )]
    pub(crate) fn new(
        secret: Zeroizing<[u8; 32]>,
        peer: ClientId,
        signing_public_key: [u8; 32],
        address: RawAccountAddress,
        network: NetworkId,
    ) -> Arc<Self> {
        Arc::new(Self {
            crypto: SessionCrypto::from_secret_key(*secret),
            peer,
            signing_public_key,
            address,
            network,
        })
    }

    /// Serializes `payload` and seals it to the dApp as raw `nonce || box` bytes.
    fn encrypt<T: Serialize>(&self, payload: &T) -> Result<Vec<u8>, TonConnectSessionError> {
        let plaintext = serde_json::to_vec(payload).map_err(session_error)?;
        self.crypto
            .encrypt(self.peer, &plaintext)
            .map_err(session_error)
    }

    /// Validates one authenticated request against the session account.
    fn decode(
        &self,
        request: AppRequest,
        now: u64,
    ) -> Result<TonConnectIncomingRequest, TonConnectSessionError> {
        let id = request.id.clone();
        let method = request.method.clone();
        let context = RequestContext {
            network: &self.network,
            address: self.address,
            client_id: self.crypto.client_id(),
        };
        Ok(match request.decode() {
            Ok(KnownAppRequest::SendTransaction(request)) => decode_transaction_request(
                &context,
                &id,
                method,
                request.payload,
                now,
                TransactionRequestKind::Send,
            )?,
            Ok(KnownAppRequest::SignMessage(_)) => unsupported_request(
                id,
                method,
                TonConnectRpcErrorCode::MethodNotSupported,
                "Method is not supported",
            ),
            Ok(KnownAppRequest::SignData(request)) => {
                match request
                    .payload
                    .validate_context(&self.network, &self.address)
                {
                    Err(error) => unsupported_request(
                        id,
                        method,
                        TonConnectRpcErrorCode::BadRequest,
                        &error.to_string(),
                    ),
                    Ok(()) => TonConnectIncomingRequest::SignData {
                        id,
                        method,
                        request: sign_data_request(request.payload),
                    },
                }
            }
            Ok(KnownAppRequest::Disconnect(_)) => {
                TonConnectIncomingRequest::Disconnect { id, method }
            }
            Err(error) => unsupported_request(
                id,
                method,
                TonConnectRpcErrorCode::BadRequest,
                &error.to_string(),
            ),
        })
    }
}

#[uniffi::export]
#[allow(
    clippy::needless_pass_by_value,
    reason = "UniFFI exports owned records, byte buffers, and strings at the foreign-language boundary"
)]
impl TonConnectDerivedSession {
    /// Returns the session public key `W` as 64 lowercase hex characters.
    #[must_use]
    pub fn public_key_hex(&self) -> String {
        self.crypto.client_id().to_string()
    }

    /// Returns the 32-byte Ed25519 signing public key the session was derived from.
    #[must_use]
    pub fn signing_public_key(&self) -> Vec<u8> {
        self.signing_public_key.to_vec()
    }

    /// Opens a server challenge and returns its 32-byte answer.
    ///
    /// `challenge` is exactly `ephemeral_pk(32) || nonce(24) || box(48)`: a
    /// 32-byte answer sealed to `W` under an ephemeral key.
    pub fn open_challenge(&self, challenge: Vec<u8>) -> Result<Vec<u8>, TonConnectSessionError> {
        if challenge.len() != CHALLENGE_LENGTH {
            return Err(failed(
                "TON Connect challenge must contain exactly 104 bytes",
            ));
        }
        let ephemeral = challenge
            .get(..32)
            .and_then(|bytes| <[u8; 32]>::try_from(bytes).ok())
            .ok_or_else(|| failed("TON Connect challenge is truncated"))?;
        let sealed = challenge
            .get(32..)
            .ok_or_else(|| failed("TON Connect challenge is truncated"))?;
        let answer = self
            .crypto
            .decrypt(ClientId::from_bytes(ephemeral), sealed)
            .map_err(session_error)?;
        if answer.len() != CHALLENGE_ANSWER_LENGTH {
            return Err(failed("TON Connect challenge answer must contain 32 bytes"));
        }
        Ok(answer)
    }

    /// Authenticates and validates one dApp request relayed by the server.
    ///
    /// `body` is the raw `nonce(24) || box` bytes from the dApp; `now` is the
    /// current Unix time used for `valid_until` validation.
    pub fn decrypt_request(
        &self,
        body: Vec<u8>,
        now: u64,
    ) -> Result<TonConnectDerivedRequest, TonConnectSessionError> {
        let plaintext = self
            .crypto
            .decrypt(self.peer, &body)
            .map_err(session_error)?;
        let request = serde_json::from_slice::<AppRequest>(&plaintext).map_err(session_error)?;
        Ok(TonConnectDerivedRequest {
            request_id: checked_request_id(&request.id),
            request: self.decode(request, now)?,
        })
    }

    /// Encrypts a successful connect event for the dApp.
    ///
    /// `account` must belong to this session; `proof` is included when the
    /// dApp requested `ton_proof`. The device advertises `SendTransaction` and
    /// `SignData` (`text`, `binary`, `cell`).
    pub fn encrypt_connect_event(
        &self,
        event_id: u64,
        account: TonConnectAccountInfo,
        proof: Option<TonConnectProofReply>,
        device: TonConnectDevice,
    ) -> Result<Vec<u8>, TonConnectSessionError> {
        let (account_reply, network) = account_reply(&account)?;
        if network != self.network || account_reply.address != self.address {
            return Err(failed(
                "TON Connect account does not belong to this session",
            ));
        }
        // dApps verify `ton_proof` and `signData` with this key, and the session
        // signs with its current signing key, never with the anchor key.
        if account_reply.public_key.as_bytes() != &self.signing_public_key {
            return Err(failed(
                "TON Connect account must advertise the session's signing public key",
            ));
        }
        let mut items = vec![ConnectItemReply::TonAddress(account_reply)];
        if let Some(proof) = &proof {
            items.push(ConnectItemReply::TonProof(TonProofItemReply::new(
                proof_reply(proof)?,
            )));
        }
        self.encrypt(&ConnectEvent::Connect {
            id: event_id,
            payload: ConnectEventPayload {
                items,
                device: device_info(device)?,
            },
            response: None,
        })
    }

    /// Encrypts a failed-connection event for the dApp.
    pub fn encrypt_connect_error(
        &self,
        event_id: u64,
        code: TonConnectConnectErrorCode,
        message: String,
    ) -> Result<Vec<u8>, TonConnectSessionError> {
        self.encrypt(&ConnectEvent::ConnectError {
            id: event_id,
            payload: ConnectEventError {
                code: connect_error_code(code),
                message: bounded_diagnostic(message),
            },
        })
    }

    /// Encrypts a successful `sendTransaction` response carrying the signed `BoC`.
    pub fn encrypt_send_success(
        &self,
        request_id: String,
        signed_boc: String,
    ) -> Result<Vec<u8>, TonConnectSessionError> {
        let boc = CellBoc::try_from(signed_boc).map_err(session_error)?;
        self.encrypt(&WalletResponse::Success(WalletResponseSuccess {
            result: WalletResult::String(boc.as_str().to_owned()),
            id: request_id,
        }))
    }

    /// Encrypts a successful `signData` response for the signed data.
    ///
    /// The response names this session's wallet address. It is refused unless
    /// the request still matches this session's network and wallet and
    /// `signed_data.signature` verifies with this session's signing public key
    /// for exactly that address, request, domain, and timestamp.
    pub fn encrypt_sign_data_success(
        &self,
        request_id: String,
        signed_data: TonConnectSignedData,
    ) -> Result<Vec<u8>, TonConnectSessionError> {
        if signed_data.public_key.as_slice() != self.signing_public_key {
            return Err(failed(
                "TON Connect signData was not signed with the session's signing key",
            ));
        }
        let signature = <[u8; 64]>::try_from(signed_data.signature.as_slice())
            .map_err(|_| failed("TON Connect signData signature must contain 64 bytes"))?;
        let payload = sign_data_payload(
            &signed_data.request,
            &self.network,
            &self.address,
            &signed_data.domain,
        )?;
        let result = SignDataResult {
            signature: Ed25519Signature::from_bytes(signature),
            address: self.address,
            timestamp: signed_data.timestamp,
            domain: signed_data.domain,
            payload,
        };
        if !result
            .verify(&Ed25519PublicKey::from_bytes(self.signing_public_key))
            .map_err(session_error)?
        {
            return Err(failed(
                "TON Connect signData signature does not match its request",
            ));
        }
        let Value::Object(object) = serde_json::to_value(&result).map_err(session_error)? else {
            return Err(failed("TON Connect signData result must be an object"));
        };
        self.encrypt(&WalletResponse::Success(WalletResponseSuccess {
            result: WalletResult::Object(object),
            id: request_id,
        }))
    }

    /// Decodes a `signData` cell by its TL-B schema for display.
    ///
    /// Pass the `schema` and `cell` of a `TonConnectSignDataPayload::Cell` exactly as received.
    /// The result lists the fields of the schema's last declaration (the root constructor, whose
    /// tag the cell must carry) in cell order, or reports the cell as not decodable when the
    /// schema uses an unsupported construct or the cell does not match it; it is never a partial
    /// list. Addresses are TEP-2 friendly, non-bounceable, and test-only on a testnet session.
    /// Signing does not depend on this result.
    #[must_use]
    pub fn decode_sign_data_cell(
        &self,
        schema: String,
        cell: String,
    ) -> crate::TonConnectSignDataCellDecoding {
        crate::ton_connect_tlb::decode_sign_data_cell(
            &schema,
            &cell,
            self.network.as_str() == crate::Network::Testnet.global_id(),
        )
    }

    /// Encrypts the empty-object result of a dApp-initiated disconnect request.
    pub fn encrypt_disconnect_success(
        &self,
        request_id: String,
    ) -> Result<Vec<u8>, TonConnectSessionError> {
        self.encrypt(&WalletResponse::Success(WalletResponseSuccess {
            result: WalletResult::Object(serde_json::Map::new()),
            id: request_id,
        }))
    }

    /// Encrypts a protocol RPC error response for the selected request.
    pub fn encrypt_error(
        &self,
        request_id: String,
        code: TonConnectRpcErrorCode,
        message: String,
    ) -> Result<Vec<u8>, TonConnectSessionError> {
        self.encrypt(&WalletResponse::Error {
            error: WalletResponseError {
                code: rpc_error_code(code),
                message: bounded_diagnostic(message),
                data: None,
            },
            id: request_id,
        })
    }

    /// Encrypts a wallet-initiated disconnect event.
    pub fn encrypt_disconnect_event(
        &self,
        event_id: u64,
    ) -> Result<Vec<u8>, TonConnectSessionError> {
        self.encrypt(&ConnectEvent::Disconnect {
            id: event_id,
            payload: EmptyObject,
        })
    }
}

/// Builds the advertised runtime descriptor: `SendTransaction` and `SignData`.
fn device_info(device: TonConnectDevice) -> Result<DeviceInfo, TonConnectSessionError> {
    let send = SendTransactionFeature::new(TON_CONNECT_MAX_MESSAGES, Some(false), None)
        .map_err(session_error)?;
    let data = SignDataFeature::new(vec![
        SignDataType::Text,
        SignDataType::Binary,
        SignDataType::Cell,
    ])
    .map_err(session_error)?;
    DeviceInfo::new(
        device_platform(device.platform),
        device.app_name,
        device.app_version,
        u32::from(ton_connect_core::PROTOCOL_VERSION),
        vec![Feature::SendTransaction(send), Feature::SignData(data)],
    )
    .map_err(session_error)
}

/// Converts a validated core payload into the FFI request, keeping every string as sent.
fn sign_data_request(payload: SignDataPayload) -> TonConnectSignDataRequest {
    let (payload, network, from) = match payload {
        SignDataPayload::Text {
            text,
            network,
            from,
        } => (TonConnectSignDataPayload::Text { text }, network, from),
        SignDataPayload::Binary {
            bytes,
            network,
            from,
        } => (
            TonConnectSignDataPayload::Binary {
                bytes: bytes.into_string(),
            },
            network,
            from,
        ),
        SignDataPayload::Cell {
            schema,
            cell,
            network,
            from,
        } => (
            TonConnectSignDataPayload::Cell {
                schema,
                cell: cell.as_str().to_owned(),
            },
            network,
            from,
        ),
    };
    TonConnectSignDataRequest {
        payload,
        network: network.map(NetworkId::into_string),
        from: from.map(|address| address.to_string()),
    }
}

/// Rebuilds the core payload of a request and checks it can be signed here.
///
/// Every string is validated again, since the host may build the record itself,
/// and the original strings are kept, so the result equals the payload the dApp
/// sent. The request must match `network` and `address`, and `domain` must be a
/// bare manifest host.
fn sign_data_payload(
    request: &TonConnectSignDataRequest,
    network: &NetworkId,
    address: &RawAccountAddress,
    domain: &str,
) -> Result<SignDataPayload, TonConnectSessionError> {
    validate_sign_data_domain(domain)?;
    let network_constraint = request
        .network
        .as_deref()
        .map(NetworkId::try_from)
        .transpose()
        .map_err(session_error)?;
    let from = request
        .from
        .as_deref()
        .map(AccountAddress::try_from)
        .transpose()
        .map_err(session_error)?;
    let payload = match &request.payload {
        TonConnectSignDataPayload::Text { text } => SignDataPayload::Text {
            text: text.clone(),
            network: network_constraint,
            from,
        },
        TonConnectSignDataPayload::Binary { bytes } => SignDataPayload::Binary {
            bytes: Base64Value::try_from(bytes.as_str()).map_err(session_error)?,
            network: network_constraint,
            from,
        },
        TonConnectSignDataPayload::Cell { schema, cell } => SignDataPayload::Cell {
            schema: schema.clone(),
            cell: CellBoc::try_from(cell.as_str()).map_err(session_error)?,
            network: network_constraint,
            from,
        },
    };
    payload
        .validate_context(network, address)
        .map_err(session_error)?;
    Ok(payload)
}

/// Computes the digest the wallet signs for a `signData` request.
///
/// It is the digest a dApp rebuilds from the response: `address`, `domain` and
/// `timestamp` are bound into it next to the payload.
pub(crate) fn sign_data_digest(
    request: &TonConnectSignDataRequest,
    network: &NetworkId,
    address: &RawAccountAddress,
    domain: &str,
    timestamp: u64,
) -> Result<[u8; 32], TonConnectSessionError> {
    sign_data_payload(request, network, address, domain)?
        .signing_hash(address, domain, timestamp)
        .map_err(session_error)
}

/// Accepts the manifest host (`app.example`, `localhost:3000`) a `signData`
/// signature binds, and refuses what is clearly not one, such as a URL.
///
/// Text and binary signatures bind the domain bytes as given, so a wrong value
/// still signs but no dApp verifies it; cell signatures additionally require a
/// TEP-81 encodable name, which `signing_hash` enforces.
fn validate_sign_data_domain(domain: &str) -> Result<(), TonConnectSessionError> {
    let is_host = !domain.is_empty()
        && domain.len() <= MAX_SIGN_DATA_DOMAIN_BYTES
        && !domain
            .chars()
            .any(|character| character.is_whitespace() || character.is_control())
        && !domain.contains(['/', '?', '#', '@']);
    if is_host {
        Ok(())
    } else {
        Err(failed(
            "TON Connect signData domain must be the dApp manifest host",
        ))
    }
}

const fn connect_error_code(code: TonConnectConnectErrorCode) -> ConnectEventErrorCode {
    match code {
        TonConnectConnectErrorCode::ManifestNotFound => ConnectEventErrorCode::ManifestNotFound,
        TonConnectConnectErrorCode::ManifestContent => ConnectEventErrorCode::ManifestContent,
        TonConnectConnectErrorCode::UserDeclined => ConnectEventErrorCode::UserDeclined,
    }
}

/// Accepts only `0` or digits without a leading zero that fit `i64`.
fn checked_request_id(id: &str) -> Option<i64> {
    let value = id.parse::<u64>().ok()?;
    if value.to_string() != id {
        return None;
    }
    i64::try_from(value).ok()
}
