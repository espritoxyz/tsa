# Development: build, lint, test

## Environment

- JDK 17 (CI uses Temurin 17; bytecode target is 1.8).
- `func` and `fift` from a TON release must be in `PATH`. FunC tests compile contracts with them.
- `node`, `npm` and `yarn`. Some tests generate TypeScript tests and run them in the sandbox project
  `tsa-test/src/test/resources/sandbox` (`TvmTestExecutor` runs `yarn install` there).
- `tact` (`yarn global add @tact-lang/compiler`) for Tact tests and the `tact` CLI command.
- The CI image is `explyt/tsa-env` (see `.github/workflows/build-and-run-tests.yml` for the version).
  Use it when the local toolchain differs.

## Build

- CLI jar: `./gradlew :tsa-cli:shadowJar` → `tsa-cli/build/libs/tsa-cli.jar`.
- Quick compile check: `./gradlew :tsa-core:compileKotlin -q`.
- Warnings fail the build: Kotlin has `allWarningsAsErrors = true`, javac has `-Werror`
  (`buildSrc/src/main/kotlin/tsa.kotlin-conventions.gradle.kts`). Fix the warning; do not suppress it
  unless there is no other way.
- After changing engine code, rebuild the jar before any CLI run. A stale jar silently runs old code.

## Lint and format

- `./gradlew formatAndLintAll` (kotlinter: `formatKotlin` + `lintKotlin`) before every commit.
- CI runs `./gradlew clean lintKotlin`, then `./gradlew clean build` with `TSA_RUN_HARD_TESTS=1`.
- Some lint errors are not auto-fixed (long lines, wildcard imports); fix them by hand.

## Tests

- Quick suite: `./gradlew test` (about 10 minutes).
- Hard tests are annotated
  `@EnabledIfEnvironmentVariable(named = RUN_HARD_TESTS_VAR, matches = RUN_HARD_TESTS_REGEX)`
  (`tsa-core/src/main/kotlin/org/ton/CommonTestUtils.kt`). The full suite with hard tests
  (`TSA_RUN_HARD_TESTS=1 ./gradlew test`) takes several hours: do not run it locally, CI runs it.
  Locally run the tests of the changed area and the specific tests that failed on CI
  (with `TSA_RUN_HARD_TESTS=1` if they are hard tests).
- One class or method:
  - `./gradlew :tsa-test:test --tests "org.ton.examples.hash.HashEqualityTest" -q`
  - `./gradlew :tsa-test:test --tests "org.ton.examples.hash.HashEqualityTest.testHashEquality"`
  - `./gradlew :tsa-core:test --tests "org.usvm.machine.state.TvmConfigBocTest"`
- Test heap: 4 GB (`maxHeapSize` in the conventions plugin and in `tsa-test/build.gradle.kts`).
  Kotlin daemon: `-Xmx2048m` (`gradle.properties`).
- `tsa-test` prints only `STARTED/PASSED/FAILED/SKIPPED` events to the console. Test stdout, including engine logs
  (`tsa-test/src/test/resources/logback.xml`, level `info`), is not shown there: the `events = setOf(...)` assignment
  in `tsa-test/build.gradle.kts` overrides the stream events enabled by `showStandardStreams = true`.
  Read the logs from `<system-out>` in `tsa-test/build/test-results/test/TEST-<class>.xml`, or run Gradle with `-i`.

### Gotchas

- Never run two `:tsa-test:test` invocations at the same time, and do not delete
  `tsa-test/build/test-results` during a run. Gradle then reports
  `Could not write XML test results` and `BUILD FAILED` even though all tests passed.
  If this happens, read the result from the console lines `<Class> > <test> PASSED/FAILED`.
- If `tsa-test` fails before running tests on a symlink under
  `tsa-test/build/resources/test/sandbox/node_modules`, find and delete broken links there
  (`find tsa-test/build/resources/test/sandbox -xtype l`) or delete that directory and rerun.
- Analysis tests are time-bounded. A test that passes locally but is close to its timeout will be flaky
  in CI; prefer a smaller contract to a bigger timeout.

## Adding a regression test for an engine fix

Every engine fix gets a test that fails before the fix. For new features and TVM semantics follow
[implementing-features.md](implementing-features.md) (comparison with concrete TVM is mandatory).

- Integration tests: `tsa-test/src/test/kotlin/org/ton/examples/<topic>/`, contracts in
  `tsa-test/src/test/resources/<topic>/` (topics: `cell`, `tlb`, `hash`, `checkers`, `intercontract`,
  `types`, `loops`, `dict`, `messages`, `fees`, ...). Write the smallest FunC/Fift contract that
  reproduces the problem; put the condition under test behind distinct `throw(<code>)` exit codes.
- Helpers live in `tsa-test/src/main/kotlin/org/ton/test/utils/TestUtils.kt`:
  - `extractResource`, `funcCompileAndAnalyzeAllMethods`, `funcCompileAndAnalyzeSpecificMethod`,
    `compileAndAnalyzeFift`, `analyzeFuncIntercontract`;
  - checker setups: `extractCheckerContractFromResource`, `extractFuncContractFromResource`,
    `extractCommunicationSchemeFromResource` + `analyzeInterContract` (see `checkers/BounceCheckerTest.kt`);
  - assertions: `propertiesFound`, `assertPropertiesFound`, `assertInvariantsHold`,
    `assertInvariantHoldsOrEmpty`, `hasExitCode`, `doesNotEndWithExitCode`;
  - `testOptionsToAnalyzeSpecificMethod` for single-method runs.
- Typical patterns:
  - "branch is reachable": `propertiesFound(tests, listOf({ (it.result as? TvmTestFailure)?.exitCode == 111 }))`
    (`hash/HashEqualityTest.kt`);
  - "TL-B memory is not lost": run with `collectTlbMemoryStats = true` and check
    `TvmSymbolicTestFull.debugInfo.tlbMemoryMisses == 0` (`tlb/TlbExampleTest.kt`);
  - symbolic vs concrete agreement: `compareSymbolicAndConcreteResults*`.
- Unit tests of `tsa-core` (solver encodings, simplifications) go to `tsa-core/src/test/kotlin/`.
  Check an expression rewrite by asking a solver that `simplified != reference` is UNSAT.
- Hard (slow) tests get the `RUN_HARD_TESTS_VAR` annotation above.

## API traps

- `TvmSymbolicTest` is a sealed interface with `TvmSymbolicTestFull` and `TvmSymbolicTestShort`
  (`tsa-core/src/main/kotlin/org/usvm/test/resolver/TvmTestResolver.kt`). With
  `TvmOptions.shortResolve = true` (CLI `--short-resolve`) the resolver returns only `Short` tests.
  Consumers that call `filterIsInstance<TvmSymbolicTestFull>()` (SARIF details, test helpers such as
  `propertiesFound`, test generation) then silently see an empty list. Do not enable `shortResolve`
  in tests that assert on full data.
- Logging: classes use `object : KLogging() {}.logger` inside a companion; the logger name is the
  class name. Use `logger.debug { ... }` with a lambda for expensive messages.

## Docs

- User docs: `docs/` (checker functions, modes, stopping strategies). Update them when user-visible
  behavior changes, and update the matching `agents/` file when engine knowledge changes.
