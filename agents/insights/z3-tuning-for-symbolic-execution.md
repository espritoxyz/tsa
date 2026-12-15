# Tuning Z3 for nonlinear queries of a symbolic executor

## Setting

A symbolic executor for smart contracts produces path constraints over bit-vectors. When they contain
multiplication or division, the engine translates them into integer arithmetic ("int-blasting") and sends
them to Z3. A typical hard query:

- 150–250 assertions, mostly linear bounds and if-then-else chains from the path;
- a few nonlinear products of 64–128-bit symbolic values with large constants, followed by integer division
  (`x * price / 10^18 - 1`), the usual fixed-point arithmetic of DeFi contracts;
- overflow checks against a 257-bit bound and if-then-else terms that model wrap-around;
- arrays whose elements are cut into fields with `div`/`mod` by powers of two.

Almost all hard queries are **satisfiable**: the executor asks whether a path is feasible, and it usually
is. A query that is not answered within the timeout (UNKNOWN) loses the path, so what matters is the
**probability that a query is answered**, not the average solving time.

Starting configuration (Z3 4.13.4): `auto_config=false`, `arith.nl.grobner=false`, `arith.nl.horner=false`,
`arith.nl.delay=200`, `arith.nl.expensive_patching=true`, `arith.nl.expp=true`, `candidate_models=true`;
3 s per attempt; on UNKNOWN the same solver instance is checked again with four other `random_seed` values
(5 attempts in total).

## Finding: random phase selection helps

`phase_selection=5` (random polarity of Boolean decisions instead of phase caching) was the only parameter
that raised the share of answered queries, both on saved queries and in the executor itself.

| Measurement | Starting config | `phase_selection=5` |
|---|---|---|
| Single attempts, 19 hard queries × 8 seeds | 109–117 / 152 | 126 / 152 |
| Retry chain (5 × 3 s), 19 queries × 10 assertion orders | 160 / 190 | 179 / 190 |
| — answered on the first attempt | 141 | 156 |
| End-to-end, 5 runs of one test: first attempt UNKNOWN | 72 | 54 |
| — queries lost after all 5 attempts | 9 | 4 |

A likely explanation: with phase caching, a retry with another seed revisits almost the same Boolean
assignment and gets stuck in the same place; random polarity makes attempts diverge.

It also answers more queries on the first attempt and does not slow down easy ones, so it should be on from
the start, not only on retries.

## What did not help

Measured on the same 19 hard queries; the noise between two identical runs was ±6 of 152.

Z3 parameters:

| Change | Result |
|---|---|
| `arith.nl.delay` 50 / 20 / 10 | 110 / 84 / 61 vs 141 of 180; `10` helps only the hardest queries |
| `arith.nl.grobner=true`, `relevancy=0`, `case_split=3` | worse |
| `arith.random_initial_value`, `arith.nl.rounds=1000`, `restart_strategy=2` | within noise |
| `arith.nl.tangents=false`, `arith.nl.order=false` | worse |
| `phase_selection` 0 / 4 | within noise |
| Local search (`sls.enable=true`), parallel / sequential | 53 / 1 vs 117; the sequential mode ignores the timeout |
| Tactic `propagate-ineqs; smt` | within noise |
| Tactic `simplify; propagate-values; solve-eqs; elim-uncnstr; smt` | 76 vs 117 |
| Tactic `purify-arith; smt` | 6 vs 117 |
| Z3 5.5.0 with the same parameters | 61 vs 117; looked better on one query, worse on the set |
| One 15 s attempt instead of 5 × 3 s with different seeds | no clear difference |

Changing parameters between retries (first attempt with the default, later ones with something else),
retry chain, 190 cases:

| Variant | Answered | First attempt |
|---|---|---|
| `phase_selection=5` from the start | 179 | 156 |
| default first, then `phase_selection=5` | 174 | 142 |
| default first, then `arith.nl.delay=10` | 163 | 142 |
| `phase_selection=5` first, then also `arith.nl.delay=10` | 179 | 155 |
| `phase_selection=5` and `arith.nl.delay=10` alternating | 173 | 156 |

A parameter that helps only hard queries is worth switching to on retries only if it beats a good default
there; here nothing did.

Query transformations before Z3:

| Transformation | Result |
|---|---|
| Replace array reads by fresh integers (with consistency lemmas) | 46 vs 106 |
| Same, plus the `qfnia` or `nla2bv` tactic | 26 / 0 |
| Add interval bounds of every nonlinear term as lemmas | within noise |
| Fold comparisons decided by intervals | within noise alone, worse together with `phase_selection=5` |
| Bound all integer variables by 2^64 or 2^128 (under-approximation) | within noise |
| Split a wide data array into fresh variables for its fixed fields | worse |
| Drop wrap-around terms after operations already checked for overflow | within noise on the hardest query, worse on another |
| Drop all wrap-around terms (**unsound**) | looked +13%, but the sound version does not reproduce it |

Lesson from the last two rows: an offline transformation that looks good must be checked for soundness and
then measured again inside the engine.

## Method

1. **Find the hard queries.** Log every check that returns UNKNOWN or takes long, with the program location
   that produced it, and save the query as SMT-LIB. The run time of a flaky test depends on which hard query
   the solver happens to answer; study the first one on the path.
2. **Use the same solver build.** Offline experiments must use the Z3 version the engine links and the same
   parameters; another version can rank configurations differently.
3. **Measure probability, not time.** Run every query with many seeds (8–12) and count answered attempts.
   Run the baseline twice to see the noise.
4. **Model the real retry policy.** If the engine retries on UNKNOWN, measure the whole chain. Shuffle the
   assertion order (10–20 shuffles) to model different paths reaching the same query. Count both chain
   success and first-attempt success; the latter shows whether easy queries got slower.
5. **Measure on an idle machine.** Timeouts are wall-clock: a benchmark running in parallel turns answered
   queries into UNKNOWN. Run configurations one after another. Kill solver processes that ignore the timeout.
6. **Confirm end-to-end.** Interleave runs of the real test with and without the change (A/B/A/B…) and
   compare the counts of UNKNOWN, not the run time: identical runs differ in time by up to 3×.
7. **Reduce before theorizing.** Delta-debugging the hardest query to a 10-assertion core showed that the
   difficulty is the nonlinear arithmetic itself, not arrays or path noise, and ruled out whole families of
   transformations early.

## Using models the executor already has

The approach that worked best is exact: solve only the part of the path connected to the new condition and
combine its model with the state's model, see
[constraint-independence-with-model.md](constraint-independence-with-model.md).

Two under-approximations were measured offline before it. Here the "parent" is the query without its newest
constraint, i.e. the state before the branch, whose model the executor already has.

| Idea | Result |
|---|---|
| Reuse the model of another, earlier query of the same run | satisfies the new query in 2 of ~50 cases |
| Fix the persistent storage of the contract to its values in the parent's model, solve the rest | 127 of 128 attempts SAT in 0.1–1.6 s on all 16 queries with a solvable parent |
| Same, with values from a model of the query without its nonlinear constraints | 0 of 40 |

The hard products are "input value × stored value"; with the storage fixed they become linear. This is an
under-approximation (SAT gives a valid model, UNSAT proves nothing), so it fits as a last resort after the
retries. In the executor, with `phase_selection=5` on, the retries rarely failed, so it ran only 5 times in
5 runs and found a model twice; the other times fixing the whole storage contradicted the new condition.
Fixing only the values that occur in nonlinear terms is not checked yet.

## Open ideas

- A dedicated strategy for queries with products of wide variables (for example `qfnra-nlsat` after bounding
  all variables), used only after the retries fail.
- Several differently configured solvers in parallel instead of sequential retries.
