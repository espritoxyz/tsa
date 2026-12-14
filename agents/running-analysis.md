# Running an analysis with the CLI

Build the jar first (`./gradlew :tsa-cli:shadowJar`, see [development.md](development.md)) and run
`java -jar tsa-cli/build/libs/tsa-cli.jar <command> [options]`. `<command> --help` lists every option.
Commands are defined in `tsa-cli/src/main/kotlin/org/ton/commands/`, options in
`tsa-cli/src/main/kotlin/org/ton/options/`.

## Commands

In practice only three commands are used:

| Command | Use it for |
|---|---|
| `custom-checker --checker <checker.fc> -c <type> <path> ...` | Checking a property with a checker contract written in FunC; analyzed contracts given as `-c func\|fift\|boc\|tact ...`. |
| `custom-checker-compiled --checker <checker.boc> -c <contract.boc> ...` | Same with a precompiled BoC checker and BoC contracts. |
| `opcodes -i <file.boc> -o <out.txt> [-t <sec>] [-v]` | Listing the top-level opcodes a contract accepts, to choose `--opcode` values and check coverage (see [below](#opcodes-command)). |

Checker commands:

- The checker is contract 0 and starts at `recv_internal`; it sends inputs to the analyzed contracts and
  asserts properties (`docs/modes/custom-checkers/`). Checker API (`tsa_*` functions, `on_out_message`,
  assumption scope): `docs/reference/checker-functions.md`.
- `-c` is repeated for each analyzed contract. `-d/-b/-a` set data (`.boc`), balance and address per analyzed
  contract in `-c` order (`-` = unconstrained). `--checker-data` sets the checker's own c4.
- `--opcode <n>` (repeatable) divides analysis time between the given opcodes of input 0.
- `-s <scheme.json>` adds an inter-contract communication scheme (`docs/reference/inter-contract.md`).
- `--disable-out-message-analysis` skips the action phase (incompatible with `-s`); `on_out_message` is not called.
- `-e <dir>` exports the concrete inputs of each result as cells ([Exported inputs](#exported-inputs)).
  Always pass it when the results will be examined: it is the only full record of the initial state of the
  analyzed contracts. `-v` turns on debug logs.
- `--fift-std <dir>` (FunC checker only) must point to a directory with `Asm.fif` and `Fift.fif`
  (the repo has one in `tsa-test/src/test/resources/fiftstdlib`).
- Stopping strategies: `docs/reference/stopping.md`.

### `opcodes` command

`TvmOpcodeExtractor` (`tsa-core/src/main/kotlin/org/usvm/machine/TvmOpcodeExtractor.kt`) explores
`recv_internal` with BFS (`BFS_BASED`, failures excluded) and reads the first 32 bits of the body.

- It fixes a pseudo-random `randomOpcode`. While `opcode == randomOpcode` is satisfiable, the state
  continues: the contract has not yet constrained the opcode.
- When it becomes unsatisfiable (or UNKNOWN), `listPossibleOpcodes` enumerates up to 10 models of the
  opcode, records them and stops the state (debug log: `Opcode extraction: state <id>, opcodes ...`).
  A state with more than 10 possible opcodes is dropped
  (`Opcode extraction: enumeration limit is exhausted, killing the state`).
- At the end, states still compatible with `randomOpcode` contribute nothing specific: they are
  fallback paths that accept any opcode.
- If the output misses an opcode you see in the source, first check that the BoC matches the source
  revision, then whether the constant is a nested payload tag rather than a top-level opcode
  (compare as a 32-bit value).

Legacy commands, not used in current work: `func`, `fift`, `boc`, `tact` (error detection without a checker),
`inter-contract` (scheme-driven analysis without a checker), `test-gen`. Use them only when asked;
`<command> --help` describes them.

## Analysis options → `TvmOptions`

The mapping is in `createTvmOptions` (`tsa-cli/src/main/kotlin/org/ton/common/AnalysisUtils.kt`).
`TvmOptions` is in `tsa-core/src/main/kotlin/org/usvm/machine/TvmOptions.kt`.

### Basic options

These describe the task itself. Set them as the task requires.

| CLI option | `TvmOptions` | Notes |
|---|---|---|
| `--timeout <s>` | `timeout` | Default: no timeout. |
| `--stop-when-exit-codes-found <code>` | `ExploreExitCodesStopStrategy` + `interestingExitCodes` | Stops when all codes are found and drops states with other exit codes in postprocessing. |
| `--continue-on-contract-exception` | `stopOnFirstError = false` | Changes the semantics of the whole run; see below. |
| `--analyze-bounced-messages` | `analyzeBouncedMessaged` | Input messages may be bounced; see below. |
| `--add-timeout-if-not-satiated` | `addTimeoutIfNotSatiated` | Extends the timeout while uncovered instructions remain. Needs `--timeout`; incompatible with `--opcode`. |
| `--iteration-limit <n>` / `--no-iteration-limit` | `loopIterationLimit` | Default 2. Counts only loop iterations where the state forked. See [problems/loop-and-recursion-limits.md](problems/loop-and-recursion-limits.md). |
| `--max-recursion-depth <n>` / `--no-recursion-depth-limit` | `maxRecursionDepth` | Default 2. See [problems/loop-and-recursion-limits.md](problems/loop-and-recursion-limits.md). |

### `--continue-on-contract-exception`

Decides what happens when the compute phase of an **analyzed** contract (not the checker) ends with a TVM exception.
The logic is in `TvmArtificialInstInterpreter` (`chooseFailure`, `visitOnComputeExitPhase`, `addBounceMessageIfNeeded`).

Default (`stopOnFirstError = true`):

- The first exception in any analyzed contract ends the whole execution. The state terminates with that
  exception as its result and is reported in SARIF with the contract's exit code.
- Nothing after the transaction happens: no bounce message to the sender, no further messages from the queue,
  and the checker does not get control back, so its later assertions never run on this path.
- `on_compute_phase_exit` (method id 69471 in `TsaCheckerFunctions.kt`) is called only for successful compute phases.

With `--continue-on-contract-exception` (`stopOnFirstError = false`):

- The exception ends only the current transaction, as in TON. The state stays non-exceptional,
  a bounce is sent back to the sender if the incoming message was bounceable, the message queue continues,
  and the checker gets control back.
- `on_compute_phase_exit` is called for failed compute phases as well.
- An exception in the checker itself still ends the execution.
- The final result of a state is the result of the last executed contract, so an exception in the middle
  of a chain is not visible in the result; the checker has to observe it (handlers) and assert on it.

Pitfalls:

- Without the flag, SARIF results with exit codes of analyzed contracts are ordinary contract exceptions,
  not property violations. Distinguish them from checker exits before reporting a finding.
- Without the flag, any property that involves what happens after a failure (bounce handling, refunds,
  a later message in a multi-contract scenario) is unreachable: those paths are cut at the exception.
  Use the flag for inter-contract and multi-step checkers.
- Inside an assumption scope (`tsa_forbid_failures`) exceptional paths are dropped at the throw in both modes.

### `--analyze-bounced-messages`

Controls the `bounced` flag of **input** internal messages: the initial message and the messages the checker
sends with `tsa_call` (`RecvInternalInput`). It does not affect bounces produced inside the analysis by failed
contracts; those depend on `--continue-on-contract-exception`.

- Default: the flag is concrete 0. Code under `if (flags & 1)` (bounce handlers) is never reached from inputs.
- With the flag: the bounced bit is symbolic, and a bounced input gets a body `0xffffffff` + up to 256 symbolic bits.
  Bounce handlers become reachable, and every path also exists in a bounced variant.
- Pitfall: with the flag, constrain the bounced bit in the checker where a bounced input is not intended
  (`tsa_assert_not(flags & 1)` on `in_msg_full`, as in `docs/modes/custom-checkers/inter-contract-communication-checker.md`);
  otherwise results can come from inputs that are bounced messages, which the sender could not forge.

### Tuning options

Keep the defaults. Change these only when the evaluation of a run
([evaluating-quality.md](evaluating-quality.md)) found a concrete defect that the option addresses,
or when the user asks. Do not read the linked `problems/` files unless such a defect is in front of you.

| CLI option | `TvmOptions` | Notes |
|---|---|---|
| `--solver-timeout <s>` | `solverTimeout` | Default 1 s. Do not raise it to hide UNKNOWN; see [problems/solver-unknown.md](problems/solver-unknown.md). |
| `--no-int-blasting` | `useIntBlasting = false` | Int-blasting is on by default. See [problems/int-blasting.md](problems/int-blasting.md). |
| `--group-states-by-out-messages` | `groupByOutOpcodes` | Groups states by the identifiers of sent messages (`TvmOutOpcodePathSelector`). |
| `--strict-dfs-path-selector` | `pathSelectionStrategy = DFS_STRICT` | Default is `DFS_BASED` (seed-based, not plain DFS). See [problems/path-selection-and-stopping.md](problems/path-selection-and-stopping.md). |
| `--analyze-low-priority-states` | `ignoreLowPriorityStates = false` | By default states with `SemanticPriority.LOW` (e.g. `addr_none` branches of address loads) are dropped. |
| `--short-resolve` | `shortResolve` | Faster; tests lack input, coverage and events. |
| `--covered-instructions-list <file>` | — | Writes covered instructions (hash+offset) of the reported tests. Empty with `--short-resolve`. |
| `--save-trace-path <file> --save-trace-exit-code <c>` / `--follow-trace <file>` | `followTrace` | Save the trace of one test, then re-explore only that trace. Useful to reproduce one path cheaply. |

### Legacy options

Not used in current work; neither basic nor tuning.

- `-t <tlb.json>`: TL-B scheme of the inputs. Inside the engine TL-B is used as an optimization of cell memory
  (see [problems/tlb-raw-fallback.md](problems/tlb-raw-fallback.md)), not as a way to specify the input format.
- `--no-tlb-checks`: turns off TL-B parsing checks, i.e. reporting reads that contradict the TL-B scheme as
  `TvmStructuralError` (a soft failure, not a TVM exception). Checker commands always run with these checks off anyway.

## Internal engine errors

The CLI always runs with `TvmOptions.quietMode = true` (not a CLI option). In this mode an internal TSA error —
a Kotlin exception thrown by the engine while interpreting an instruction or resolving a test — kills only that
state instead of the whole analysis. This is not about TVM exceptions of the contract (`THROW`, cell underflow, ...):
those are normal execution results. Internal errors are logged (`Exception is thrown during ...`);
always look for them in the log, as each one is a lost state and a TSA bug.

## Outputs

- SARIF goes to `-o <file>` or stdout. Successful executions are not reported.
  `--no-user-errors` / `--no-soft-failures` filter more.
- Per result (`tsa-sarif/src/main/kotlin/org/ton/sarif/SarifReport.kt`):
  - `ruleId`, `message.text` (the `TvmFailure` with exit code, type and phase);
  - `locations[].logicalLocations[].properties.position` (`cellHashHex`, `offset`) and `inst`;
  - `properties.additionalInputs`: the messages the checker sent (`tsa_send_internal_message` /
    `tsa_send_external_message`), keyed by `input_id`: `msgBody`, `srcAddress`, `msgValue`, `bounce`, `bounced`,
    `fwdFee`, `createdLt`, `createdAt`;
  - `properties.events`: the message-driven executions in order (`contractId`, `incomingMessage`, `eventTime`,
    `gasUsage`, `computeFee`, `computePhaseResultSummary`, `actionPhaseResultSummary`);
  - `properties.fetchedValues` (values captured with `tsa_fetch_value`), `initialBalance` per contract;
  - `properties.usedParameters` and `rootContractInitialC4`: the input and c4 of the root contract. In checker
    commands the root is the checker, so these describe the checker, not the analyzed contracts;
  - `properties.msgIds`: map from the integer message ID to its `MsgIdentifier` (call stack + counter)
    for the messages sent on this path;
  - `properties.authAnalysis`.
- `runs[0].properties.coverage`: transitive coverage per method (legacy error-detection commands only).
- `opcodes` writes one opcode per line to `-o`.

### Exported inputs

`-e <dir>` (`--exported-inputs`, checker commands only) writes the concrete inputs of every reported execution as
cells that can be loaded into an emulator, decoded or passed back to TSA. Written by
`AbstractCheckerAnalysis.dumpExportedInputs` (`tsa-cli/src/main/kotlin/org/ton/commands/`).

- The directory is **wiped** first, then filled with `execution_<i>/`, where `i` is the index of the result in
  `runs[0].results` of the SARIF report from the same run.
- Nothing is exported with `--short-resolve` (its results carry no inputs).
- Contract ids: the checker is 0, analyzed contracts are 1, 2, ... in `-c` order.

Contents of `execution_<i>/`:

| Folder | What it is |
|---|---|
| `c4_<contractId>/` | The initial persistent data (c4) of each analyzed contract; the checker is excluded. Unless the data was given with `-d`, this is the state the solver chose for this execution. It is not in SARIF in this form: export it whenever results are examined. |
| `msgBody_<inputId>/` | The body of the message the checker sent with that `input_id`, from its current data position. The other message fields (sender, value, flags, time) are in SARIF `additionalInputs`. |
| `fetched_<valueId>/` | Cells and slices captured with `tsa_fetch_value(value, value_id)` (slices only when read from position 0). Integers and other values are only in SARIF `fetchedValues`. |

Every folder holds the same cell in several forms:

- `cell.boc` (bag of cells), `boc-hex.txt`, `box-base64.txt` (base64; the file name has this typo);
- `cell-text.txt`: bits and refs as text;
- `cell-types.yaml` (`tsa-core/.../test/resolver/PrettyCell.kt`): the cell as the contract read it, the fields
  in the order of their offsets with lengths (`int`, `uint`, `address`, `coins`, `bits`), and refs recursively.
  A dictionary is shown only as `DictCell`; its content is in the BoC. Bits that no load touched are not
  listed: they are model values that the path did not constrain (often zeros).

Not exported: contract addresses and c7. If a result depends on them, pin them (`-a`) or capture them with
`tsa_fetch_value`.

Typical uses: decode the state and messages of a finding with `cell-types.yaml`; reproduce it in
`@ton/sandbox` from the `cell.boc` files; re-run TSA with the found state pinned (`-d execution_<i>/c4_<id>/cell.boc`).
How to interpret a result: [evaluating-quality.md](evaluating-quality.md#7-interpreting-a-found-execution).

## Logs

- Logging is logback; the bundled config is `tsa-cli/src/main/resources/logback.xml`
  (root level `info`, stdout, pattern `HH:mm:ss.SSS |L| <logger> - <msg>`).
- `-v/--verbose` (checker commands and `opcodes`) sets the root level to `debug`.
- For any command, without rebuilding, pass your own config:
  `java -Dlogback.configurationFile=/path/to/logback.xml -jar tsa-cli.jar ...`.
  Raise only the loggers you need, for example:

  ```xml
  <configuration>
    <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
      <encoder><pattern>%d{HH:mm:ss.SSS} |%.-1level| %replace(%c{0}){'(\$Companion)?\$logger\$1',''} - %msg%n</pattern></encoder>
    </appender>
    <logger name="org.usvm.MachineKt" level="debug"/>               <!-- Started/Finished, Stop reasons, Drop state -->
    <logger name="org.usvm.machine.TvmComponents" level="debug"/>   <!-- Forked with status -->
    <logger name="org.usvm.machine.interpreter.TvmPostProcessor" level="debug"/>
    <root level="info"><appender-ref ref="STDOUT"/></root>
  </configuration>
  ```

  Logger names are class names such as `org.usvm.machine.TvmComponents$Companion$logger$1`;
  logback treats `.` and `$` as separators, so a class or package prefix works
  (`org.usvm.machine` enables the whole engine).
- The `StateHistoryGraph` dump and the per-instruction profile are attached only when
  `org.usvm.machine.TvmMachine` is at debug level; the graph is printed through `org.usvm.MachineKt`.
  Enable both (root debug does).
  Full debug logs of long runs are huge; redirect stdout to a file and read it as described in
  [debugging-tools.md](debugging-tools.md).
- Next step after a run: [evaluating-quality.md](evaluating-quality.md).
