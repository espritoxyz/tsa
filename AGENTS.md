# TSA — agent guide

TSA is a symbolic execution engine for TON smart contracts (TVM bytecode), built on USVM.
Modules: `tsa-core` (TVM interpreter, symbolic memory, TL-B, solver integration, path selection),
`tsa-cli` (command-line entry point), `tsa-test` (integration tests on FunC/Fift/Tact contracts),
`tsa-sarif`, `tsa-test-gen`, `tsa-jettons`, `tsa-networking`, `tsa-safety-properties-examples`, `tsa-intellij`, `tsa-metrics`.
User documentation lives in `docs/` (checker functions, modes, stopping).

Quick commands:

- Build CLI: `./gradlew :tsa-cli:shadowJar` → `tsa-cli/build/libs/tsa-cli.jar`
- Compile core: `./gradlew :tsa-core:compileKotlin -q`
- One test: `./gradlew :tsa-test:test --tests "org.ton.examples.hash.HashEqualityTest" -q`
- Format and lint before committing: `./gradlew formatAndLintAll`

The `agents/` directory holds the detailed knowledge. Read only the files your task needs.

| Task | Read |
|---|---|
| Build, test, lint, add a test | `agents/development.md` |
| Implement a feature (new instruction, new TVM behavior) | `agents/implementing-features.md` |
| Run an analysis with the CLI | `agents/running-analysis.md` |
| Decide whether an analysis run is good enough | `agents/evaluating-quality.md` |
| A run is bad: find out why | `agents/diagnosing.md` |
| Read logs, state graphs, thread and memory dumps | `agents/debugging-tools.md` |
| Solver returns UNKNOWN or times out | `agents/problems/solver-unknown.md` |
| A query is not int-blasted (goes to the BV solver) | `agents/problems/int-blasting.md` |
| Add an expression simplification | `agents/problems/simplifications.md` |
| TL-B memory falls back to raw reads | `agents/problems/tlb-raw-fallback.md` |
| Native memory grows, OOM, solver hangs | `agents/problems/native-memory-oom.md` |
| Wrong exploration order, timeout with live states | `agents/problems/path-selection-and-stopping.md` |
| States dropped by the loop iteration limit | `agents/problems/loop-limit-drops.md` |
| States die in postprocessing | `agents/problems/postprocess-drops.md` |
| Expected messages or message-ID sets are missing | `agents/problems/missing-messages.md` |

Rules for `agents/`: keep only lasting knowledge about TSA — no notes about one-off operations,
specific runs or numbers from them. Describe what exists in the code on the current branch;
when a change lands, update the matching file.
