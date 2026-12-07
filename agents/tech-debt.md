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
