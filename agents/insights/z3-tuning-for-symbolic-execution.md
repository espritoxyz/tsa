# Tuning Z3 for int-blasted queries of symbolic execution

## Context

TSA translates path constraints over bit-vectors into integer arithmetic ("int-blasting") when they
contain multiplication or division, and sends them to Z3. A typical hard query from a DeFi contract
looks like this:

- 150–250 assertions, most of them linear bounds and ITE chains coming from the path;
- a few nonlinear products of 64–128-bit symbolic fields with large constants, followed by integer
  division (`x * price / 1e18 - 1`, `y * d / 1e10`);
- overflow checks against 257-bit bounds (`1e18 * t > 2^256 - 1`) and wrap-around ITEs;
- arrays (`select` on cell data) whose elements are sliced with `div`/`mod` by powers of two.

Almost all hard queries are **SAT**: the executor asks whether a path is feasible, and it usually is.
A query that is not answered in time (UNKNOWN) costs the whole path, so what matters is the
**probability that the query is answered**, not the average solving time.

Base configuration used by TSA before this study (Z3 4.13.4 via KSMT):
`auto_config=false`, `arith.nl.grobner=false`, `arith.nl.horner=false`, `arith.nl.delay=200`,
`arith.nl.expensive_patching=true`, `arith.nl.expp=true`, `candidate_models=true`, timeout 3 s per
attempt; on UNKNOWN the same solver is re-checked with `random_seed` 1, 42, 123, 1337 (5 attempts).

## Finding: random phase selection

`phase_selection=5` (random polarity instead of phase caching) is the only change that improved the
answer rate on hard queries, both offline and end-to-end. It is now the TSA default.

| Measurement | Base | `phase_selection=5` |
|---|---|---|
| Single attempts, 19 hard queries × 8 seeds, 3 s | 109–117 / 152 | 126 / 152 |
| Retry chain (5 × 3 s), 19 queries × 10 assertion orders | 160 / 190 | 179 / 190 |
| — of them answered on the first attempt | 141 | 156 |
| — attempts spent | 336 | 276 |
| End-to-end, 5 runs each of one contract test: first attempt UNKNOWN | 72 | 54 |
| — retry chains that ended UNKNOWN (path lost) | 9 | 4 |

The likely reason: with phase caching, retries with another seed revisit the same Boolean assignment
and get stuck in the same place; random polarity makes the attempts diverge, and the nonlinear
solver gets different linear relaxations to patch.

It helps from the **first** attempt and does not slow down easy queries, so it should be on from the
start, not only on retries (see escalation below).

## Negative results

All measured on the same 19 hard queries with the method below; "base" is the configuration above.
The noise between two identical runs of the single-attempt benchmark was ±6 of 152.

Z3 parameters (single attempts unless noted):

| Change | Result |
|---|---|
| `arith.nl.delay` 50 / 20 / 10 (15 queries × 12 seeds) | 110 / 84 / 61 vs 141 of 180; `10` helps only the hardest queries |
| `arith.nl.grobner=true`, `relevancy=0`, `case_split=3` | worse |
| `arith.random_initial_value`, `arith.nl.rounds=1000`, `restart_strategy=2` | within noise |
| `arith.nl.tangents=false`, `arith.nl.order=false` | worse |
| `phase_selection` 0 / 4 | within noise |
| SLS (`sls.enable=true`), parallel / sequential | 53 / 1 vs 117; the sequential mode ignores the timeout |
| Tactics `propagate-ineqs; smt` | within noise |
| Tactics `simplify; propagate-values; solve-eqs; elim-uncnstr; smt` | 76 vs 117 |
| Tactics `purify-arith; smt` | 6 vs 117 |
| Z3 5.5.0 instead of 4.13.4, same parameters | 61 vs 117; looked better on one query, worse on the set |
| One 15 s attempt instead of 5 × 3 s with different seeds | no clear difference |

Escalation on retries (first attempt with base parameters, later attempts with other parameters),
retry chain, 190 cases:

| Variant | Answered | First attempt |
|---|---|---|
| `phase_selection=5` from the start | 179 | 156 |
| base first, then `phase_selection=5` | 174 | 142 |
| base first, then `arith.nl.delay=10` | 163 | 142 |
| base first, then `phase_selection=5` + `arith.nl.delay=10` | 173 | 142 |
| `phase_selection=5` first, then + `arith.nl.delay=10` | 179 | 155 |
| `phase_selection=5` and `arith.nl.delay=10` alternating | 173 | 156 |
| `phase_selection=5` + `arith.random_initial_value` | 180 | 156 |

A parameter that helps only hard queries is worth escalating to only if it beats the good default on
retries; here nothing did.

Query transformations before Z3 (sound unless noted):

| Transformation | Result |
|---|---|
| Replace array reads by fresh integers with Ackermann lemmas | 46 vs 106; pure NIA did not help |
| Same, plus `qfnia` or `nla2bv` tactics | 26 / 0 |
| Explicit interval bounds as lemmas for every nonlinear term | 99 vs 106; retry chain 56–57 vs 53 of 100 |
| Fold comparisons and ITEs decided by intervals | retry chain 159 vs 160; with `phase_selection=5` 167 vs 179 |
| Interval folding + bound lemmas | 166 vs 160; with `phase_selection=5` 168 vs 179 |
| Bound all integer constants by 2^64 / 2^128 (under-approximation) | within noise |
| Split 1023-bit cell data into fresh pieces for constant slices | worse (72 vs 92 of 120) |
| Drop wrap-around ITEs only after operations that already check overflow | within noise on the hardest query, worse on another |
| Drop all wrap-around ITEs (**unsound**) | looked +13%, but the sound version above does not reproduce it |

Lesson from the last two rows: an offline transformation that looks good must be checked for
soundness and then re-measured inside the engine, on the same queries.

## Method

1. **Find the hard queries.** Log every check that returns UNKNOWN or takes long, together with the
   program location (instruction and code offset) that produced it, and dump the query as SMT-LIB.
   The run time of a flaky test depends on which hard query the solver happens to answer; the first
   one on the path is the one to study.
2. **Use the same solver build.** Offline experiments must use the Z3 version bundled with the
   solver wrapper (here `libz3` of KSMT, 4.13.4) and the same parameters. Another version can rank
   configurations differently.
3. **Measure probability, not time.** Run every query with many seeds (8–12) and count answered
   attempts. Run two identical baselines to see the noise; differences below it mean nothing.
4. **Model the real retry policy.** If the engine retries on UNKNOWN in the same solver instance,
   measure the whole chain, not single attempts. Vary the order of assertions (10–20 shuffles) to
   model different paths reaching the same query; count both chain success and first-attempt success
   (the latter shows whether a change slows down easy queries).
5. **Measure on an idle machine.** Timeouts are wall-clock: a benchmark running in parallel turns
   answered queries into UNKNOWN and makes a test fail for reasons unrelated to the change. Run
   configurations one after another, never together with test runs. Guard against modes that ignore
   the timeout (SLS) with a hard per-process kill.
6. **Confirm end-to-end.** Interleave runs of the real test with and without the change (A/B/A/B…)
   and compare the counts of first-attempt UNKNOWN and of chains that ended UNKNOWN, not the run time:
   run time varies by a factor of three between identical runs.
7. **Reduce before theorizing.** Delta-debugging the assertions of the hardest query to a 10-assertion
   core showed that the difficulty is in the nonlinear arithmetic itself (products of large fields
   followed by division under a 257-bit bound), not in arrays, slices or path noise. That ruled out
   whole families of transformations early.

## Using models the engine already has

The approach that worked best is exact: pin the symbols of constraints unrelated to the new condition
to the state's model, see [constraint-independence-with-model.md](constraint-independence-with-model.md).
The under-approximations below were measured before it.

A symbolic executor keeps a model of every live state. Two ways to use them for a hard query were
measured offline on the same hard queries (parent = the query without its newest assertion, which
models the state before the new branch condition):

| Idea | Result |
|---|---|
| Reuse a model of another, earlier query of the same run | satisfies the new query in 2 of ~50 cases |
| Fix the cell data atoms (the contract storage) to their values in the **parent** model, solve the rest | 127 of 128 attempts SAT in 0.1–1.6 s on all 16 queries whose parent was solvable |
| Same, but take the values from a model of the query without its nonlinear assertions | 0 of 40 |

The hard products are message field × storage field; with the storage fixed they become linear. This
is an under-approximation (SAT gives a valid model, UNSAT proves nothing), so it fits as a last step
after the retry chain. End-to-end, with `phase_selection=5` already on, the chain rarely fails: the
fallback ran 5 times in 5 runs of the test and found a model twice; the other three times fixing the
whole storage contradicted the new condition. Fixing only the cells that occur in nonlinear terms
is the next refinement; it is not checked.

## Open ideas

- Not checked: a dedicated strategy for queries with products of wide symbolic fields (for example
  `qfnra-nlsat` after bounding all variables), used only after the retry chain fails.
- Not checked: running a few differently configured solvers in parallel instead of sequential retries.
