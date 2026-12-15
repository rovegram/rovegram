use crate::tlb_adapters::DictKeyAdapterTonHash;
use crate::tlb_adapters::DictValAdapterTLB;
use crate::tlb_adapters::TLBHashMapE;
use crate::ton_core::types::tlb_core::adapters::ConstLen;
use std::collections::HashMap;
use ton_core::TLB;
use ton_core::bail_ton_core_data;
use ton_core::cell::{CellBuilder, CellParser, TonCell, TonHash};
use ton_core::errors::TonCoreError;
use ton_core::traits::tlb::TLB;
use ton_core::types::TonAddress;
use ton_core::types::tlb_core::TLBRef;

/// Libraries a `StateInit` may carry when it is written.
///
/// Reading is bound by the dictionary walk budget alone, chain data is parsed whatever it
/// carries. Writing builds the dictionary again from the parsed map, a new cell tree per
/// entry (about 3.7 KB and 3.4 us each), and a wallet request attaches a caller-supplied
/// `StateInit` to each of up to 255 messages: a 97-byte dictionary of shared cells would be
/// written back as 32768 entries per message. A deployment carries none, rarely a few.
pub const STATE_INIT_MAX_WRITTEN_LIBS: usize = 16;

// https://github.com/ton-blockchain/ton/blob/59a8cf0ae5c3062d14ec4c89a04fee80b5fd05c1/crypto/block/block.tlb#L281
#[derive(Debug, Clone, PartialEq, TLB)]
pub struct StateInit {
    #[tlb(bits_len = 5)]
    pub split_depth: Option<u8>,
    pub tick_tock: Option<TickTock>,
    pub code: Option<TLBRef<TonCell>>,
    pub data: Option<TLBRef<TonCell>>,
    #[tlb(adapter = "StateInitLibs")]
    pub library: HashMap<TonHash, SimpleLib>,
}

/// `library:(HashmapE 256 SimpleLib)` that refuses to write more than the limit above.
struct StateInitLibs;

impl StateInitLibs {
    fn dict() -> TLBHashMapE<DictKeyAdapterTonHash, DictValAdapterTLB<SimpleLib>> {
        TLBHashMapE::new(256)
    }

    fn read(&self, parser: &mut CellParser) -> Result<HashMap<TonHash, SimpleLib>, TonCoreError> {
        Self::dict().read(parser)
    }

    fn write(
        &self,
        builder: &mut CellBuilder,
        libs: &HashMap<TonHash, SimpleLib>,
    ) -> Result<(), TonCoreError> {
        if libs.len() > STATE_INIT_MAX_WRITTEN_LIBS {
            bail_ton_core_data!(
                "StateInit with {} libraries can't be written: limit is {STATE_INIT_MAX_WRITTEN_LIBS}",
                libs.len()
            );
        }
        Self::dict().write(builder, libs)
    }
}

#[derive(Debug, Clone, PartialEq, TLB)]
pub struct SimpleLib {
    pub public: bool,
    pub root: TLBRef<TonCell>,
}

#[derive(Debug, Clone, PartialEq, TLB)]
pub struct TickTock {
    pub tick: bool,
    pub tock: bool,
}

impl StateInit {
    pub fn new<C, D>(code: C, data: D) -> Self
    where
        C: Into<TLBRef<TonCell>>,
        D: Into<TLBRef<TonCell>>,
    {
        StateInit {
            split_depth: None,
            tick_tock: None,
            code: Some(code.into()),
            data: Some(data.into()),
            library: Default::default(),
        }
    }

    pub fn derive_address(&self, workchain: i32) -> Result<TonAddress, TonCoreError> {
        Ok(TonAddress::new(workchain, self.cell_hash()?))
    }
}
