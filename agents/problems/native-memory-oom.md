# Native memory grows, OOM, the solver hangs

TSA keeps a single long-lived solver per analysis (`TvmComponents.mkSolver`, closed in
`TvmComponents.close`): Yices for bit-vectors and Z3 for int-blasted queries, both native
libraries. Their memory is outside the JVM heap, so `-Xmx` does not limit it and heap dumps do not
show it.

## Symptoms

- Process RSS far above `-Xmx` while the heap is small; the run is killed by the kernel OOM killer
  (no Java `OutOfMemoryError`, the process just disappears).
- The run stops making progress: no new log lines, one thread at 100% CPU inside a solver call.
- A run killed this way writes no SARIF: results are written only at the end of the analysis.

## How to confirm

1. Separate heap from native memory. Run the JVM with `-XX:NativeMemoryTracking=summary` and sample
   every few seconds (a 15 s period misses short spikes):
   - `VmRSS` from `/proc/<pid>/status`;
   - `jcmd <pid> GC.heap_info`;
   - `jcmd <pid> VM.native_memory summary` (JVM-internal native memory; memory allocated by the
     solver libraries shows up only as RSS not accounted for here).
   When RSS crosses a threshold, take a thread dump (`jstack <pid>`).
   Find the PID with `jps -l`. When killing a run from a script, match the process by
   `tsa-cli.jar`, not by a path that also occurs in your own shell command line
   (`pkill -f '<dir>'` can kill the shell that runs it).
2. Read the solver frame in the thread dump:
   - `Yices.checkContext` ← `Bv2IntSolverWrapper.check` ← `TvmStepScope...`: a bit-vector query
     with wide nonlinear arithmetic that was not int-blasted. Yices does not reliably honor the
     timeout on such queries and can allocate several GB for one check;
   - `Native.INTERNALsolverAssert`: Z3 stuck while asserting (the soft timeout applies only to
     `check`);
   - `Native.INTERNALsolverCheck`: Z3 check running past the timeout.
3. Distinguish a single huge check (RSS jumps during one call) from steady growth over the run.

## Causes and where to look

- **Heavy query on the BV solver.** The query contained `tvm_mul` / `tvm_signed_div` but the
  filter pinned it to Yices (non-constant shift, non-constant bitwise op), or the arithmetic was
  built with raw BV ops and never marked hard. See [int-blasting.md](int-blasting.md).
- **Z3 hangs in assert.** Historically caused by asserting a not-int-blastable expression into the
  int solver. `Bv2IntSolverWrapper` now runs the filter on every `assert`/`assertAndTrack`
  (`ensureBvSolverIfNotIntBlastable`) in both modes; if you see this again, check that a new
  assert path does not bypass the filter.
- **Huge formulas.** ITE explosion from distributing nonlinear ops over ITEs with symbolic leaves,
  or raw TL-B reads. See [simplifications.md](simplifications.md) and
  [tlb-raw-fallback.md](tlb-raw-fallback.md).
- **Slow steady growth** of native memory with one long-lived solver; not a JVM leak.

## Fix approaches

Fix the query, not the limits: make it int-blastable, keep TL-B typing, add a simplification. After
the fix, check the thread dumps again — the Yices check frame on hard queries should disappear.

## Verification

- Re-run with the sampler: max RSS, number of long checks, no Yices frame on heavy arithmetic.
- Count heavy queries before/after by temporarily dumping checks longer than a threshold in
  `Bv2IntSolverWrapper.check` (remove the instrumentation afterwards).

## Known limitations and approaches that did not work

- Periodic solver reset does not help a single-check blowup (the memory is taken by one call), and
  resetting native solvers mid-analysis risks crashes. Closing `KZ3Solver`/`KYicesSolver` itself is
  safe: USVM models are detached from the solver.
- Z3 `rlimit` and `interrupt()` do not bound `assert`; there is no cancellation scope there.
- Raising `--solver-timeout` does not help: Yices ignores it on these queries.
- Direction agreed but **not implemented**: run the native solvers in a separate process with a
  wall-clock and RSS limit; a killed check is reported as UNKNOWN. The bv2int rewriting and TSA
  symbols stay in the main process, only plain ksmt expressions cross the boundary. `ksmt-runner`
  is not a dependency now. Its pitfalls: `hardTimeout` also bounds the replay RPC, a killed assert
  corrupts the replay state, and assert lists become one RPC per expression.
