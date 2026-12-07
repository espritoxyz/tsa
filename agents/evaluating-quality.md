# Evaluating the quality of an analysis run

A run is good when it explored the behaviour that matters for the task, reported only real executions,
and did so within the resource budget. No single number shows this. Go through the criteria below
and note every red flag, then use `agents/diagnosing.md` to find the cause.

Two ground rules:

- **Expected behaviour comes from the contract source or from the user**, never from the TSA output.
  Before judging coverage, write down what should be reachable: the opcodes the contract handles,
  the exit codes it can throw, the messages it sends on each branch, the checker properties that should fire.
- **A clean log does not prove completeness.** No UNKNOWN and no fallbacks only means no visible trouble.
  States can be silently dropped (low priority, recursion depth) or left unexplored at the timeout.

## Before measuring

- Most signals below are debug-level log lines. The checker commands (`custom-checker`, `custom-checker-compiled`)
  and `opcodes` accept `-v`/`--verbose`, which sets the log level to debug.
  Other commands log at info level (`tsa-cli/src/main/resources/logback.xml`); for them pass a custom config with
  `-Dlogback.configurationFile` (see `agents/running-analysis.md`).
- Logs go to stdout. Without `-o`/`--output` the SARIF report is printed to stdout as well — always use `-o`.
- Debug logs contain lines several megabytes long (cell dumps, the `TvmMachine.analyze(...)` call).
  Count with `grep -c`, `grep -o ... | sort | uniq -c` or stream with `awk`.
  Do not slice by line numbers (`sed -n`, `head`, `grep -n`): the numbers stop matching what you see.
- Make sure the run used a jar built from the code you are evaluating (`./gradlew :tsa-cli:shadowJar`).

Below `LOG` is the captured stdout of a debug run and `SARIF` is the report.

## 1. Results (SARIF)

What to look at:

- `runs[0].results`: one entry per reported execution. `ruleId` is the error kind
  (`user-defined-error` for `throw`, `integer-overflow`, `cell-overflow`, ...), `message.text` contains the exit code.
- `properties.msgIds` of each result: message identifiers of the sends on that execution.
- `properties.usedParameters`, `rootContractInitialC4`, `additionalInputs`: the concrete inputs.

How to measure:

```bash
jq '.runs[0].results | length' SARIF
jq -r '.runs[0].results[].message.text' SARIF | sort | uniq -c
jq -c '.runs[0].results[].properties.msgIds' SARIF | sort | uniq -c
```

Red flags:

- An exit code or checker property that the source can produce is missing.
- A message-ID set expected for some branch never appears (compare per branch, not only the total count).
- Many results are prefixes of one another: early checker executions without the later sends. This is normal
  in small numbers; if only prefixes exist, the later part of the path was not reached.
- Empty `msgIds` everywhere although the contract sends messages. `msgIds` is filled only when the checker's
  `on_out_message` is called in the action phase, so it is always empty with `--disable-out-message-analysis`
  or without an `on_out_message` handler (see `agents/problems/missing-messages.md`).

## 2. Solver health

What to look at: solver checks that ended with UNKNOWN (usually a timeout, `--solver-timeout`, default 1 s).

How to measure:

```bash
grep -c 'Forked with status: UNKNOWN' LOG
grep -c 'Forked with assumptions with status: UNKNOWN' LOG
grep -c 'UNKNOWN result, retrying with random_seed' LOG   # int-blasting (Z3) path retried
```

To find where they happen, print the instruction that preceded each UNKNOWN with `awk`
(keep the last line that mentions an instruction, print it on UNKNOWN) and count per instruction.

Red flags:

- Any UNKNOWN on a path that matters. An UNKNOWN fork drops the branch; an UNKNOWN in postprocessing drops the state.
- UNKNOWNs concentrated on one instruction kind (`MULDIV*`, `DIV*`, loads of variable-length fields):
  usually a query that is not int-blasted or that TL-B left as raw bit arithmetic.
- No `retrying with random_seed` lines at all while there are UNKNOWNs and int-blasting is on: the queries go to the
  bit-vector solver. See `agents/problems/int-blasting.md`.

## 3. TL-B health

What to look at: loads that TL-B memory could not serve and that were read as raw bits.

How to measure:

```bash
grep -c 'Fallback to raw int load' LOG
grep -c 'Fallback to raw coins read' LOG
```

In tests, `TvmTestDebugInfo.tlbMemoryMisses` counts misses per test when `TvmOptions.collectTlbMemoryStats = true`
(see `TlbExampleTest`).

Red flags:

- Any fallback on input data with a known TL-B scheme.
- Fallbacks that start right after the first UNKNOWN: the fallback may be a consequence of the solver giving up,
  not the cause.
- The log line is printed only when the loaded value is not concrete; a missing line does not prove TL-B worked.

## 4. Coverage

What to look at:

- Error-detection commands (`func`, `fift`, `boc`, `tact`) log `Coverage: ..., transitive coverage: ..., main method coverage: ...`
  per method and put the transitive coverage into the SARIF run property `coverage`.
- `--covered-instructions-list <file>` writes the covered instructions (`<cellHash> <offset>`) of the reported
  tests. It is empty with `--short-resolve`.
- The `opcodes` command lists the top-level opcodes of a contract; compare them with the opcodes reached.
- Exit codes found (section 1) and message-ID sets per branch.

Red flags:

- Instructions of a handler that should be reachable are not covered.
- An opcode from the source is not reached at all.
- Coverage counts only reported executions; successful executions are not reported by the error-detection modes,
  so low coverage there can be expected (review).

## 5. Exploration completeness

What to look at: why the run stopped and what was thrown away.

How to measure:

```bash
grep -o 'Stop reasons: .*' LOG                  # printed only if states remained when the run stopped
grep -o 'Finished (in [^)]*)' LOG
grep -o 'States: [0-9]*, exceptional: [0-9]*' LOG
grep -c 'iteration limit exceeded' LOG          # LoopLimiterPs: "Drop state <id> | iteration limit exceeded ..."
grep -c 'Maximum recursion depth of method' LOG
grep -c 'Exception is thrown during the interpretation' LOG
grep -c 'Exception is thrown during the resolve of state' LOG
```

States that died in postprocessing and states alive at the stop are visible in the `StateHistoryGraph` dump
(debug log, see `agents/debugging-tools.md`).

Red flags:

- `Stop reasons` present: the path selector was not empty, the run was cut by the timeout (or another strategy).
  Check which branches were still alive.
- Drops by the iteration limit on loops the contract needs to traverse (`--iteration-limit`, default 2 forking iterations).
- Drops by the recursion depth (`--max-recursion-depth`).
- Low-priority states (for example `addr_none` from `LDMSGADDR`) are dropped silently by default;
  `--analyze-low-priority-states` explores them last. Nothing in the log shows the drop.
- Interpretation or resolve exceptions: the CLI runs in quiet mode, so a TSA bug kills the state instead of failing the run.
- Many `Dead` edges on `inst postprocess` or postprocessing messages such as `Cannot assert ... constraints`,
  `Changing state after solving constraints from hashEqualityTransformer`.

## 6. Resources

What to look at: wall time, peak RSS, solver hangs.

How to measure: run under `/usr/bin/time -v` (peak RSS = `Maximum resident set size`), or sample `VmRSS`
from `/proc/<pid>/status`. For native memory, start the JVM with `-XX:NativeMemoryTracking=summary` and use `jcmd`.
A hang shows as no new log lines for longer than the solver timeout; `jstack <pid>` shows where.

Red flags:

- RSS far above the Java heap (`-Xmx`): native memory of the solver, not Java objects.
- OOM kill or a kill by an external timeout: the SARIF report is written only at the end, so all results are lost.
- One solver check running much longer than `--solver-timeout`.
- See `agents/problems/native-memory-oom.md`.

## 7. Validity of results

What to look at: whether a reported execution can really happen.

How to check:

- Reproduce the reported inputs: `usedParameters`, `rootContractInitialC4`, `additionalInputs` from SARIF, or
  the files written by `-e`/`--exported-inputs` (checker commands; one folder per execution with c4 and message bodies).
- For FunC projects, `test-gen` generates tests for the sandbox that can be run to confirm the behaviour (requires node).
- Check the path against the source: the opcode, the sender, the checks passed on the way.

Red flags:

- An execution that violates a check in the source (signature, sender, balance), or uses an impossible input
  (wrong TL-B layout, address of the wrong length).
- `Resolving contradicting state!` errors or inputs that do not decode.
- A checker property fires only on inputs the checker did not constrain (the checker is too weak, not the contract).

## Recording the evaluation

For each run note: the command line and jar commit, stop reason, time, peak RSS, result counts by exit code,
message-ID sets, UNKNOWN and fallback counts, drops by kind, and which expected behaviours were and were not reached.
Compare runs only when they use the same options and the same contract revision.
