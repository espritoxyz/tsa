# Debugging tools

How to get evidence from a run. Enabling debug logs: [running-analysis.md](running-analysis.md#logs).
What the evidence means for quality: [evaluating-quality.md](evaluating-quality.md), [diagnosing.md](diagnosing.md).

## Reading the stdout log

Line format: `HH:mm:ss.SSS |L| <Logger> - <message>` (`L` = `D/I/W/E`).

### Anchor lines

| Message | Logger | Meaning |
|---|---|---|
| `Started: TvmMachine.run(...)` / `Finished (in N sec): TvmMachine.run(...)` | `MachineKt` (USVM) | One machine run (one method or one checker analysis). The `Started` line names the top path selector. |
| `Stop reasons: ...` | `MachineKt` | Printed only when the run stopped with states still in the path selector (timeout, step limit, exit codes found). |
| `Drop state <id> \| iteration limit exceeded <n> at ...` | `MachineKt` (`LoopLimiterPs`) | State dropped by `--iteration-limit`. See [problems/loop-and-recursion-limits.md](problems/loop-and-recursion-limits.md). |
| `Maximum recursion depth of method <id> is reached, dropping the state` | `TvmInterpreter` (warn) | State dropped by `--max-recursion-depth`. Same file. |
| `Forked with status: SAT/UNSAT/UNKNOWN`, `Forked with assumptions with status: ...` | `TvmComponents` (`LoggingSolver`) | Every solver check. UNKNOWN = timeout or solver gave up. See [problems/solver-unknown.md](problems/solver-unknown.md). |
| `Switched to int solver` / `Switched to bv solver` | `Bv2IntSolverWrapper` | Which backend got the query: Z3 on int-blasted formulas, or Yices on bit-vectors. See [problems/int-blasting.md](problems/int-blasting.md). |
| `UNKNOWN result, retrying with random_seed=...` | `Bv2IntSolverWrapper` | Z3 returned UNKNOWN on an int-blasted query and is retried. |
| `Fallback to raw <kind>` (`int load`, `coins read`, `bit array load`, `address load`, ...) | `logRawFallback` in `TvmSliceUtils` (`org.usvm.logger`) | TL-B memory gave up; the read is raw. Printed only for non-concrete values. See [problems/tlb-raw-fallback.md](problems/tlb-raw-fallback.md). |
| `No TL-B structure for builder <b>: cell <c> is created without TL-B`, `No TL-B structure for appended builder ...` | `TvmReferenceToLabelMapper.setCellInfoFromBuilder`, `appendTlbBuilder` (`org.usvm.logger`) | A builder lost its TL-B structure; the cell made from it has no TL-B. Printed only for non-concrete data. Same file. |
| `Changing state after solving constraints from hashEqualityTransformer`, `Death in hashEqualityTransformer`, `Contradicting constraints after hashEqualityTransformer`, `Cannot get model after hashEqualityTransformer`, `Cannot assert ... constraints` | `TvmPostProcessor` | Postprocessing outcomes. See [problems/postprocess-drops.md](problems/postprocess-drops.md). |
| `Exception is thrown during the interpretation of <inst> instruction, dropping the state.` | `TvmInterpreter` (warn) | Engine bug hidden by `quietMode`; the state is killed. Always investigate. |
| `SENDRAWMSG with id <n>` | `TvmActionsInterpreter` | A message was queued; `<n>` is `MsgIdentifier.hash()`. |
| `Chose key [...] for the step` | `TvmOutOpcodePathSelector` | Group key of the stepped state = IDs of messages sent so far. `[]` means no message has been sent yet; it is not an ID. |
| `Method <id>`, `Coverage: ...` (info), `States: N, exceptional: M`, `=====...` | `TvmAnalyzerKt` | End of a method analysis. `N` is the number of resolved states. |

### Huge lines

Debug logs contain lines of several megabytes (cell dumps, `TvmMachine.analyze(...)` arguments).
Line-number tools (`sed -n`, `grep -n` + `head`, editors) become unreliable or very slow.

- Stream with `awk` and split by content markers, not by line numbers.
- Truncate before printing: `grep -F 'Forked with status' log | cut -c1-200`.
- Count instead of printing: `grep -c 'Forked with status: UNKNOWN' log`.
- A run may contain several `Started`/`Finished` pairs; scope your query to the right one, e.g.
  `awk '/Started: TvmMachine.run/{n++} n==2' log`.
- Before drawing conclusions, check that the log belongs to the build and run you think it does
  (first timestamp, `Started`/`Finished`, final `States:`).

## StateHistoryGraph dump

`StateHistoryGraph` (`tsa-core/src/main/kotlin/org/usvm/machine/statistics/StateHistoryGraph.kt`)
is attached when `TvmMachine` logs at debug level, and prints the graph in `onMachineStopped()`,
right before `Finished`. The dump starts with a line `0:`.

```
<stateId>:
  -> NewState(stateId=<child>) by (<cellHashHex>,<offset>)#<occurrence> (inst <mnemonic>)
  -> Dead by (...)
  -> Terminated by (...)
```

- `NewState`: a fork at that instruction; `#k` is the k-th visit of that location by this state.
- `Terminated`: the state finished and was kept (`stateReachable = true`).
- `Dead`: the state finished but was not kept (UNSAT, dropped, or replaced by postprocessed copies).
- No terminal edge: the state was still alive when the machine stopped. With a timeout stop reason
  it is a hung or starved state. A block with no edges at all: created but never stepped.
- `(null,null) (inst postprocess)`: `TsaArtificialPostprocessInst`. `Terminated` there = finalized;
  `Dead` with no `NewState` = dropped in postprocessing; `NewState` + `Dead` = replaced by the
  postprocessed copy (see `TvmInterpreter.postProcessState`).
- States that finished:

  ```
  awk '/^[0-9]+:$/{c=$0; sub(/:$/,"",c); next}
       /-> (Dead|Terminated) by/{if (c!="") term[c]=1}
       END{for (k in term) print k}' log
  ```

  A state is alive-at-stop if it appears as `NewState(stateId=X)` but not in this set.
- Use `getPath(stateId)` / `getPathPretty(stateId)` from a debugger or a temporary log line to get
  the fork path to a state.

## JVM and native solver diagnostics

- Find the process: `jps -l` (shows the jar path for CLI runs, `GradleWorkerMain` for tests).
- Hang inside a solver: take two `jstack <pid>` dumps several seconds apart.
  - `com.microsoft.z3.Native.INTERNALsolverAssert` = Z3 stuck on assert; the solver timeout does not
    apply to asserts.
  - `com.microsoft.z3.Native.INTERNALsolverCheck` = Z3 check.
  - `com.sri.yices.Yices.checkContext*` = Yices check (bit-vector path; may ignore the timeout on hard
    nonlinear queries).
  - Walk up the stack through `Bv2IntSolverWrapper` and `TvmStepScopeManager` to the interpreter
    frame to find the instruction.
- Memory: the heap is usually not the problem; native solver memory is.
  - Run with `-Xmx4g -XX:NativeMemoryTracking=summary`.
  - `jcmd <pid> GC.heap_info`, `jcmd <pid> VM.native_memory summary`, and `VmRSS` from
    `/proc/<pid>/status`. Sample every few seconds into a file so the data survives a crash.
  - RSS far above heap + NMT total = memory allocated by native solver libraries.
  - See [problems/native-memory-oom.md](problems/native-memory-oom.md).
- When killing a run, match the jar (`pkill -f tsa-cli.jar`), not a path that also appears in your own
  shell command line.
- SARIF is written only at the end; a killed or OOM-killed run leaves no report.

## Temporary instrumentation

When logs are not enough, add debug code, rebuild the jar, reproduce, then remove the code before committing.

- Message identity: log `id.callstack` and `id.timesCallStackWasSeen` next to `SENDRAWMSG with id`
  (`TvmActionsInterpreter`, `C5ActionIdentifier.MsgIdentifier` in `TvmRegister.kt`). Equal hashes =
  same send site; different hashes at one site point to a different call stack.
- Why a query is not int-blasted: in `Bv2IntSolverWrapper`, run a fresh
  `Bv2IntExprFilter(ctx, excludeNonConstBvand = true, excludeNonConstShift = true)` over the asserted
  expressions and log the rejected nodes. The shared filter caches visit results and will not report a
  node twice.
- TL-B: log at `StackFrameOfUnknown.step` and at the raw fallbacks in `sliceLoadIntTlb` /
  `sliceLoadGramsTlb` (`TvmSliceUtils.kt`).
- Prefer a small repro contract in `tsa-test` over instrumenting a long run; it becomes the regression test.

## `opcodes` command

`TvmOpcodeExtractor` (`tsa-core/src/main/kotlin/org/usvm/machine/TvmOpcodeExtractor.kt`) explores
`recv_internal` with BFS (`BFS_BASED`, failures excluded) and reads the first 32 bits of the body.

- It fixes a pseudo-random `randomOpcode`. While `opcode == randomOpcode` is satisfiable, the state
  continues: the contract has not yet constrained the opcode.
- When it becomes unsatisfiable (or UNKNOWN), `listPossibleOpcodes` enumerates up to 10 models of the
  opcode, records them and stops the state.
- At the end, states still compatible with `randomOpcode` contribute nothing specific: they are
  fallback paths that accept any opcode.
- If the output misses an opcode you see in the source, first check that the BoC matches the source
  revision, then whether the constant is a nested payload tag rather than a top-level opcode
  (compare as a 32-bit value).
