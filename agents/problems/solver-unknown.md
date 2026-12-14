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

- Z3 can still answer UNKNOWN on nonlinear integer arithmetic after int-blasting; the seed retries
  in `Bv2IntSolverWrapper.wrappedCheck` only partly help.
- Equality of hashes of two input cells with symbolic refs count is not handled well and leads to
  postprocess deaths; see [postprocess-drops.md](postprocess-drops.md).
