# Constraint independence with a model: solve only what the new condition touches

Status: implemented in TSA (`TvmStepScope.checkSlicedFirst` in `TvmStepScopeManager.kt`, package
`org.usvm.machine.slicing`); measured on one flaky end-to-end test and the regular test suite.

## Idea

A symbolic executor asks the solver the same question again and again: are the path constraints plus
one new branch condition satisfiable? The state already has a model of the old path constraints. If
the new condition shares no free values (directly or through other constraints) with a part of the
path, that part cannot change the answer, and the state's model already gives values for it.

So before a check:

1. split the old constraints by shared free values and take the ones connected, transitively, to the
   new condition (the "slice");
2. send only the slice and the new condition to the solver;
3. UNSAT of the slice is UNSAT of the path; a model of the slice is **combined** with the state's model:
   the values of the slice's symbols come from the new model, all other values from the old one;
4. on UNKNOWN fall back to the whole path.

Why it is exact: the old model satisfies the constraints outside the slice, the new model satisfies the
slice, and no constraint mixes values of both groups. So the combined model satisfies the whole path.

This is the "constraint independence" optimization known from KLEE. The engine-specific part is the
combined model: it must answer every read of the engine (registers, mocks, memory regions) from the
right source.

## The combined model in TSA

Models are combined key by key (`TvmSymbolKey`): a register by its index, a mock symbol by itself, an input
field by the field and the concrete address. The collector of keys returns "not sliceable" for readings whose
value cannot be told apart by such keys (dictionaries, arrays, sets, ranged copies of a collection); such a path
is checked whole. References are concrete in TSA and types are fixed explicitly, so type and reference equality
constraints are kept in every query, and types, the null reference and unkeyed regions come from the newest model.

The layers are kept flat: one base model and a map from key to the model that solved it last, so a long chain
of combinations costs one lookup per read and does not keep replaced models alive. Custom values of mocks set on
the old model are carried over unless the mock was solved again.

An earlier prototype instead added `symbol == model(symbol)` for every symbol outside the slice and sent the full
query. It gave the same solver statistics, but forcing concrete values through the solver is slow in general and
the returned model contains every pinned value, which made an unrelated weakness visible more often (see Pitfalls).

## Why it matters for hard queries

In the hard queries of a DeFi contract (see
[z3-tuning-for-symbolic-execution.md](z3-tuning-for-symbolic-execution.md)) the nonlinear arithmetic
(price × amount / 1e18 under 257-bit overflow checks) lives in one large group of 140–180
constraints. A new branch condition usually falls into a different group of 2–4 constraints: for all 19
hard queries studied, the newest constraint was not connected to any nonlinear constraint. The plain
query makes Z3 solve the hard group again on every check, although it was already solved.

On average 13–17 of 166–186 old constraints were related to the new condition.

## Measurements

Same contract test, runs interleaved (A/B/A/B…) on an idle machine, Z3 4.13.4 with
`phase_selection=5`, 3 s per attempt, 5 attempts with different seeds on UNKNOWN. Run time of identical
runs varies by up to 3×, so the solver counters matter, not the time.

| 5 runs each | Whole path | Slice + combined model |
|---|---|---|
| Test passed | 5 / 5 | 5 / 5 |
| First attempt UNKNOWN | 32 | 22, fewer in 4 of 5 pairs |
| All 5 attempts UNKNOWN (path lost) | 3 | 3, all in one run where the new condition was connected to the arithmetic |
| Total time | 430 s | 413 s |

The pinning prototype on another series: 27 vs 44 first-attempt UNKNOWN, 0 vs 2 lost paths.

Correctness: in a validation mode every combined model was evaluated on the whole path; 0 violations in
1245 SAT checks over two tests. For the pinning prototype both queries were run for every check (1796 checks):
no SAT/UNSAT disagreement, 2 checks UNKNOWN for the whole path and SAT for the reduced one.

Cost: collecting free values of all path constraints on every check is linear in the path length.
On the regular test suite the three slowest analysis-heavy test classes took the same time with and without the
reduction (602 vs 623 s, 266 vs 264 s, 179 vs 187 s; measured with the pinning prototype).

## Pitfalls

- The free-value collector must not reuse a cache of visited subexpressions across constraints:
  shared subexpressions are then skipped, values of the new condition are missed, and the reduced query
  becomes UNSAT where the original is SAT. This happened in the first prototype; the validation mode
  (run both queries or evaluate the combined model on the whole path, log disagreements) caught it at
  once. Keep such a mode for every change of the collector.
- Reducing only after the whole query returned UNKNOWN gives almost nothing: the engine first tries
  the state's models, so the checks that reach the solver are mostly UNSAT branches. The gain comes from
  trusting the reduced answer from the start.
- The model must satisfy all path constraints of the state. If an engine adds constraints without
  updating its models, the reduction turns into wrong answers.
- A small query gives the solver more freedom in the values it is not asked about. Weak modeling then shows up
  more often: in TSA the solver started to pick exotic input cells with data of a wrong format to escape an
  exclusion constraint (`AuthByCodeTests`, tracked in [../tech-debt.md](../tech-debt.md)). Such failures are
  bugs of the modeling, not of the reduction, but expect them when enabling it.
