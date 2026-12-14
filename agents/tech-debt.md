# Technical debt

Known gaps in TSA that are not fixed yet: unsupported behavior, missing upstream support, deferred work.
Each entry says what is missing, its priority, why it is not done, what unblocks it, and where prepared work lies.

Rules:

- Add an entry when a task is deferred or blocked; remove it in the change that resolves it.
- Every entry has a **Priority**, and entries are ordered by it, highest first:
  - **High**: the engine gives wrong results (wrong verdicts, tests that cannot be built or fail when run)
    or a test had to be disabled because of it;
  - **Medium**: results are incomplete or imprecise on real contracts, but not wrong;
  - **Low**: an optimization or an idea without a measured gain, or work blocked by an external release.
  Revise the priority when the effect or the blocker changes.
- Prepared but unmerged work (tests, patches, notes) goes to [drafts/](drafts/README.md), one folder per entry,
  never into the source tree. Link the folder from the entry.
- Limitations of a specific engine area that are part of a diagnosis stay in the `Known limitations` section
  of the matching file in `problems/`; here go only items that need work to be scheduled.

## Exotic cells of input data have no format constraints

- **Priority.** High: wrong tests, and several tests are disabled because of it (see the list below).
- **What.** The `isExotic` field of a symbolic input cell is a free boolean, and nothing ties the data of a cell
  with `isExotic = true` to the format of an exotic cell: the first byte is the type (1 pruned branch, 2 library
  reference, 3 Merkle proof, 4 Merkle update), and the length of the data and the refs depend on the type. A model
  can therefore contain an exotic cell with arbitrary data, and building it for a test fails with
  `Cell type mismatch, expected: LIBRARY_REFERENCE 2, actual: -128` (or `MERKLE_UPDATE 4`) in
  `transformTestDataCellIntoCell`.
- **Effect.** Seen in `TvmPostProcessor.enumerateAuthValues`. The `code` and `data` cells of the symbolic
  `StateInit` in `generateSymbolicAuthCheckAddress` are created with `mightBeExotic = true`, so whenever the
  enumeration switches to an authorized code, the solver may choose an exotic `code` cell. To exclude an already
  found authorized code it may also make one of its cells exotic instead of changing the code. Fixing the kind of
  every cell of the found code (`codeCellKindsAreFixed`) closes only the second case. It happens more often when the
  solver gets small queries (the constraint slicing, `slicing/TvmSlicedCheck.kt`): about one run of
  `AuthByCodeTests` in five, about every second run of `AuthorizationWhitelistTest.jetton authorization`.
  `TvmTestStateResolver.resolveIsExotic` resolves an unconstrained `isExotic` as `false`, which hides the problem
  only when the field does not occur in the path constraints.
- **Why not done.** Needs constraints on the format of exotic cells wherever `isExotic` of an input cell can be
  `true`, or an explicit decision where exotic input cells are allowed at all; out of scope of the solver work.
- **Unblocked by.** No external blocker.
- **Disabled tests to enable when fixed** (remove `@Ignore`, run each several times: the failure is flaky):
  - `AuthByCodeTests` (the whole class, `tsa-test/.../checkers/AuthByCodeTests.kt`);
  - `AuthorizationWhitelistTest.jetton authorization` (`tsa-test/.../checkers/AuthorizationWhitelistTest.kt`).

## Gas limit is not modeled

- **Priority.** Medium: generated tests of contracts with many dictionary operations fail in the sandbox.
- **What.** TSA does not limit the gas of an execution by the gas bought with the message value: an execution
  that runs out of gas on the real network (exit code -14) is reported with the exit code it would reach
  with unlimited gas. Gas usage itself is underestimated: dictionary operations are charged their base
  price (26 for `DICTISETB`), while TVM also charges cell loads and cell creation (about 3400 for one
  `DICTISETB` in the sandbox).
- **Effect.** The minimum message value TSA picks for `recv_internal` (0.1 TON) buys 250 000 gas. On a contract
  with many dictionary operations per message, generated tests then fail in the sandbox with out of gas;
  `ContractsTest.testPumpersMaster` keeps test generation disabled for this reason: with the gas price lowered
  in the sandbox config all its generated tests pass. Do not raise the message value in generated tests to
  check them: the contract logic may depend on the value, and the expected exit codes then change.
- **Why not done.** Needs a gas model for cell loads and cell creation in all cell and dictionary operations,
  and the gas limit check derived from the message value and the balance (`ACCEPT`, `SETGASLIMIT`).
- **Unblocked by.** No external blocker; scheduled work.
- **Prepared work.** [drafts/gas-limit/](drafts/gas-limit/README.md): a sandbox helper that lowers the gas price
  in the config, to check generated tests independently of the gas limit.

## DICTIGETJMP is not supported

- **Priority.** Low: blocked by a `ton-disassembler` release.
- **What.** `DICTIGETJMP` (`TvmDictSpecialDictigetjmpInst`) is not handled in
  `TvmInterpreter.visitDictControlFlowInst`; only `DICTIGETJMPZ` is. The two differ only on a missing key:
  `DICTIGETJMPZ` pushes the key back, `DICTIGETJMP` pushes nothing.
- **Why not done.** The published `ton-disassembler` (`Versions.tvmDisasm`) does not recognize a method selector built
  with `DICTIGETJMP`: such a contract gets no methods, and the analysis fails with `NoSelectedMethodsToAnalyze`
  before the instruction is reached. The fix exists only in an unpublished local build of `ton-disassembler`.
- **Unblocked by.** A `ton-disassembler` release that disassembles a `DICTPUSHCONST` + `DICTIGETJMP` selector, and
  `Versions.tvmDisasm` updated to it.
- **Prepared work.** [drafts/dictigetjmp/](drafts/dictigetjmp/README.md): a Fift test comparing TSA with `fift`
  and the interpreter change.

## Model-guided fallback for UNKNOWN solver results

- **Priority.** Low: no measured gain yet.
- **What.** When Z3 returns UNKNOWN on an int-blasted query after all seed retries, the path is lost. On hard
  queries the nonlinear terms are message field × storage field; fixing the cell data to its values in the
  model the state already has (`TvmState.models`, the state before the new constraint) makes the query
  linear, and offline such queries become SAT almost always. Measurements are in
  [insights/z3-tuning-for-symbolic-execution.md](insights/z3-tuning-for-symbolic-execution.md).
- **Why not done.** With `phase_selection=5` the retry chain rarely fails, so the fallback runs a few
  times per run; fixing the data of all requested cells often contradicts the new constraint (UNSAT).
  The gain did not show in run time or test stability.
- **Unblocked by.** A workload where UNKNOWN after retries is frequent, and fixing only the cells whose data
  occurs inside nonlinear terms of the query (needs a walk over the translated query).
- **Prepared work.** [drafts/model-guided-fallback/](drafts/model-guided-fallback/README.md): the patch.
