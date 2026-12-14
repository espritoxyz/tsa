# Constraint independence with a model: solve only what the new condition touches

## Idea

A symbolic executor asks the solver the same question again and again: are the path constraints plus one new
branch condition satisfiable? The state already has a model of the old path constraints. If the new condition
shares no free variables, directly or through other constraints, with a part of the path, that part cannot
change the answer, and the state's model already gives values for it.

So before a check:

1. take the old constraints connected to the new condition by shared variables, transitively (the "slice");
2. send only the slice and the new condition to the solver;
3. if the slice is UNSAT, so is the path; if it is SAT, **combine** its model with the state's model: the
   variables of the slice take values from the new model, all others from the old one;
4. on UNKNOWN, check the whole path.

It is exact: the old model satisfies the constraints outside the slice, the new model satisfies the slice, and
no constraint mixes variables of both groups, so the combined model satisfies the whole path.

This is the "constraint independence" optimization known from KLEE. In an engine with a rich memory model the
work is in the combined model: it must answer every read the engine makes (registers, mocks, memory regions)
from the right source.

## How to build the combined model

- Combine models **variable by variable**. In memory, a variable is a read of a concrete location, e.g. "field
  `f` of object at address `a`". Reads that cannot be split into such locations (symbolic-index arrays,
  dictionaries, sets, range copies) make the path not sliceable; check it whole.
- Keep constraints the solver handles separately (types, reference equalities) in every query, and take their
  part of the model from the newest model.
- Keep the layers **flat**: one base model and a map "variable → model that solved it last". A long chain of
  combinations then costs one lookup per read and does not keep replaced models alive.
- Carry over values the engine set on the old model by hand (e.g. overridden mocks), unless the variable was
  solved again.

An alternative is to add `x == oldModel(x)` for every variable outside the slice and send the whole query.
It gives the same answers, but pushes many concrete values through the solver and returns a model where every
variable is fixed by the old one.

## Why it matters for hard queries

In hard queries of DeFi contracts the nonlinear arithmetic (amount × price / 10^18 under overflow checks)
forms one large group of 140–180 constraints. A new branch condition usually falls into a different group of
2–4 constraints: in all 19 hard queries studied, the newest constraint was not connected to any nonlinear one.
Checking the whole path makes the solver solve the hard group again on every branch. On average only 13–17 of
166–186 old constraints were connected to the new condition.

## Measurements

One flaky end-to-end test, runs interleaved (A/B/A/B…) on an idle machine; Z3 with a 3 s timeout and 5
attempts with different seeds on UNKNOWN. Run time of identical runs varies up to 3×, so the solver counters
matter, not the time.

| 5 runs each | Whole path | Slice + combined model |
|---|---|---|
| Test passed | 5 / 5 | 5 / 5 |
| First attempt UNKNOWN | 32 | 22, fewer in 4 of 5 pairs |
| Path lost (UNKNOWN after all attempts) | 3 | 3, all in one run where the new condition was connected to the arithmetic |
| Total time | 430 s | 413 s |

The alternative with `x == oldModel(x)` on another series: 27 vs 44 first-attempt UNKNOWN, 0 vs 2 lost paths.

Correctness: every combined model was evaluated on the whole path: 0 violations in 1245 satisfiable checks.

The fallback to the whole path on UNKNOWN is needed: in 4 cases where the slice stayed UNKNOWN after all
attempts, the whole path was SAT twice. A subset of constraints is not always easier for Z3.

Cost: collecting the variables of all path constraints on every check is linear in the path length; the
slowest analysis-heavy tests took the same time with and without the reduction.

## Pitfalls

- The variable collector must not reuse a cache of visited subexpressions across constraints: shared
  subexpressions are then skipped, variables of the new condition are missed, and the reduced query becomes
  UNSAT where the original is SAT. A validation mode (run both queries, or evaluate the combined model on the
  whole path, and log disagreements) catches such bugs at once; keep it for every change of the collector.
- Reducing only after the whole query returned UNKNOWN gives almost nothing: the engine first tries the
  state's models, so the checks that reach the solver are mostly unsatisfiable branches. The gain comes from
  trusting the reduced answer from the start.
- The models of a state must satisfy all its path constraints. If the engine adds constraints without updating
  its models, the reduction gives wrong answers.
- A small query gives the solver more freedom in values it is not asked about, and weak modeling shows up more
  often. In our case the solver started to choose input values of a kind the engine supports only partly,
  with an invalid format, to satisfy an exclusion constraint. That is a bug of the modeling, not of the
  reduction, but expect such failures when enabling it.
