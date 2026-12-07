# A query is not int-blasted

TSA solves queries either as bit-vectors (Yices) or, when they contain heavy arithmetic, rewritten
to integers (Z3, "int-blasting"). Wide (257/513-bit) multiplication and division are hopeless for
the bit-vector solver: it may ignore the timeout and consume gigabytes of native memory. If such a
query stays on the BV solver, expect UNKNOWN ([solver-unknown.md](solver-unknown.md)) and memory
problems ([native-memory-oom.md](native-memory-oom.md)).

## How the switch works

Solver construction: `TvmComponents.mkSolver` (`tsa-core/.../machine/TvmComponents.kt`):

- `regularSolver` — `KYicesSolver` (UF, arrays, BV);
- `bv2intSolver` — `TvmBv2IntSolver` over `KZ3Solver` (LIA/NIA, tuned `arith.nl.*` options),
  rewriting with `TvmBv2IntRewriter` (`KBv2IntRewriterConfig(signednessMode = SIGNED)`);
- `Bv2IntSolverWrapper` chooses between them per query (one `push`/`pop` scope);
- `exprFilter` — `Bv2IntExprFilter(excludeNonConstBvand = true, excludeNonConstShift = true,
  excludeNonlinearArith = false)`.

`Bv2IntSolverWrapper` (`intblast/Bv2IntSolverWrapper.kt`):

1. Every `assert`/`assertAndTrack` runs the filter. If it rejects the expression,
   `ensureBvSolverIfNotIntBlastable` pins the query to the BV solver (`encounterdBvExpr = true`, or
   re-asserts everything into the BV solver if already in int mode).
2. The expression is passed through `TvmBvNonRecursiveTransformer`; it sets `visitedHardExpression`
   when it meets a **hard TVM symbol**. Only then, and only if nothing was rejected, the wrapper
   switches to the int solver (`reassertExprsToIntSolver`).
3. `pop()` resets `visitedHardExpression` and `encounterdBvExpr`.
4. `check` with `useIntBlasting = false` re-asserts into the BV solver; with it on, UNKNOWN from Z3
   is retried with `RETRY_SEEDS`.

Hard symbols (`intblast/TvmIntblastSymbols.kt`): `TvmSignedDivision` (signed division with
`rounding: TvmDivisionRounding` — `FLOOR`, `CEIL` or `NEAREST`), `TvmSignedModulo` (floor modulo),
`TvmMultiplication`. They are created only by
`TvmContext.mkTvmSignedDiv` / `mkTvmSignedMod` / `mkTvmMul` (and their `*NoSimplify` versions).
Raw `mkBvMulExpr`, `mkBvSignedDivExpr`, `mkBvSignedModExpr` are **not** hard symbols: they do not
switch a query to Z3 by themselves, but they do not block the switch either (the filter accepts
them). A query with raw arithmetic is int-blasted only if it also contains a hard symbol.

What the filter rejects (`intblast/Bv2IntExprFilter.kt`):

- shifts (`bvshl`, `bvlshr`, `bvashr`) whose amount is not a `KInterpretedValue` — an ITE of
  constants is also rejected;
- `bvand`/`bvor`/`bvxor`/`bvnand`/`bvnor`/`bvxnor` with no constant operand;
- nonlinear arithmetic with no constant operand — disabled in the current configuration.
- Hash symbols and `TsaAccountIdSymbol` must be erased by the translator before the filter sees
  the query (`error("Should be removed by now")`).

## Symptoms

- DEBUG log has no `Switched to int solver` around queries with `tvm_mul` / `tvm_signed_div`, or
  shows `Switched to bv solver` right after it.
- Slow checks or UNKNOWN on paths with `MULDIV*`, `DIV*`, `MUL`, fee computations, coin amounts.
- Thread dump (`jstack`) shows `Yices.checkContext` called from `Bv2IntSolverWrapper.check`.

## How to confirm

1. Temporarily instrument `Bv2IntSolverWrapper.check`: when `!isRewriteSolver &&
   transformer.visitedHardExpression`, run a **fresh** `Bv2IntExprFilter` over all `assertions` and
   log the rejected nodes. Do not reuse the wrapper's filter: it caches visit results and will not
   report an already-visited subexpression again.
2. If no hard symbol is present, find where the arithmetic is built: grep the interpreter for
   `mkBvMulExpr`/`mkBvSignedDivExpr`/`mkBvSignedModExpr` on the involved path.
3. Remove the instrumentation after the investigation.

## Fix approaches

- **Rejected shift by an ITE of constants.** Distribute the shift over the ITE so every branch has a
  constant amount: `x >> ite(c, k1, k2)` → `ite(c, x >> k1, x >> k2)`, bounded by the number of
  leaves. `TvmContext` does this for `bvshl` and `bvlshr` (an ITE with at most
  `MAX_CONCRETE_ITE_LEAVES` concrete leaves; a value and an amount that are ITEs over the same
  condition are distributed pairwise). Both directions must be handled: fixing only one moves the
  rejection to the other (e.g. sign/zero extraction `(x << (W - n)) >> (W - n)`).
  How to add a rule: [simplifications.md](simplifications.md).
- **Truly symbolic shift amount** (e.g. a raw read of a variable-length field). The real fix is
  usually to keep TL-B typing so the length is enumerated per variant:
  [tlb-raw-fallback.md](tlb-raw-fallback.md).
- **Raw BV arithmetic.** Build it with `mkTvmMul` / `mkTvmSignedDiv` / `mkTvmSignedMod`.
  If you need another rounding or operation, extend the existing symbol (a parameter in the
  symbol, its `transformToBv`, `TvmBv2IntRewriter.transform`, `Bv2IntExprFilter.transform`,
  `TvmBvNonRecursiveTransformer`, interning `internEquals`/`internHashCode`) instead of adding a
  parallel symbol.
- **Integer encoding must match TVM semantics.** TVM `DIV` rounds toward −∞ and `MOD` takes the
  sign of the divisor (`7 / -2 = -4`, `7 mod -2 = -1`); `DIVC` rounds toward +∞, `DIVR` to the
  nearest with halves toward +∞. SMT-LIB `div`/`mod` on integers are Euclidean, and `mkIntRem` is
  not floor-mod. `TvmBv2IntRewriter` encodes them through the Euclidean pair `q = x div y`,
  `r = x mod y`: floor = `ite(y < 0 && r != 0, q - 1, q)`, floor mod = `ite(y < 0 && r != 0, r + y, r)`,
  ceil = `ite(y > 0 && r != 0, q + 1, q)`, nearest = `floor((2x + y) / 2y)`. Avoid `r = x - y*q`
  (an extra nonlinear product). The BV lowering (`TvmSignedDivision.transformToBv`) must give the
  same results; keep both in sync.

## Verification

- Unit test in `tsa-core/src/test`: build the expression with `TvmContext` (`TvmComponents(TvmOptions())`
  + `TvmContext(options, components)`), assert `x == a && y == b && op(x, y) != expected` and
  require UNSAT, for small operands (all sign combinations, divisors around zero) and 513-bit
  operands; run it both through the BV lowering on `KYicesSolver` and through `TvmBv2IntSolver`
  on `KZ3Solver`. Reference values for TVM arithmetic can be taken from `fift` (`runvmcode`).
- ksmt bv2int caches the value range of a variable **by name**: give variables of different sorts
  different names in tests.
  Existing test: `intblast/TvmSignedDivisionSolverTest`.
- Integration: `tsa-test/src/test/kotlin/org/ton/examples/division/*` (`SymbolicDivisionRoundingTest`
  checks symbolic operands with and without int-blasting against the sandbox) and an analysis re-run
  with and without `--no-int-blasting`.

## Known limitations

- Z3 options such as `rlimit` or `interrupt()` do not bound time spent in `assert`
  (`Native.INTERNALsolverAssert`); only `check` honors limits.
- After int-blasting, Z3 may return UNKNOWN on nonlinear integer arithmetic; seed retries help only
  sometimes.
