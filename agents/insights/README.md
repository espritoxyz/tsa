# Insights

General findings and ideas that are useful beyond one TSA defect: how solvers behave on the queries a
symbolic executor produces, measurement methods, approaches that worked or failed. These files are
shared with related research teams, so each one must be readable without knowing TSA internals.

Rules for this folder:

- One topic per file. A file states the finding, the evidence for it and how to reproduce the
  measurement; ideas that are not checked yet are marked as such.
- Numbers are allowed here (unlike the rest of `agents/`), but only together with the method that
  produced them: the query set, solver version, timeout, number of seeds and the measured noise. No
  logs, run ids or paths to local files.
- Record negative results too: an approach that did not help, with the measurement, saves others the
  same work.
- Write for a reader who knows symbolic execution and SMT solvers but not TSA: no TSA class, file,
  option or test names, no TVM/TON terms without a one-phrase explanation. Describe the engine by
  what it does ("the executor keeps a model per state"), not by how TSA implements it.
  Engine-specific instructions (where to change the code, how to diagnose a TSA run) belong to
  [../problems/](../diagnosing.md); link to them instead of repeating.
- When a finding is outdated by a change in the engine or the solver, update or delete the file.
- Every file gets a row in the table below.

| File | Topic |
|---|---|
| [z3-tuning-for-symbolic-execution.md](z3-tuning-for-symbolic-execution.md) | Tuning Z3 for int-blasted nonlinear queries: which parameters help, which do not, how to measure |
| [constraint-independence-with-model.md](constraint-independence-with-model.md) | Solving only the part of the path connected to the new condition and combining models: exact, avoids re-solving hard parts |
