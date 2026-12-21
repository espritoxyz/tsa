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

The `agents/` directory holds the detailed knowledge as a tree rooted here. Start from the entry
that matches the task and follow links only as far as the task needs.

| Task | Read |
|---|---|
| Build, test, lint, add a test | [agents/development.md](agents/development.md) |
| Implement a feature (new instruction, new TVM behavior) | [agents/implementing-features.md](agents/implementing-features.md) |
| Change engine code: conventions the compiler does not enforce | [agents/conventions.md](agents/conventions.md) |
| Run an analysis with the CLI | [agents/running-analysis.md](agents/running-analysis.md) |
| Decide whether an analysis run is good enough | [agents/evaluating-quality.md](agents/evaluating-quality.md) |
| A run is bad: find out why | [agents/diagnosing.md](agents/diagnosing.md) |
| Read logs, state graphs, thread and memory dumps | [agents/debugging-tools.md](agents/debugging-tools.md) |
| Record or pick up deferred work (tech debt, prepared drafts) | [agents/tech-debt.md](agents/tech-debt.md) |
| Record or read general findings to share (solver tuning, methods) | [agents/insights/](agents/insights/README.md) |

The usual path is running-analysis → evaluating-quality → diagnosing → one file in `agents/problems/`.
`agents/problems/` describes specific defects and how to fix them in the engine; open a file there only
when [agents/diagnosing.md](agents/diagnosing.md) points to it or the task is directly about that topic.

Rules for `agents/`:

- Keep only lasting knowledge about TSA — no notes about one-off operations, specific runs or numbers from them.
  The exception is [agents/insights/](agents/insights/README.md): general findings meant to be shared outside TSA,
  where numbers are allowed together with the method that produced them (see the rules there).
- Describe what exists in the code on the current branch; when a change lands, update the matching file.
- If during work you find that something in `agents/` is outdated or wrong (does not match the code or
  the observed behavior), tell the user what is wrong and what you propose to change, and ask for
  confirmation before editing the file. Do not silently work around it.
- Every file must be reachable from this file by links. Refer to other files with markdown links
  (`[name](relative/path.md)`), not with plain paths; a new file in `agents/problems/` gets a row in
  the table of [agents/diagnosing.md](agents/diagnosing.md).
- Deferred or blocked work goes to [agents/tech-debt.md](agents/tech-debt.md); prepared but unmerged code
  (tests, patches) goes to [agents/drafts/](agents/drafts/README.md), never into the source tree.
