use std::collections::HashMap;

use super::label_type::DictLabelType;
use crate::tlb_adapters::DictValAdapter;
use crate::tlb_adapters::node_budget::WalkBudget;
use num_bigint::BigUint;
use num_traits::One;
use ton_core::bail_ton_core_data;
use ton_core::cell::CellParser;
use ton_core::errors::TonCoreError;
use ton_core::traits::tlb::TLB;
use ton_core::types::tlb_core::adapters::UnaryLen;

pub struct DictDataParser {
    key_bits_len: usize,
    cur_key_prefix: BigUint, // store leading 1 to determinate len properly
}

impl DictDataParser {
    pub fn new(key_len_bits: usize) -> DictDataParser {
        DictDataParser {
            key_bits_len: key_len_bits,
            cur_key_prefix: BigUint::one(),
        }
    }

    pub fn read<VA: DictValAdapter>(
        &mut self,
        parser: &mut CellParser,
    ) -> Result<HashMap<BigUint, VA::ValType>, TonCoreError> {
        // reset state in case of reusing
        self.cur_key_prefix = BigUint::one();

        // the cells are untrusted and may share subtrees: the walk is bounded, not the BoC
        let budget = WalkBudget::enter();
        let mut result = HashMap::new();
        self.parse_impl::<VA>(parser, &mut result, &budget)?;
        Ok(result)
    }

    fn parse_impl<VA: DictValAdapter>(
        &mut self,
        parser: &mut CellParser,
        dst: &mut HashMap<BigUint, VA::ValType>,
        budget: &WalkBudget,
    ) -> Result<(), TonCoreError> {
        budget.visit_node()?;

        // will rollback prefix to original value at the end of the function
        let origin_key_prefix_len = self.cur_key_prefix.bits();

        // a label is never longer than the key bits not consumed yet (HmLabel ~n m, n <= m):
        // every length below is checked against it before it sizes a shift or an allocation
        let key_bits_left = self.key_bits_left()?;
        let label_type = self.detect_label_type(parser)?;
        match label_type {
            DictLabelType::Same => {
                let prefix_val = parser.read_bit()?;
                let prefix_len = Self::read_label_len(parser, key_bits_left)?;
                if prefix_val {
                    self.cur_key_prefix += 1u32;
                    self.cur_key_prefix <<= prefix_len;
                    self.cur_key_prefix -= 1u32;
                } else {
                    self.cur_key_prefix <<= prefix_len;
                }
            }
            DictLabelType::Short => {
                let prefix_len = *UnaryLen::read(parser)?;
                Self::check_label_len(prefix_len, key_bits_left)?;
                if prefix_len != 0 {
                    let val = parser.read_num::<BigUint>(prefix_len)?;
                    self.cur_key_prefix <<= prefix_len;
                    self.cur_key_prefix |= val;
                }
            }
            DictLabelType::Long => {
                let prefix_len = Self::read_label_len(parser, key_bits_left)?;
                if prefix_len != 0 {
                    let val: BigUint = parser.read_num(prefix_len)?;
                    self.cur_key_prefix <<= prefix_len;
                    self.cur_key_prefix |= val;
                }
            }
        }
        // the label fits the key, so the prefix is the whole key (a leaf) or shorter (a fork)
        if self.key_bits_left()? == 0 {
            let mut key = BigUint::one() << self.key_bits_len;
            key ^= &self.cur_key_prefix;
            dst.insert(key, VA::read(parser)?);
        } else {
            let left_ref = parser.read_next_ref()?;
            self.cur_key_prefix <<= 1;
            self.parse_impl::<VA>(&mut left_ref.parser(), dst, budget)?;

            let right_ref = parser.read_next_ref()?;
            self.cur_key_prefix += BigUint::one();
            self.parse_impl::<VA>(&mut right_ref.parser(), dst, budget)?;
        }
        self.cur_key_prefix >>= self.cur_key_prefix.bits() - origin_key_prefix_len;
        Ok(())
    }

    fn detect_label_type(&self, parser: &mut CellParser) -> Result<DictLabelType, TonCoreError> {
        let label = if parser.read_bit()? {
            if parser.read_bit()? {
                DictLabelType::Same
            } else {
                DictLabelType::Long
            }
        } else {
            DictLabelType::Short
        };
        Ok(label)
    }

    /// Key bits not consumed yet on the path to the current node.
    fn key_bits_left(&self) -> Result<usize, TonCoreError> {
        // cur_key_prefix contains leading bit
        let consumed = self.cur_key_prefix.bits().saturating_sub(1);
        match (self.key_bits_len as u64).checked_sub(consumed) {
            Some(left) => Ok(left as usize),
            None => bail_ton_core_data!(
                "Dict key prefix is longer than the key: {consumed} > {}",
                self.key_bits_len
            ),
        }
    }

    /// Reads `n:(#<= m)` of a long or same label, `m` being the key bits left.
    fn read_label_len(
        parser: &mut CellParser,
        key_bits_left: usize,
    ) -> Result<usize, TonCoreError> {
        let label_len = parser.read_num::<usize>(Self::label_len_bits(key_bits_left))?;
        Self::check_label_len(label_len, key_bits_left)?;
        Ok(label_len)
    }

    /// Width of `#<= m`: as many bits as `m` itself takes, that is ceil(log2(m + 1)).
    fn label_len_bits(key_bits_left: usize) -> usize {
        (usize::BITS - key_bits_left.leading_zeros()) as usize
    }

    fn check_label_len(label_len: usize, key_bits_left: usize) -> Result<(), TonCoreError> {
        if label_len > key_bits_left {
            bail_ton_core_data!(
                "Dict label is longer than the key bits left: {label_len} > {key_bits_left}"
            );
        }
        Ok(())
    }
}
