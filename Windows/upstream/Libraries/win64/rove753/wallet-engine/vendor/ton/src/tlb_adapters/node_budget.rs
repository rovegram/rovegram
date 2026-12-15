//! Work bound for the recursive readers of untrusted cell trees (`Hashmap`, `BinTree`).
//!
//! Cells form a DAG: a few dozen cells whose two references point at the same child
//! describe a tree with 2^depth distinct paths. A reader that follows every path has to
//! bound its own work, the size of the BoC it was given bounds nothing.

use std::cell::Cell;
use ton_core::bail_ton_core_data;
use ton_core::errors::TonCoreError;

/// Nodes (forks and leaves) that one outermost read may visit, dictionaries nested in its
/// values included. A complete 15-bit dictionary (the widest key space of the fixed-size
/// dictionaries in a transaction, `out_msgs`) has 2^16 - 1 nodes.
pub(crate) const MAX_WALK_NODES: usize = 1 << 16;

thread_local! {
    // (reads active on this thread, nodes left for the outermost of them)
    static WALK: Cell<(usize, usize)> = const { Cell::new((0, 0)) };
}

/// Scope of one read. A read started inside another one (a dictionary in a dictionary
/// value) draws from the budget of the outermost read, so nesting can't multiply it.
pub(crate) struct WalkBudget(());

impl WalkBudget {
    pub(crate) fn enter() -> Self {
        WALK.with(|walk| {
            let (depth, left) = walk.get();
            walk.set(if depth == 0 {
                (1, MAX_WALK_NODES)
            } else {
                (depth + 1, left)
            });
        });
        Self(())
    }

    /// Accounts one visited node, fails when the budget of the outermost read is spent.
    pub(crate) fn visit_node(&self) -> Result<(), TonCoreError> {
        WALK.with(|walk| {
            let (depth, left) = walk.get();
            let Some(left) = left.checked_sub(1) else {
                bail_ton_core_data!(
                    "Too many nodes on the paths of a dict: limit is {MAX_WALK_NODES}"
                );
            };
            walk.set((depth, left));
            Ok(())
        })
    }
}

impl Drop for WalkBudget {
    fn drop(&mut self) {
        WALK.with(|walk| {
            let (depth, left) = walk.get();
            walk.set((depth.saturating_sub(1), left));
        });
    }
}
