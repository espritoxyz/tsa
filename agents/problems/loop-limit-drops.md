# States dropped by the loop iteration limit

Read this when the log has `Drop state <id> | iteration limit exceeded ...` lines, or when the code
after a loop (dict iteration, list walk) is never reached.

## Drops are normal

A program with a loop over symbolic data has unboundedly many paths, and the analysis must stop somewhere.
`--iteration-limit` (default 2, `TvmOptions.loopIterationLimit`) cuts them: only iterations in which the
state forked are counted, and a state over the limit is dropped (`LoopLimiterPs`, `IterativeDeepeningPs`).
Many `Drop state` lines by themselves are not a problem.

What matters is whether **enough paths with meaningful behavior got past the loop**: the code after the loop
was reached, with inputs that exercise the property under check (non-empty collections, the branches
inside the body that matter, the sends after the loop).

## How to check

- Look at the results: do the exit codes, `on_out_message` calls and message-ID sets that require the code
  after the loop appear (see [../evaluating-quality.md](../evaluating-quality.md))?
- Add reachability probes to the checker: a distinct `throw` that fires only on an execution with meaningful
  constraints, for example after the call, when the observed state shows that the loop processed at least
  one element or that the expected message was sent. If the probe exit code never appears in SARIF,
  the meaningful paths were cut.
- Constrain the inputs in the checker (`tsa_assert`) to the shapes that matter, so the iteration budget
  is not spent on irrelevant variants.

## Fix

- If meaningful paths are cut, raise `--iteration-limit` to the number of iterations the property needs.
  Raise it only as far as needed: every extra iteration multiplies the number of paths.
- If paths are cut even though the loop body should not fork (concrete loop bounds), the fork points are
  probably spurious; see below.

## Known limitations

- An iteration counts if any fork point was registered in it. `TvmStepScopeManager.doWithConditions` registers
  one when more than one condition is not syntactically `false`, before checking which branches are SAT;
  so helpers that offer several TL-B variants or dict cases inside a loop can use up the budget even
  when only one branch is feasible. `forkWithCheckerStatusKnowledge` also counts UNKNOWN branch conditions,
  on purpose (see [solver-unknown.md](solver-unknown.md)).
- `TvmLoopTracker.isLoopIterationFork` always returns `true`: forks in calls nested inside the body count
  for the enclosing loop.
