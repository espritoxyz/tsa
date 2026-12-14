# States dropped by the loop iteration and recursion depth limits

Read this when the log has `Drop state <id> | iteration limit exceeded ...` or
`Maximum recursion depth of method ... is reached, dropping the state` lines, or when the code after a loop
or a recursive call is never reached.

## Drops are normal

A program with a loop or recursion over symbolic data has unboundedly many paths, and the analysis must stop
somewhere. Two limits cut them:

- `--iteration-limit` (default 2, `TvmOptions.loopIterationLimit`): only loop iterations in which the state
  forked are counted; a state over the limit is dropped (`LoopLimiterPs`, `IterativeDeepeningPs`).
- `--max-recursion-depth` (default 2, `TvmOptions.maxRecursionDepth`): a state is dropped when it calls a method
  that already occurs on the call stack this many times (`TvmInterpreter.extractMethod`).

Many drops by themselves are not a problem. What matters is whether **enough paths with meaningful behavior
got past the loop or the recursion**: the code after it was reached, with inputs that exercise the property
under check (non-empty collections, the branches inside the body that matter, the sends after it).

## How to check

- Look at the results: do the exit codes, `on_out_message` calls and message-ID sets that require the code
  after the loop or recursion appear (see [../evaluating-quality.md](../evaluating-quality.md))?
- Add reachability probes to the checker: a distinct `throw` that fires only on an execution with meaningful
  constraints, for example after the call, when the observed state shows that the loop processed at least
  one element or that the expected message was sent. If the probe exit code never appears in SARIF,
  the meaningful paths were cut.
- Constrain the inputs in the checker (`tsa_assert`) to the shapes that matter, so the budget
  is not spent on irrelevant variants.

## Fix

First find which fork made the dropped iterations count: the forks of the state between two
`artificial_loop_entrance` of the loop in the debug log (instructions followed by `Forked with status`,
`NewState` edges in the state graph).

- **The fork is real** (both branches are feasible and differ in meaning: a symbolic loop condition, a branch
  on input data inside the body). Then the drop is the limit doing its job. If meaningful paths are cut, raise
  `--iteration-limit` or `--max-recursion-depth` (in a test: `TvmOptions.loopIterationLimit` /
  `maxRecursionDepth`) to what the property needs. Raise it only as far as needed: every extra level multiplies
  the number of paths.
- **The fork point is spurious** (only one branch is feasible, or the branches do not differ in meaning, e.g.
  internal variants of a TL-B load or of a dictionary operation). Then do not raise the limit: fix the engine so
  that such a fork does not register a fork point (`TvmStepScopeManager`, see below), with a test where the loop
  is passed with the default limit.

## Known limitations

- An iteration counts if any fork point was registered in it (`TvmState.forkPoints`, checked by
  `TvmLoopTracker`). `TvmStepScopeManager.doWithConditions` registers one only when more than one state
  survives the fork, so helpers that offer several TL-B variants or dict cases do not use up the budget when only
  one branch is feasible. But a fork with several feasible branches that are internal to TSA (several TL-B
  variants of one load) still counts. `forkWithCheckerStatusKnowledge` counts UNKNOWN branch conditions, on
  purpose (see [solver-unknown.md](solver-unknown.md)).
- `TvmLoopTracker.isLoopIterationFork` always returns `true`: forks in calls nested inside the body count
  for the enclosing loop.
- The recursion depth counts calls by method id regardless of forking, so concrete recursion deeper than the
  limit is cut too.
