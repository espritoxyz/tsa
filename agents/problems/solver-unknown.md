# Solver returns UNKNOWN or times out

An UNKNOWN answer is not a verdict on the path: TSA drops the branch (or the whole state) and the
analysis silently loses coverage. Treat every UNKNOWN as a bug to explain.

## Symptoms

- Debug log contains `Forked with status: UNKNOWN` or `Forked with assumptions with status: UNKNOWN`
  (written by `TvmComponents.LoggingSolver`; it is installed only when DEBUG is on for
  `org.usvm.machine` at solver creation — see [../debugging-tools.md](../debugging-tools.md)).
- `UNKNOWN result, retrying with random_seed=...` from `Bv2IntSolverWrapper`: the int-blasted query
  (Z3) came back UNKNOWN and is retried with the seeds in `RETRY_SEEDS`. One such query can cost up
  to five solver timeouts.
- Solver checks that take exactly `--solver-timeout` (default 1 s, `TvmOptions.solverTimeout`).
- Fewer results than expected, branches that never appear, states dying in postprocessing
  ([postprocess-drops.md](postprocess-drops.md)), loop states dropped
  ([loop-and-recursion-limits.md](loop-and-recursion-limits.md)).
- Native memory growth or a JVM stuck in a solver call: see [native-memory-oom.md](native-memory-oom.md).

## Rule: remove raw reads from hard queries first

If a value that takes part in hard constraints (nonlinear arithmetic, divisions, long chains of
overflow checks) comes from a raw read of cell data with a **shift by a symbolic amount**
(`bvlshr`/`bvshl` whose amount is not a constant, e.g. a read at a symbolic offset or with a
symbolic length), get rid of that raw read before anything else: make the load go through TL-B
([tlb-raw-fallback.md](tlb-raw-fallback.md)). Do not tune the solver, add simplifications or change
retries while such a read is in the query.

Extracts of cell data at **constant** positions are not a problem and are not a sign of a lost TL-B:
fields inferred by `StackFrameOfUnknown` are defined as constant slices of the cell data on purpose
(see [tlb-raw-fallback.md](tlb-raw-fallback.md)). In an int-blasted query they look like
`(mod (div (select data cell) 2^k) 2^w)`; replacing them with fresh field symbols does not make the
query easier.

## Rule: do not raise the timeout first

A larger `--solver-timeout` hides the cause, makes runs slower and does not help Yices, which does
not honor the timeout reliably on hard bit-vector queries. Raise it only after the checks below
show the query is already in its best form.

## How to confirm and localize

Go through these checks in order:

1. **Was the query int-blasted and sent to Z3?** `Bv2IntSolverWrapper` logs `Switched to int solver`
   / `Switched to bv solver` at DEBUG. A query with multiplication/division that stays on the BV
   solver (Yices) is the most common cause of UNKNOWN and memory blowup. Details and diagnosis:
   [int-blasting.md](int-blasting.md).
2. **Did TL-B memory fall back to raw reads?** Look for `Fallback to raw <kind>`
   (`logRawFallback` in `TvmSliceUtils.kt`). Raw reads replace typed TL-B fields with
   shifts/extracts over the whole cell data and make queries much heavier. See
   [tlb-raw-fallback.md](tlb-raw-fallback.md). Two caveats:
   - the raw read can itself be a *consequence* of an earlier UNKNOWN:
     `StackFrameOfUnknown.step` calls `scope.checkSat(assumeValue)` and, if it is not SAT (UNKNOWN
     included), returns `defaultResult` — TL-B gives up and the next loads are raw. In the log the
     order is: the load instruction → `Forked with status: UNKNOWN` → `Fallback to raw ...`. Find
     the first UNKNOWN on the path, not the first raw read;
   - the message is logged only for non-concrete values, so raw reads of concrete data are silent.
     Absence of the message does not prove that TL-B memory was used.
3. **Find the exact expression that makes the query hard** and remove it with a simplification in
   `TvmContext` ([simplifications.md](simplifications.md)). Typical offenders:
   - shifts whose amount is not a constant (often an ITE over a variable-length prefix such as the
     4-bit length of `Coins`) — rejected by `Bv2IntExprFilter`, which pins the query to Yices;
   - multiplication/division by an ITE whose leaves are symbolic: distribution over the ITE
     multiplies the number of nonlinear terms;
   - long ITE chains over concrete values that could be collapsed;
   - raw `bvmul`/`bvsdiv`/`bvsmod` built directly instead of `mkTvmMul`/`mkTvmSignedDiv`/
     `mkTvmSignedMod`: they are not hard symbols, so without another hard symbol the query stays on
     the BV solver.

To see the query, temporarily dump the assertions in `Bv2IntSolverWrapper.check` (e.g. when a check
takes longer than a threshold) and count node kinds: `bvmul`, `bvsdiv`, `ite`, `bvlshr`/`bvshl` with
non-constant amount, `zero_extend`. Remove the instrumentation before committing.

When a test is flaky because Z3 sometimes answers UNKNOWN, attach the program location (instruction
and `physicalLocation`) to every logged check, take the first hard location on the path and study its
dumped query offline with the Z3 version bundled in KSMT, many seeds and the real retry chain. The
measurement method and the Z3 parameters already tried are in
[../insights/z3-tuning-for-symbolic-execution.md](../insights/z3-tuning-for-symbolic-execution.md);
check there before tuning Z3 again.

## Constraint slicing

Every solver check of a state with new constraints goes through `checkSliced` (`slicing/TvmSlicedCheck.kt`):
`TvmStepScope.assert`, `checkSat` and `fork*` (via `checkWithNewConstraint`), `doWithConditions` and `assertIfSat`
(via the TSA `forkMulti`, which replaces `WithSolverStateForker.forkMulti` of USVM), `applySoftConstraints`, and the
re-check after hash equalities are resolved in `TvmPostProcessor` (seeded by the constraints the old model
violates). Only the initial state is solved whole. `checkSliced` first sends the solver only the
slice of the path related to the new constraints: the constraints connected to them by shared free values, directly
or through other constraints (`sliceRelatedTo` in `slicing/TvmConstraintSlice.kt`), plus all type and reference
equality constraints. UNSAT of the slice is UNSAT of the path. A model of the slice is combined with the state's
model (`TvmModel.combinedWith` in `slicing/TvmLayeredModel.kt`): registers, mocks and input fields keyed by
`TvmSymbolKey` are read from the model that solved them, everything else from the newest model. Cell data is
keyed by bit ranges (`TvmSymbolKey.CellDataBits`): an `extract` over shifts by constants of the data of an input
cell depends only on the bits it takes, keys of one cell are related when their ranges overlap, and the combined
model assembles the data bit by bit from the models that solved each range. So a load of a maybe bit or of a field
at a constant offset does not pull in the constraints on other fields of the cell. The slice also splits the data
of such cells into disjoint parts (`TvmConstraintSlice.cellDataParts`, built in `slicing/TvmCellDataBits.kt`): the
query gets a constant per part instead of the 1023-bit value (`TvmContext.mkCellDataPartSymbol`, the same for a cell
and a range in every query), and the combined model takes the bits of the
data from the values of these constants. A cell whose data the slice reads in any other way (as a whole, at a
symbolic offset, under writes, inside addresses or account ids) is not split. A caller of `checkSliced` that adds
constraints of its own to the query must rewrite them with the function `checkSliced` passes to it. Any other use of the data (a
shift by a symbolic amount, the data as a whole) keys all its bits, and so do all loads after a field of variable
length. On UNKNOWN the
whole path is checked. A path with readings that cannot be keyed (dictionaries, arrays, sets, ranged copies) is
not sliced. So a hard part of the path (nonlinear arithmetic) reaches the solver only when the new constraint
is connected to it. When you dump a query for diagnosis, dump the slice too: it is the one solved first.
The combination relies on the models of the state satisfying its path constraints (see the invariant in
[../diagnosing.md](../diagnosing.md)); background and measurements:
[../insights/constraint-independence-with-model.md](../insights/constraint-independence-with-model.md).

## Where UNKNOWN is consumed

- `TvmStepScopeManager` (`TvmStepScope.assert`, `fork`, `forkWithCheckerStatusKnowledge`,
  `checkSat`): UNKNOWN kills the branch; callers can react via `unknownBlock` /
  `blockOnUnknownTrueState` / `blockOnUnknownFalseState`.
- `StackFrameOfUnknown.step`: UNKNOWN → TL-B default frame (raw reads later).
- `TvmPostProcessor.postProcessState`: any non-SAT after hash transformation kills the state.
- Places that assert constraints that must hold may throw on UNKNOWN instead of dropping the
  branch; if you see such an exception, handle UNKNOWN there through `unknownBlock` instead of
  failing the run (as `ReceiverInput.assertArgConstraints` does).

## Fix approaches

- Make the query int-blastable: [int-blasting.md](int-blasting.md).
- Keep TL-B typed memory: [tlb-raw-fallback.md](tlb-raw-fallback.md).
- Add a syntactic simplification so the hard pattern is never built:
  [simplifications.md](simplifications.md).
- Avoid creating fresh symbols when the value is computable concretely (concrete cells, concrete
  fees): every unnecessary symbol adds branches and constraints.

## Verification

- Re-run the same analysis with DEBUG logging and compare: number of `Forked with status: UNKNOWN`,
  number of `retrying with random_seed`, number of `Fallback to raw`, results count, run time.
- Add a focused `tsa-test` contract reproducing the pattern (see [../development.md](../development.md))
  and, for simplifications, a solver-equivalence unit test in `tsa-core/src/test`.
- Check the run with and without int-blasting (`--no-int-blasting` / `TvmOptions.useIntBlasting`)
  when the change touches the solver path.

## Known limitations

- Z3 can still answer UNKNOWN on nonlinear integer arithmetic after int-blasting (products of wide
  fields followed by division) when the new constraint is connected to that arithmetic; the seed retries in
  `Bv2IntSolverWrapper.wrappedCheck`, `phase_selection=5` in `TvmComponents` and the slicing above only
  partly help.
- Equality of hashes of two input cells with symbolic refs count is not handled well and leads to
  postprocess deaths; see [postprocess-drops.md](postprocess-drops.md).
