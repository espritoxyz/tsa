# Evaluating the quality of an analysis run

A run is good when it explored the behaviour that matters for the task, reported only real executions,
and did so within the resource budget. No single number shows this. Go through the criteria below
and note every red flag, then use [diagnosing.md](diagnosing.md) to find the cause.

Start from the outcome of the run; it decides where the effort goes:

- **Something was found** (the SARIF report has results relevant to the task). The focus is on
  **interpreting the results**: each reported execution is a candidate proof of a bug and has to be
  understood and confirmed before it is reported. Quality metrics are secondary here: a confirmed execution
  is a valid finding even if the run was otherwise poor.
- **Nothing was found** (no results, or none relevant). The focus is on **evaluating the quality of the
  analysis**: an empty report means something only if the run explored the behaviour that matters.

| Section | Something found | Nothing found |
|---|---|---|
| [1. Results](#1-results-sarif) | List the results to interpret; check that each expected scenario is covered | Check that nothing expected is missing |
| [2. Solver health](#2-solver-health) | Only for expected behaviour that was not found | Main check |
| [3. TL-B health](#3-tl-b-health) | Only for expected behaviour that was not found | Main check |
| [4. Coverage](#4-coverage) | Only for expected behaviour that was not found | Main check |
| [5. Exploration completeness](#5-exploration-completeness) | Only for expected behaviour that was not found | Main check |
| [6. Resources](#6-resources) | Only if the run was killed or results were lost | Main check |
| [7. Interpreting a found execution](#7-interpreting-a-found-execution) | **Main work** | Not applicable |

A run often has both: some properties fired and others did not. Then interpret the results that were found
(section 7) and evaluate the quality for the properties that were not (sections 1–6).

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
  `-Dlogback.configurationFile` (see [running-analysis.md](running-analysis.md)).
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
- With debug logs: a message ID that was executed (`SENDRAWMSG with id`) but is absent from all results
  (see [problems/missing-messages.md](problems/missing-messages.md)).
- Many results are prefixes of one another: early checker executions without the later sends. This is normal
  in small numbers; if only prefixes exist, the later part of the path was not reached.
- Empty `msgIds` everywhere although the contract sends messages. `msgIds` records the messages dispatched by a
  successful action phase, so it is empty when the action phase is skipped (`--disable-out-message-analysis`)
  or fails. See [problems/missing-messages.md](problems/missing-messages.md).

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
  bit-vector solver. See [problems/int-blasting.md](problems/int-blasting.md).

## 3. TL-B health

What to look at: loads that TL-B memory could not serve and that were read as raw bits.

How to measure:

```bash
grep -o 'Fallback to raw [a-z -]*' LOG | sort | uniq -c   # int load, coins read, bit array load, address load, ...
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

- `--covered-instructions-list <file>` writes the covered instructions (`<cellHash> <offset>`) of the reported
  tests. It is empty with `--short-resolve`.
- The `opcodes` command ([running-analysis.md](running-analysis.md#opcodes-command)) lists the top-level
  opcodes of a contract; compare them with the opcodes reached.
- Exit codes found (section 1) and message-ID sets per branch.

Red flags:

- Instructions of a handler that should be reachable are not covered.
- An opcode from the source is not reached at all.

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
(debug log, see [debugging-tools.md](debugging-tools.md)).

Red flags:

- `Stop reasons` present: the path selector was not empty, the run was cut by the timeout (or another strategy).
  Check which branches were still alive.
- No meaningful path got past a loop or a recursion the property depends on. Drops by the iteration limit and
  by the recursion depth themselves are normal (`--iteration-limit`, `--max-recursion-depth`, both default 2);
  see [problems/loop-and-recursion-limits.md](problems/loop-and-recursion-limits.md).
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
- See [problems/native-memory-oom.md](problems/native-memory-oom.md).

## 7. Interpreting a found execution

A SARIF result is one concrete execution that ended with a failure: successful executions are not reported.
The values in it come from a solver model of the path: every value the path constrains is what the path needs,
every other value is arbitrary. The goal is to decide whether the execution is a real, reachable scenario
(then it is a proof of the bug) or an artifact of an under-constrained setup or of a TSA defect.

### What the result contains

The fields of a SARIF result and the layout of the exported inputs (`-e <dir>`) are described in
[running-analysis.md](running-analysis.md#outputs). For interpretation:

- Run with `-e`: `execution_<i>/c4_<id>/` is the only full record of the initial state of the analyzed contracts,
  and `execution_<i>` matches the `i`-th SARIF result.
- In checker commands `usedParameters` and `rootContractInitialC4` describe the checker, not the analyzed contracts.
  The messages to the analyzed contracts are in `additionalInputs` (and `msgBody_<input_id>/`).
- `cell-types.yaml` lists only the fields the contract read. Bits that no load touched are arbitrary model values
  and do not matter for the path, except in a cell whose hash or equality with another cell is checked:
  then all bits matter.

### Steps

1. **Classify the failure.** Who ended the execution and with what:
   - the checker's `throw` = the property the checker encodes is violated (if the checker uses `throw` for that);
   - an exit code of an analyzed contract = an ordinary contract exception. Without `--continue-on-contract-exception`
     it ends the whole execution (see [running-analysis.md](running-analysis.md)), so it is not a property violation
     by itself;
   - soft failures and structural (TL-B) errors are TSA-level outcomes, not TVM exceptions.

   Use `events` (the last `contractId` and its phase summaries) and `position.cellHashHex` (which code cell) to tell them apart.
2. **Reconstruct the scenario.** From `events`, `additionalInputs` and `msgIds`: which messages the checker sent,
   which contract handled each one, what it sent next, where it failed. Map every step to the source:
   opcode, sender checks, branches taken.
3. **Check that every input can occur on the real network.** This is where most false positives come from:
   - Initial c4 of analyzed contracts: unless given with `-d` or constrained by the checker, it is arbitrary, and the
     model may pick a state the contract can never reach (inconsistent totals, an owner field that is not a valid
     address, a flag combination no handler sets). Check `c4_<id>/cell-types.yaml` against the invariants of the
     contract.
   - Sender (`srcAddress`): the network sets it. A path that needs the sender to be the owner, the master contract or
     another privileged address is not an attack by an outsider.
   - `bounced = true` cannot be forged by a sender; a result that needs it is relevant only as a real bounce
     (see `--analyze-bounced-messages` in [running-analysis.md](running-analysis.md)).
   - Message value, balances, time (`createdAt`, `eventTime`), fees: plausible for the scenario?
   - Body layout: a body the real sender (another contract of the system, a wallet) never produces makes the
     finding relevant only if an arbitrary sender is allowed.
4. **Reproduce concretely.** A model can disagree with real TVM if TSA has a semantic bug. Run the scenario on a
   concrete emulator: build the messages and the state from the `cell.boc` files and run them in `@ton/sandbox`
   (the same emulator `TvmTestExecutor.executeGeneratedTests` uses in tests), or re-run TSA with the initial data
   pinned (`-d execution_<i>/c4_<id>/cell.boc`) and check the result persists. To re-explore just this path,
   use `--save-trace-path`/`--follow-trace` ([running-analysis.md](running-analysis.md)).
5. **Conclude.** One of:
   - a real bug: the scenario is reachable and reproduces concretely;
   - the checker is too weak: the finding needs an input the checker does not constrain; strengthen the checker
     (`tsa_assert`, pinned data) and re-run, the bug may still exist on realistic inputs;
   - an unreachable initial state: constrain c4 or pass real data, and re-run;
   - a TSA defect: the concrete run differs from the reported one (or `Resolving contradicting state!` appears);
     treat it as an engine bug ([implementing-features.md](implementing-features.md) for semantics fixes).

When reporting a real finding, give the scenario in source terms, the concrete inputs (the exported cells and
the SARIF message fields) and how it was reproduced.
