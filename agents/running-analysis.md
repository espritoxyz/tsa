# Running an analysis with the CLI

Build the jar first (`./gradlew :tsa-cli:shadowJar`, see [development.md](development.md)) and run
`java -jar tsa-cli/build/libs/tsa-cli.jar <command> [options]`. `<command> --help` lists every option.
Commands are defined in `tsa-cli/src/main/kotlin/org/ton/commands/`, options in
`tsa-cli/src/main/kotlin/org/ton/options/`.

## Commands

| Command | Use it for |
|---|---|
| `func -i <file.fc> --fift-std <dir>` | Error detection in FunC sources (compiled with `func`/`fift`). |
| `fift -i <file.fif> --fift-std <dir>` | Error detection in Fift assembler. |
| `boc -i <file.boc>` | Error detection in compiled code. |
| `tact` | Error detection in a Tact project (needs `tact`). |
| `custom-checker --checker <checker.fc> -c <type> <path> ...` | Checking a property with a checker contract written in FunC (see `docs/modes/custom-checkers/`). |
| `custom-checker-compiled --checker <checker.boc> -c <contract.boc> ...` | Same with precompiled BoC checker and contracts. |
| `inter-contract -c ... -s <scheme.json> -r <root> -m <method>` | Inter-contract analysis driven by a communication scheme, no checker. |
| `opcodes -i <file.boc> -o <out.txt> [-t <sec>]` | Listing the top-level opcodes a contract accepts (see [debugging-tools.md](debugging-tools.md)). |
| `test-gen -p <sandbox project> -c ...` | Generating TypeScript sandbox tests. |

- `--fift-std` must point to a directory with `Asm.fif` and `Fift.fif`
  (the repo has one in `tsa-test/src/test/resources/fiftstdlib`).
- Error-detection commands analyze `recv_internal`/`recv_external` by default;
  `--method <id>` or `--analyze-all-methods` change the target.
- Checker commands: the checker is contract 0 and starts at `recv_internal`. `-d/-b/-a` set data,
  balance and address per analyzed contract in `-c` order (`-` = unconstrained). `--opcode` divides
  analysis time between the given opcodes of input 0. `-s` adds an inter-contract scheme.
  `--disable-out-message-analysis` skips the action phase (incompatible with `-s`).
- Checker API (`tsa_*` functions, `on_out_message`, assumption scope): `docs/reference/checker-functions.md`.
  Inter-contract schemes: `docs/reference/inter-contract.md`. Stopping: `docs/reference/stopping.md`.

## Analysis options → `TvmOptions`

The mapping is in `createTvmOptions` (`tsa-cli/src/main/kotlin/org/ton/common/AnalysisUtils.kt`).
`TvmOptions` is in `tsa-core/src/main/kotlin/org/usvm/machine/TvmOptions.kt`.

| CLI option | `TvmOptions` | Notes |
|---|---|---|
| `--timeout <s>` | `timeout` | Default: no timeout. |
| `--solver-timeout <s>` | `solverTimeout` | Default 1 s. Do not raise it to hide UNKNOWN; see [problems/solver-unknown.md](problems/solver-unknown.md). |
| `--iteration-limit <n>` / `--no-iteration-limit` | `loopIterationLimit` | Default 2. Counts only loop iterations where the state forked. See [problems/loop-limit-drops.md](problems/loop-limit-drops.md). |
| `--max-recursion-depth <n>` / `--no-recursion-depth-limit` | `maxRecursionDepth` | Default 2. |
| `--no-int-blasting` | `useIntBlasting = false` | Int-blasting is on by default. See [problems/int-blasting.md](problems/int-blasting.md). |
| `--add-timeout-if-not-satiated` | `addTimeoutIfNotSatiated` | Extends the timeout while uncovered instructions remain. Needs `--timeout`; incompatible with `--opcode`. |
| `--group-states-by-out-messages` | `groupByOutOpcodes` | Groups states by the identifiers of sent messages (`TvmOutOpcodePathSelector`). |
| `--strict-dfs-path-selector` | `pathSelectionStrategy = DFS_STRICT` | Default is `DFS_BASED` (seed-based, not plain DFS). See [problems/path-selection-and-stopping.md](problems/path-selection-and-stopping.md). |
| `--analyze-low-priority-states` | `ignoreLowPriorityStates = false` | By default states with `SemanticPriority.LOW` (e.g. `addr_none` branches of address loads) are dropped. |
| `--short-resolve` | `shortResolve` | Faster; tests lack input, coverage and events. |
| `--stop-when-exit-codes-found <code>` | `ExploreExitCodesStopStrategy` + `interestingExitCodes` | Stops when all codes are found and drops states with other exit codes in postprocessing. |
| `--continue-on-contract-exception` | `stopOnFirstError = false` | |
| `--analyze-bounced-messages` | `analyzeBouncedMessaged` | |
| `--covered-instructions-list <file>` | — | Writes covered instructions (hash+offset). |
| `--save-trace-path <file> --save-trace-exit-code <c>` / `--follow-trace <file>` | `followTrace` | Save the trace of one test, then re-explore only that trace. Useful to reproduce one path cheaply. |
| `--no-tlb-checks`, `-t <tlb.json>` | `turnOnTLBParsingChecks`, input TL-B | Checker commands always run with TL-B parsing checks off. |

The CLI always sets `quietMode = true`: an exception inside one step kills only that state instead of
the whole analysis. Exceptions are still logged, so look for them in the log.

## Outputs

- SARIF goes to `-o <file>` or stdout. Successful executions are not reported.
  `--no-user-errors` / `--no-soft-failures` filter more.
- Per result (`tsa-sarif/src/main/kotlin/org/ton/sarif/SarifReport.kt`):
  - `ruleId`, `message.text` (the `TvmFailure` with exit code, type and phase);
  - `locations[].logicalLocations[].properties.position` (`cellHashHex`, `offset`) and `inst`;
  - `properties.usedParameters` (the input message), `rootContractInitialC4`, `additionalInputs`,
    `fetchedValues`, `events`, `initialBalance`;
  - `properties.msgIds`: map from the integer message ID to its `MsgIdentifier` (call stack + counter)
    for the messages sent on this path;
  - `properties.authAnalysis`.
- `runs[0].properties.coverage`: transitive coverage per method.
- Checker commands with `-e <dir>` export concrete inputs per result:
  `<dir>/execution_<i>/{c4_<contract>,msgBody_<input>,fetched_<id>}/` with `cell.boc`, `boc-hex.txt`,
  `box-base64.txt`, `cell-text.txt`, `cell-types.yaml`. The directory is wiped first.
- `opcodes` writes one opcode per line to `-o`.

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
