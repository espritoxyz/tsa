# Adding an expression simplification

Most heavy solver queries are fixed not in the solver but by never building the heavy expression.
`TvmContext` (`tsa-core/src/main/kotlin/org/usvm/machine/TvmContext.kt`) overrides ksmt builders
(`mkIte`, `mkEq`, `mkBvExtractExpr`, `mkBvShiftLeftExpr`, `mkBvAddExpr`, ...) and every expression
TSA creates goes through them. Use this file when [solver-unknown.md](solver-unknown.md) or
[int-blasting.md](int-blasting.md) pointed to a concrete expression pattern.

## When to add a rule

- A query is pinned to the BV solver by a pattern that has an equivalent int-blastable form
  (non-constant shift amount that is an ITE of constants, bitwise op that can be split).
- The query explodes in size: ITE trees over concrete values, nonlinear ops distributed over
  ITEs with symbolic leaves, repeated extract/concat/extension chains.
- A comparison or equality can be decided or narrowed syntactically (e.g. signed comparisons with
  `zero_extend` — `compareSignedWithZeroExtension` in `mkBvSignedLessOrEqualExpr`, and
  `const == zero_extend(x)` in `mkEq`).

Find the pattern first: dump the slow query (see [solver-unknown.md](solver-unknown.md)) and
count node kinds. Do not guess.

## Structure of TvmContext builders

- Each simplifying override wraps its body in `withSimplificationDepthGuard { ... }` and falls back
  to `super.mkXxx(...)` when the guard returns null (depth > `MAX_SIMPLIFICATION_DEPTH`, 500).
  Larger bodies live in a private `mkXxxSimplified` called from inside the guard.
- Helpers (all private, take the operation once as a lambda so both branches get the same op):
  - `distributeOverIte(lhs, rhs, op)` — `op(ite(c,a,b), y)` → `ite(c, op(a,y), op(b,y))`, the
    mirror case, and the matching-condition case; returns null if nothing applies;
  - `distributeOverMatchingIte(lhs, rhs, op)` — only when both sides are ITEs with the same
    condition (operand sorts may differ, used by `mkBvConcatExpr`);
  - `distributeUnaryOverIte(value, op)` — `op(ite(c,t,f))` → `ite(c, op(t), op(f))`;
  - `distributeOverIteWithConcreteLeaves(lhs, rhs, op)` — `distributeOverIte` only if an ITE operand
    has only concrete leaves (`isIteWithConcreteLeaves`, at most `MAX_CONCRETE_ITE_LEAVES = 32`).
    Used for `mkTvmMul`, `mkTvmSignedDiv`, `mkTvmSignedMod`: each resulting operation gets a
    concrete operand, while distribution over symbolic leaves would multiply nonlinear terms.
- `mkIte` collapses trees with only concrete leaves via `summarizeConcreteIte` /
  `simplifyConcreteIte` (limits `MAX_CONCRETE_ITE_VALUES = 16`, `MAX_CONCRETE_ITE_NODES = 64`;
  applied only if it reduces the number of ITE nodes; rebuilt with `mkIteNoSimplify`), then applies
  nested-ITE merges and ksmt's ITE simplifiers.
- `tryTransformToIteWithConcreteLeaves` (`org/usvm/utils/KsmtUtils.kt`) turns concat/ITE trees
  into an ITE with concrete leaves when possible; `mkBvAddExprSimplified` uses it.
- TVM arithmetic symbols have builder pairs: `mkTvmMul` / `mkTvmMulNoSimplify`,
  `mkTvmSignedDiv` / `mkTvmSignedDivNoSimplify`, `mkTvmSignedMod` / `mkTvmSignedModNoSimplify`.
  The `NoSimplify` versions only intern the node; use them when building the result of a rule to
  avoid re-entering the same rule.

## How to add a rule

1. Put it into the matching builder override, inside `withSimplificationDepthGuard`, before the
   generic distribution, and return early. Prefer the helpers above to hand-written `mkIte`.
2. Bound the blowup. Distribution over an ITE duplicates the other operand:
   - for cheap linear ops this is usually fine;
   - for nonlinear ops distribution over ITEs with symbolic leaves multiplies the number of
     nonlinear terms: use `distributeOverIteWithConcreteLeaves`;
   - `mkBvConcatExpr` distributes a single ITE only when the other side is a concrete value — follow
     that pattern for ops whose operand is expensive to duplicate.
3. For shifts by an ITE of constants, produce `ite(c, x op k1, x op k2)` so each branch has a
   constant amount (keeps the query int-blastable). Handle all shift directions involved in the
   pattern.
4. Keep semantics exact at the edges: shift amount ≥ width, negative values in signed sorts,
   overflow of `a + c` in a fixed-width sort before a comparison, extension size 0.
5. Do not drop constraints that look redundant but encode semantics, e.g. `zero_extend(extract(...))`
   that fixes the upper bits or a "value fits into length" bound. Size alone is not a reason to remove
   a subterm.

## Verification

- Unit test in `tsa-core/src/test/kotlin/org/usvm/machine/` (create `TvmComponents(TvmOptions())`
  and `TvmContext(options, components)`, close components in `@AfterTest`):
  - shape: `assertEquals(expectedSimplifiedExpr, builtExpr)`;
  - semantics: build a reference that bypasses the rule (e.g. express signed `<=` through
    `mkBvUnsignedLessOrEqualExpr` on sign-flipped operands, or use `super`-level ops in another
    form), then with `KYicesSolver(ctx)` assert `simplified != reference` and require
    `KSolverStatus.UNSAT`. Cover boundary constants (0, ±1, max/min of the narrow and wide sort,
    width − 1, width) and every sort pair you touch.
  Examples: `TvmContextComparisonSimplificationTest`, `TvmContextShiftSimplificationTest`.
- Integration: run the `tsa-test` packages that exercise the pattern (`cell`, `tlb`, `ints`,
  `division`, `dict`, `messages`, `checkers`) — see [../development.md](../development.md).
- Measure on the analysis that motivated the rule: UNKNOWN count, results, time, RSS.

## Review checklist (past bugs of this kind)

- The lambda passed to a helper must be the same operation for both branches — e.g. a modulo
  builder that called division in one branch, or `mkBvNotExpr` that lost the NOT in a branch. The
  helpers take `op` once precisely to prevent this; do not hand-write the branches.
- Recursion into the same builder must make progress (smaller expression) or go through
  `*NoSimplify` / `super`.
- Rules returning constants (`trueExpr`, zero) must be valid for all values, including the sign bit.
- `mkBvSubExpr` is rewritten as `add(neg(...))`; rules matching on sub will not see `KBvSubExpr`.

## Known limitations and open points

- `mkBvAndExprSimplified`/`mkBvOrExprSimplified` hand-write ITE distribution instead of using the
  helpers; `mkBvOrExprSimplified` lacks the case where `arg1` is an ITE with concrete branches that
  `mkBvAndExprSimplified` has.
- A heavy pattern that is a TL-B problem (raw reads of variable-length fields) should be fixed in
  TL-B memory, not with a simplification: [tlb-raw-fallback.md](tlb-raw-fallback.md).
