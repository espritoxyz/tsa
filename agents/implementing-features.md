# Implementing a feature

Applies to any new engine behavior: a new TVM instruction or mode, a new part of the transaction model
(actions, fees, bounce), a new checker function, a fix of wrong semantics.

## Workflow

1. **Write a failing test first.** Add the smallest contract that exercises the feature and a test for it
   (layout and helpers: [development.md](development.md)). Run it on the current code and make sure it fails
   for the expected reason: an unsupported instruction (`TODO("Unknown stmt: ...")` in the interpreters),
   a wrong result, a missing branch. A test that already passes does not test the feature.
2. **Implement the feature.** Instructions are dispatched by category in `TvmInterpreter` to the
   category interpreters in `tsa-core/src/main/kotlin/org/usvm/machine/interpreter/`
   (`TvmCellInterpreter`, `TvmArithDivInterpreter`, `TvmDictOperationInterpreter`, ...).
   Instruction classes come from the `ton-disassembler` dependency (`Versions.tvmDisasm`);
   if the instruction class is missing there, it must be added in that repository first — tell the user.
3. **Run the test** and see it pass. Then run the neighbouring tests of the same topic
   and `./gradlew formatAndLintAll`.

Do not change a test to match the implementation. If the test expectation is wrong, prove it
with the concrete TVM (below) and say so explicitly.

## Mandatory: compare with concrete TVM

Every implemented TVM behavior needs a test that compares TSA with a concrete TVM emulation.
Symbolic-only assertions are not enough: they check TSA against the author's understanding of TVM,
not against TVM.

Available comparisons (helpers in `tsa-test/src/main/kotlin/org/ton/test/utils/`):

- **Fift `runvmx`** — `compareSymbolicAndConcreteFromResource(fiftPath, lastMethodIndex)`,
  `compareSymbolicAndConcreteResultsFift`, `compareSymbolicAndConcreteResultsFunc(funcPath, methods)`.
  TSA runs each method with concrete inputs (`testConcreteOptions`), the local `fift` binary runs the same
  code (`runFiftMethod`), and the exit codes and final stacks must match.
  Use it for instruction semantics: write one method per case in a Fift file
  (e.g. `tsa-test/src/test/resources/cell/cell-build/CellBuild.fif`, test `cell/CellBuildTest.kt`)
  and cover edge cases: zero, negative, maximal values, overflows, underflows, every exception the instruction can throw.
- **Generated sandbox tests** — `TvmTestExecutor.executeGeneratedTests(tests, sourcePath, ContractType.Func)`.
  It renders the symbolic tests as TypeScript tests for `@ton/sandbox` (emulator of the real TVM and transaction)
  and runs them in `tsa-test/src/test/resources/sandbox`. Use it for symbolic inputs and for
  transaction-level behavior (messages, actions, fees, bounce): every input TSA found must reproduce
  the same result in the emulator (examples: `cell/CellBuildTest.kt`, `signature/SignatureTest.kt`,
  `types/LoadMsgAddrTest.kt`).

Prefer both when the feature has a concrete core and symbolic inputs.

## Tooling versions: warn the user in advance

The concrete side runs in the toolchain of the CI image `explyt/tsa-env` (version in
`.github/workflows/build-and-run-tests.yml`): `fift`/`func` binaries and the node packages of the sandbox
(`tsa-test/src/test/resources/sandbox/package.json`).
A new instruction or behavior may be missing in the TVM version of that image.

- Before writing the test, check that the local `fift` (`fift -V`) and the sandbox emulator support the feature.
- If the image (or the sandbox dependencies) must be updated, **tell the user before implementing**.
  The image is built from a different repository; the agent cannot update it from here.
  Do not disable or skip the comparison test to work around an old toolchain.

## Checklist before reporting done

- The test failed before the change and passes after it.
- There is a comparison with concrete TVM (Fift or sandbox) covering the edge cases.
- Code that adds path constraints or changes memory without the solver keeps `state.models` consistent with the
  path constraints (see the invariant in [diagnosing.md](diagnosing.md)).
- Lint passes; the matching `agents/` file and `docs/` are updated if knowledge or user-visible behavior changed.
- Any required toolchain or `ton-disassembler` update is reported to the user.
