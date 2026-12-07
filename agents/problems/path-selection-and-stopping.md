# Path selection and stopping

Read this when the analysis explores the wrong part of the contract, stops by timeout with live
states, never reaches a branch you expect, or crashes inside a path selector.

## Symptoms

- The run ends by timeout (`Stop reasons` in the log names a timeout strategy) and some expected
  branches or message-ID sets are missing.
- One part of the contract (one opcode, one loop, one dict iteration) gets all the steps while other parts get none.
- `--add-timeout-if-not-satiated` extends the timeout (`Extended timeout by ...`) but the missing
  branches still do not appear.
- Crash `Expected state <id> to be out of [TvmUncoveredInstSeedStrategy]` or `Unexpected update`
  from `TvmSeedBasedPathSelector`.
- States with an `addr_none` address never show up in the results.

## How to confirm

1. Run with debug logging (see [../running-analysis.md](../running-analysis.md)) so that `StateHistoryGraph` is dumped
   at the end of the run (it is added only when debug is enabled, `TvmMachine.kt`).
2. Find states that were alive at the stop: a state is hung if it appears as `NewState(stateId=X)`
   but has no `-> Dead` / `-> Terminated` edge of its own. See [../debugging-tools.md](../debugging-tools.md) for the format
   and an `awk` recipe.
3. Look at where hung states stand (`getPathPretty` in `StateHistoryGraph`). If they are at the
   branch you need, the problem is the scheduling or the stop, not the solver or the interpreter.
4. If the branch is never created at all, this file is the wrong place: see
   [solver-unknown.md](solver-unknown.md), [loop-and-recursion-limits.md](loop-and-recursion-limits.md),
   [missing-messages.md](missing-messages.md).

## How the path selector is built

`createPathSelector` in `tsa-core/.../machine/ps/TvmPathSelectorCreation.kt` builds layers from the
outside in:

- Top (optional):
  - `ConstantTimeFairPathSelector` when `TvmOptions.divideTimeBetweenOpcodes` is set. There is one
    sub-selector per concrete opcode, plus `ExcludedOpcodes` and `NoOpcode`, and time is split evenly between them.
  - A trace filter when `followTrace` is set (`--follow-trace`). It keeps only states whose physical
    instruction trace is a prefix of the saved trace.
- Level 0: `TvmSemanticPriorityPathSelector`. It has two inner selectors: one for
  `SemanticPriority.NORMAL` states and one for `LOW` ones. LOW states run only when no NORMAL state
  is left. If `TvmOptions.ignoreLowPriorityStates` is set, they are not added at all, which means they are dropped.
  - The CLI sets `ignoreLowPriorityStates = !--analyze-low-priority-states`, so **the CLI drops LOW
    states by default**. The `TvmOptions` default is `false`, which keeps them (tests).
  - LOW priority currently comes from the `addr_none` variant of `TvmCellDataMsgAddrRead`
    (`forkOnAddrNone`, `TvmCellDataTypeRead.kt`). `StackFrameOfUnknown` sets it on the forked state.
    `TvmInterpreter.step` resets `semanticPriority` to `NORMAL` at the start of each step, so the
    priority only affects where the forked state is queued.
- Level 1: `LoopLimiterPs` with `loopIterationLimit - 1`. It is skipped when level 2 is already an
  `IterativeDeepeningPs`. See [loop-and-recursion-limits.md](loop-and-recursion-limits.md).
- Level 2: `TvmOutOpcodePathSelector` when `groupByOutOpcodes` is set
  (`--group-states-by-out-messages`). States are grouped by the set of `MsgIdentifier` hashes in
  `c5IdentifierList` (`getStateKey`). `peek()` picks a **random** group, with `Random(0)`.
  - A debug log line `Chose key [] for the step` means the chosen group has not sent any message yet.
    The set holds message-ID hashes, not opcodes.
- Level 3: `TvmOptions.pathSelectionStrategy`:
  - `DFS_BASED` (default) → `TvmSeedBasedPathSelector`. It is **not** a plain DFS, see below.
  - `DFS_STRICT` (`--strict-dfs-path-selector`) → `IterativeDeepeningPs(DfsPathSelector)`.
  - `BFS_BASED` → `TvmUncoveredInstPathSelector(IterativeDeepeningPs(BfsPathSelector))`. It prefers
    states whose next physical instruction was never peeked. No CLI flag selects it.

### Seed-based selector (`DFS_BASED`)

`TvmSeedBasedPathSelector` runs a DFS-like inner selector (`IterativeDeepeningPs(DfsPathSelector)`)
from one **seed** state. When the inner selector is empty or `strategy.shouldGetNewSeed()` is true,
it does the following:
1. moves all states of the inner selector into the strategy (`addPausedStates`);
2. takes a new seed from the strategy (`getNewSeed`);
3. starts a fresh inner selector from that seed.

The seed strategies are:
- `TvmRandomTreeSeedStrategy` is the default. It picks a random leaf of the execution tree
  (`RandomTreePathSelector`, `Random(0)`). It asks for a new seed after `DEFAULT_SHAKE_AFTER_DEATHS`
  (7) dead states in a row, counted through `updateStats` and its `Observer` (`onStateTerminated`).
- `TvmUncoveredInstSeedStrategy` is used only with `addTimeoutIfNotSatiated`. It keeps paused states
  whose next real instruction's physical location was not yet peeked **within the same key**. The
  key is the message-ID set when `groupByOutOpcodes` is on, otherwise `Unit`.
- `TvmCompositeSeedStrategy` combines them as [uncovered-inst, random-tree]. `updateStats` goes only to
  the strategy that produced the last seed.

States whose last statement is a `TsaArtificialInst` are put into `makeOneStepFor` and stepped
before anything else, but only if `canExtendTime` (`addTimeoutIfNotSatiated`) is set. This
"force one more step" check is local to `TvmSeedBasedPathSelector`; it is not a state flag.

## How stopping works

- Default: `TimeoutStopStrategy(options.timeout)`, with no limit unless `--timeout` is given,
  combined in `GroupedStopStrategy` with the step limit and the additional stop strategy
  (`--stop-when-exit-codes-found`). See `docs/reference/stopping.md` for the user-facing options.
- With `addTimeoutIfNotSatiated` (`--add-timeout-if-not-satiated`), the stop strategy is
  `TvmCompositeExtendingTimeStrategy` (`createPsContext`).
  - When the time is over, it asks every registered `TvmExtendingTimeStrategy` for `requestMoreTime()`:
    - `TIME_STEP` extends the timeout by one more `timeout`;
    - `ONE_STEP` allows one more step (pending `makeOneStepFor` states);
    - `NONE` stops.
  - `TvmOptions` checks require a finite `timeout`. The option is incompatible with
    `divideTimeBetweenOpcodes` and with `followTrace`.
  - "Satiated" means **physical-instruction coverage per key**. It does not mean all paths. The
    timeout is extended while some paused state stands at an unvisited physical instruction for its key.
    Paths that reach the same instructions in a new combination do not extend the timeout.

## Causes and where to look

| Cause | Where |
|---|---|
| Random group choice spends time on groups that are already well covered | `TvmOutOpcodePathSelector.peek` |
| Wanted branch differs only by data, not by instruction, so no extension | `TvmUncoveredInstSeedStrategy.addStateIfNewInst` |
| Seed rarely changes inside a deep subtree | `TvmRandomTreeSeedStrategy.shouldGetNewSeed`, `DEFAULT_SHAKE_AFTER_DEATHS` |
| Needed states are LOW priority and dropped by the CLI | `TvmSemanticPriorityPathSelector.add`, `--analyze-low-priority-states` |
| States dropped by loop limit before they could be scheduled | [loop-and-recursion-limits.md](loop-and-recursion-limits.md) |

## Fix approaches

- New scheduling criteria belong in a `SeedStrategy` (combine it through `TvmCompositeSeedStrategy`)
  or in a wrapper layer in `TvmPathSelectorCreation.kt`. Do not put them in the interpreter.
- To lower the priority of a class of forks, give the fork a `SemanticPriority.LOW` label (as the
  `addr_none` label does) and do not add a new selector.
- A new reason to extend time must implement `TvmExtendingTimeStrategy` and be registered through
  `TvmCompositeExtendingTimeStrategy.addExtendingTimeStrategy`. Always add a bound: never keep
  arbitrary unfinished states alive forever.

### Invariants that must hold

- `TvmSeedBasedPathSelector.peek()` calls `strategy.updateStats(lastPeekedState)` **first**. The
  dead-state count of `TvmRandomTreeSeedStrategy` depends on this order relative to
  `onStateTerminated` in `UMachine.run`. If you move the call (for example, only into
  `requestMoreTime`), the RandomTree shake after deaths is silently disabled.
- `TvmUncoveredInstSeedStrategy.updateStats` checks that the last peeked state is **not** in its pool.
  The crash `Expected state ... to be out of` means a state went back into the pool (through
  `addPausedStates`) while it was still `lastPeekedState`. This happens on the paths that hand states
  back: `extractStatesFromBasePS`, `requestMoreTime`, and the `makeOneStepFor` branch of `update`.
  - The fix is to reset `lastPeekedState = null` at each such hand-over point (the current code does this).
  - Do **not** make the check idempotent: it guards the reinsertion order.
- `update(state)` requires `state == lastPeekedState`.

## Verification

- Run `tsa-test` tests that use the relevant options. Grep for `addTimeoutIfNotSatiated`,
  `groupByOutOpcodes` and `pathSelectionStrategy` in `tsa-test/src/test` to find them.
- Compare `StateHistoryGraph` hung-state sets and the result count before and after. Use the same
  timeout and a fixed seed. All the random choices here use `Random(0)`, so runs are comparable.

## Known limitations

- Coverage-driven extension only sees physical instructions. It cannot tell branch directions or
  data-dependent paths apart.
- `TvmOutOpcodePathSelector` chooses groups uniformly at random and ignores group size and progress.
