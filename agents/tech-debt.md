# Technical debt

Known gaps in TSA that are not fixed yet: unsupported behavior, missing upstream support, deferred work.
Each entry says what is missing, why it is not done, what unblocks it, and where prepared work lies.

Rules:

- Add an entry when a task is deferred or blocked; remove it in the change that resolves it.
- Prepared but unmerged work (tests, patches, notes) goes to [drafts/](drafts/README.md), one folder per entry,
  never into the source tree. Link the folder from the entry.
- Limitations of a specific engine area that are part of a diagnosis stay in the `Known limitations` section
  of the matching file in `problems/`; here go only items that need work to be scheduled.

## DICTIGETJMP is not supported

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

## Gas limit is not modeled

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
- **Prepared work.** [drafts/gas-limit/](drafts/gas-limit/README.md): a sandbox helper that lowers the gas price
  in the config, to check generated tests independently of the gas limit.
- **Why not done.** Needs a gas model for cell loads and cell creation in all cell and dictionary operations,
  and the gas limit check derived from the message value and the balance (`ACCEPT`, `SETGASLIMIT`).
- **Unblocked by.** No external blocker; scheduled work.
