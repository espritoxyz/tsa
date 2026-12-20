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

## Input exotic cells other than library references

- **Priority.** Low: not seen to matter on real contracts.
- **What.** A symbolic input cell created with `generateSymbolicCell(mightBeExotic = true)` (now only the `code`
  and `data` of the symbolic `StateInit` in `generateSymbolicAuthCheckAddress`) is either ordinary or a library
  reference cell: `exoticCellIsLibraryReference` constrains an exotic one to the `0x02` type byte, 264 data bits
  and no refs. Pruned branch (1), Merkle proof (3) and Merkle update (4) cells are excluded, so the auth analysis
  does not report an authorized code of these types. All other input cells are ordinary.
- **Why not done.** Library references are enough for the current use (contract code stored as a library);
  the other formats need their own constraints: the level mask and the hashes and depths of a pruned branch,
  one or two refs with their hashes and depths for Merkle proofs and updates.
- **Unblocked by.** No external blocker; a contract where such input cells matter.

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
