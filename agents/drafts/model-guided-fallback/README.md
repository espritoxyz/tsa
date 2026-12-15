# Model-guided fallback on UNKNOWN

Status: to be resumed. The fixed cell data is in practice the persistent storage (c4) of the contract:
the hard products are message field × storage field, so fixing c4 to the parent model makes them linear.
Next steps: fix only the c4 cells (or only the cells inside nonlinear terms) instead of all requested
cells, so that the new constraint is less often contradicted, and measure on a workload with frequent
UNKNOWN after retries.

Draft for the tech-debt entry "Model-guided fallback for UNKNOWN solver results" in
[../../tech-debt.md](../../tech-debt.md).

`model-fallback.patch` (apply with `git apply` from the repository root) changes:

- `TvmCellDataFieldManager.readRequestedCellData`: reads the data of every cell whose data was requested
  or asserted in the state;
- `TvmStepScope.checkWithModelGuidedFallback` in `TvmStepScopeManager`: used by `assert` and `checkSat`;
  when the solver returns UNKNOWN, it adds `data(cell) == model(data(cell))` for these cells, with the
  model taken from `originalState.models`, and checks again. SAT replaces the UNKNOWN; otherwise UNKNOWN
  is kept.

The patch is experimental: the fallback is enabled by the environment variable `TSA_MODEL_FALLBACK` and
prints `MODELFALLBACK` lines to stderr. Before merging, remove both, decide which cells to fix (see the
tech-debt entry) and add a test.
