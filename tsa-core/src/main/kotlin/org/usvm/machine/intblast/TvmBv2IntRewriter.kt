package org.usvm.machine.intblast

import io.ksmt.KContext
import io.ksmt.expr.KExpr
import io.ksmt.solver.wrapper.bv2int.DisjointSetUnion
import io.ksmt.solver.wrapper.bv2int.KBv2IntContext
import io.ksmt.solver.wrapper.bv2int.KBv2IntRewriter
import io.ksmt.solver.wrapper.bv2int.KBv2IntRewriter.WrapMode.NORMALIZED_SIGNED
import io.ksmt.solver.wrapper.bv2int.KBv2IntRewriterConfig
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KBvSort
import io.ksmt.sort.KIntSort
import org.usvm.UBvSort
import org.usvm.UExpr
import org.usvm.machine.state.TsaAccountIdSymbol
import org.usvm.machine.state.hash.TvmConstantHashSymbol
import org.usvm.machine.state.hash.TvmSymbolicHashSymbol

class TvmBv2IntRewriter(
    ctx: KContext,
    bv2IntContext: KBv2IntContext,
    dsu: DisjointSetUnion,
    config: KBv2IntRewriterConfig,
) : KBv2IntRewriter(ctx, bv2IntContext, dsu, config),
    TvmTransformer {
    override fun <Sort : KBvSort> transform(expr: TvmSignedDivision<Sort>): UExpr<Sort> =
        transformExprAfterTransformedBv2Int(
            expr = expr,
            dependency0 = expr.lhs,
            dependency1 = expr.rhs,
            preprocessMode = NORMALIZED_SIGNED,
            postRewriteMode = NORMALIZED_SIGNED,
        ) { arg0: KExpr<KIntSort>, arg1: KExpr<KIntSort> ->
            when (expr.rounding) {
                TvmDivisionRounding.FLOOR -> mkIntFloorDiv(arg0, arg1)
                TvmDivisionRounding.CEIL -> mkIntCeilDiv(arg0, arg1)
                // round(x / y) = floor((2x + y) / 2y), halves go towards +infinity
                TvmDivisionRounding.NEAREST ->
                    with(ctx) {
                        val two = mkIntNum(2)
                        mkIntFloorDiv(
                            mkArithAdd(mkArithMul(two, arg0), arg1),
                            mkArithMul(two, arg1),
                        )
                    }
            }
        }

    /*
     * SMT-LIB integer `div` and `mod` are Euclidean: for q = x div y and r = x mod y,
     * x = y * q + r and 0 <= r < |y|. They coincide with the floor division of TVM only for y > 0.
     *
     * Since x / y = q + r / y:
     *  - floor(x / y) = q - 1 iff y < 0 and r != 0, otherwise q;
     *  - the floor modulo x - y * floor(x / y) is r + y iff y < 0 and r != 0, otherwise r;
     *  - ceil(x / y) = q + 1 iff y > 0 and r != 0, otherwise q.
     *
     * `div` and `mod` with the same arguments are axiomatized by the solver as one division, and the corrections
     * do not add any multiplication.
     */

    private fun isFloorCorrectionNeeded(
        y: KExpr<KIntSort>,
        euclideanRem: KExpr<KIntSort>,
    ): KExpr<KBoolSort> =
        with(ctx) {
            val zero = mkIntNum(0)
            mkAnd(mkArithLt(y, zero), euclideanRem neq zero)
        }

    private fun mkIntFloorDiv(
        x: KExpr<KIntSort>,
        y: KExpr<KIntSort>,
    ): KExpr<KIntSort> =
        with(ctx) {
            val q = mkArithDiv(x, y)
            val r = mkIntMod(x, y)
            mkIte(isFloorCorrectionNeeded(y, r), mkArithSub(q, mkIntNum(1)), q)
        }

    private fun mkIntFloorMod(
        x: KExpr<KIntSort>,
        y: KExpr<KIntSort>,
    ): KExpr<KIntSort> =
        with(ctx) {
            val r = mkIntMod(x, y)
            mkIte(isFloorCorrectionNeeded(y, r), mkArithAdd(r, y), r)
        }

    private fun mkIntCeilDiv(
        x: KExpr<KIntSort>,
        y: KExpr<KIntSort>,
    ): KExpr<KIntSort> =
        with(ctx) {
            val zero = mkIntNum(0)
            val q = mkArithDiv(x, y)
            val r = mkIntMod(x, y)
            mkIte(mkAnd(mkArithGt(y, zero), r neq zero), mkArithAdd(q, mkIntNum(1)), q)
        }

    override fun <Sort : KBvSort> transform(expr: TvmMultiplication<Sort>): UExpr<Sort> =
        transformExprAfterTransformedBv2Int(
            expr = expr,
            dependency0 = expr.lhs,
            dependency1 = expr.rhs,
            preprocessMode = NORMALIZED_SIGNED,
            postRewriteMode = NORMALIZED_SIGNED,
        ) { arg0: KExpr<KIntSort>, arg1: KExpr<KIntSort> ->
            ctx.mkArithMul(arg0, arg1)
        }

    override fun <Sort : KBvSort> transform(expr: TvmSignedModulo<Sort>): UExpr<Sort> =
        transformExprAfterTransformedBv2Int(
            expr = expr,
            dependency0 = expr.lhs,
            dependency1 = expr.rhs,
            preprocessMode = NORMALIZED_SIGNED,
            postRewriteMode = NORMALIZED_SIGNED,
        ) { arg0: KExpr<KIntSort>, arg1: KExpr<KIntSort> ->
            mkIntFloorMod(arg0, arg1)
        }

    override fun transform(expr: TvmSymbolicHashSymbol): UExpr<UBvSort> {
        error("Should be removed by now")
    }

    override fun transform(expr: TvmConstantHashSymbol): UExpr<UBvSort> {
        error("Should be removed by now")
    }

    override fun transform(expr: TsaAccountIdSymbol): UExpr<UBvSort> {
        error("Should be removed by now")
    }
}
