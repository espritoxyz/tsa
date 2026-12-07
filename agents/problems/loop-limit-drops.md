# States dropped by the loop iteration limit

Read this when the log has `Drop state <id> | iteration limit exceeded ...` lines, or when a loop body
(dict iteration, list walk, retry loop) is never explored past the first iterations.

## Symptoms

- Debug log line from usvm `LoopLimiterPs` or `IterativeDeepeningPs`:
  `Drop state <id> | iteration limit exceeded <n> at ...`.
- A loop whose exit depends on symbolic data (for example `DICTUGETNEXT` over an input dict) never
  reaches the code after the loop. The same contract works with `--no-iteration-limit`.
- The drops appear after a change in TL-B reading, loads, or dict handling, even though the loop
  itself did not change.

## How the limit works

- Option `TvmOptions.loopIterationLimit`, default `TvmMachine.DEFAULT_LOOP_ITERATIONS_LIMIT` (2).
  CLI: `--iteration-limit N` and `--no-iteration-limit`. The CLI help says: "Only the iterations where
  forking occurred are accounted for by this restriction."
- Loop bodies are wrapped in `TvmLoopEntranceContinuation` (`TvmLoopsInterpreter`). It executes
  `TsaArtificialLoopEntranceInst(id)` at the start of every iteration.
- `TvmLoopTracker.findLoopEntrance` recognizes that instruction. `isLoopIterationFork` always returns `true`,
  so **any** fork point registered inside the iteration makes the iteration count.
- `createPathSelectorLevel1` (`TvmPathSelectorCreation.kt`) wraps the selector in
  `LoopLimiterPs(ps, loopTracker, loopIterationLimit - 1)`. The `DFS_BASED` inner DFS and
  `DFS_STRICT`/`BFS_BASED` use `IterativeDeepeningPs` with the same limit. A state over the limit is dropped
  when it is added to the selector.
- A **fork point** is a `pathNode` added to `TvmState.forkPoints`. They are added in
  `TvmStepScopeManager.kt`:
  - `doWithConditions` adds one when **more than one** given condition is not syntactically `false`
    (`givenConditionsWithActions.count { !it.condition.isFalse } > 1`). This happens **before**
    `forkMulti` and does not depend on how many branches turn out SAT.
  - `TvmStepScope.forkWithCheckerStatusKnowledge` (used by `fork`) adds one to the new state and the
    original state when the false branch is alive. On UNKNOWN it adds one to the original state too.
    This is deliberate ("to avoid breaking iteration limit"): otherwise a loop with UNKNOWN exits would not be bounded.
  - The private `assert(registerForkPoint = true)`. Public `assert` passes `false`.

## How to confirm

1. Enable the debug log and find the `Drop state` lines. Note the state id and the location.
2. Use `StateHistoryGraph.getPathPretty(stateId)` (debugger), or follow its `NewState` edges in the dump,
   to list the instructions between two `TsaArtificialLoopEntranceInst` executions
   (see [../debugging-tools.md](../debugging-tools.md)).
3. In that iteration, find the instructions that registered fork points. The suspects are
   `doWithConditions` calls (dict operations, TL-B handlers in `TvmDataCellTypesHandlers.kt`,
   `StackFrameOfUnknown`, `tsa_fork_without_solver`, action handling) and `fork` /
   `forkWithCheckerStatusKnowledge` calls.
4. Check whether the forks really produced more than one live state. Look for `Forked with status`
   in the debug log, or for the number of children in the graph. If one branch was UNSAT and the iteration
   still counted, you have the "spurious fork point" case.

## Causes and where to look

| Cause | Where |
|---|---|
| `doWithConditions` registers a fork point for conditions that are later UNSAT | `TvmStepScopeManager.doWithConditions` |
| A new or changed TL-B / load path calls `doWithConditions` with several candidate variants inside a loop | `TvmDataCellTypesHandlers.kt`, `StackFrameOfUnknown`, `TvmDictOperationInterpreter` |
| UNKNOWN on a branch condition (counted on purpose) | `forkWithCheckerStatusKnowledge`; fix the UNKNOWN, see [solver-unknown.md](solver-unknown.md) |
| The loop really forks every iteration (symbolic dict size, symbolic counter) | expected; raise `--iteration-limit` or redesign the checker |

**Rule:** when drops appear after changing TL-B or loads, look at the `forkPoints +=` sites and at
the new `doWithConditions` calls. Do not look at the loop.

## Fix approaches

- Register a fork point only when the fork really branched. In `doWithConditions` this means
  registering after `forkMulti`, only if it returned more than one non-null (alive) state, and adding
  the point to **every** alive state, not only to `originalState`.
  - Keep the UNKNOWN behaviour of `forkWithCheckerStatusKnowledge`.
- Do not pass branches that are known to be impossible. Filter conditions that are syntactically
  `false` before calling `doWithConditions` (the count already ignores `isFalse`), and simplify
  conditions so they fold to `false` (see [simplifications.md](simplifications.md)).
- Do not work around this by raising the default limit or by turning the limit off in tests.

## Verification

- A test with a loop over symbolic data that must reach the code after the loop with the default
  limit. Dict loops in `tsa-test` (`DICTUGETNEXT`-style iteration) are good candidates. Grep
  `tsa-test/src/test` for `iterationLimit` / `loopIterationLimit` to see which tests set it.
- After the fix, the `Drop state ... iteration limit exceeded` lines for that loop should disappear.
  Results with `--no-iteration-limit` should not change.

## Known limitations

- In the current code `doWithConditions` counts syntactic candidates, not SAT branches. Any helper
  that offers several TL-B variants or dict cases inside a loop may use up the iteration budget even
  when only one variant is feasible.
- `TvmLoopTracker.isLoopIterationFork` does not look at the fork point. Forks in nested calls
  inside the body count for the enclosing loop.
