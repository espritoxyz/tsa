package org.usvm.machine.intblast

import io.ksmt.cache.hash
import io.ksmt.cache.structurallyEqual
import io.ksmt.expr.KExpr
import io.ksmt.expr.printer.ExpressionPrinter
import io.ksmt.expr.transformer.KTransformerBase
import org.usvm.UBvSort
import org.usvm.UExpr
import org.usvm.USymbol
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmContext.Companion.tctx

/**
 * Rounding of the signed division in TVM.
 */
enum class TvmDivisionRounding {
    /** Rounding towards -infinity, as in `DIV`, `MULDIV`, `RSHIFT`. */
    FLOOR,

    /** Rounding towards +infinity, as in `DIVC`, `MULDIVC`, `LSHIFTDIVC`, `RSHIFTC`. */
    CEIL,

    /** Rounding to the nearest integer, halves are rounded up (towards +infinity), as in `DIVR`, `MULDIVR`, `RSHIFTR`. */
    NEAREST,
}

/**
 * Signed division `lhs / rhs` with [rounding].
 *
 * It is a symbol (and not an expression built from `bvsdiv`/`bvsmod`), so that the constraints with it
 * can be int-blasted: [TvmBv2IntRewriter] encodes it with integer division,
 * while for the bit-vector solver it is lowered by [transformToBv].
 *
 * The result is computed in the same sort as the arguments; the caller is responsible for the overflow checks.
 */
class TvmSignedDivision<Sort : UBvSort>(
    ctx: TvmContext,
    val lhs: UExpr<Sort>,
    val rhs: UExpr<Sort>,
    val rounding: TvmDivisionRounding,
    override val sort: Sort,
) : USymbol<Sort>(ctx) {
    override fun accept(transformer: KTransformerBase): KExpr<Sort> {
        require(transformer is TvmTransformer) {
            "Unexpected transformer: $transformer"
        }
        return transformer.transform(this)
    }

    override fun print(printer: ExpressionPrinter) {
        printer.append("tvm_signed_div")
        if (rounding != TvmDivisionRounding.FLOOR) {
            printer.append("_${rounding.name.lowercase()}")
        }
        printer.append("(")
        printer.append(lhs)
        printer.append(" / ")
        printer.append(rhs)
        printer.append(")")
    }

    override fun internEquals(other: Any): Boolean =
        structurallyEqual(
            other,
            { lhs },
            { rhs },
            { rounding },
        )

    override fun internHashCode(): Int = hash(lhs, rhs, rounding)

    init {
        check(lhs.sort == rhs.sort) {
            "Incompatible sorts"
        }
    }

    fun transformToBv(transformArg: (UExpr<Sort>) -> UExpr<Sort>): UExpr<Sort> {
        val x = transformArg(lhs)
        val y = transformArg(rhs)
        return transformToBv(x, y, rounding)
    }

    companion object {
        fun <Sort : UBvSort> transformToBv(
            x: UExpr<Sort>,
            y: UExpr<Sort>,
            rounding: TvmDivisionRounding,
        ): UExpr<Sort> =
            when (rounding) {
                TvmDivisionRounding.FLOOR -> floorDivBv(x, y)
                TvmDivisionRounding.CEIL -> ceilDivBv(x, y)
                TvmDivisionRounding.NEAREST -> nearestDivBv(x, y)
            }

        private fun <Sort : UBvSort> floorDivBv(
            x: UExpr<Sort>,
            y: UExpr<Sort>,
        ): UExpr<Sort> =
            with(x.ctx.tctx()) {
                val zero = zeroValue.signExtendToSort(x.sort)
                val minusOne = minusOneValue.signExtendToSort(x.sort)

                // the truncated quotient must be decreased iff the exact quotient is negative and not integer
                val isNegative = mkBvSignedLessExpr(x, zero) xor mkBvSignedLessExpr(y, zero)
                val computedDiv = mkBvSignedDivExpr(x, y)
                val computedMod = mkBvSignedModExpr(x, y)
                val needToCorrect = isNegative and (computedMod neq zero)

                mkIte(
                    needToCorrect,
                    trueBranch = { mkBvAddExpr(computedDiv, minusOne) },
                    falseBranch = { computedDiv },
                )
            }

        private fun <Sort : UBvSort> ceilDivBv(
            x: UExpr<Sort>,
            y: UExpr<Sort>,
        ): UExpr<Sort> =
            with(x.ctx.tctx()) {
                val zero = zeroValue.signExtendToSort(x.sort)
                val one = oneValue.signExtendToSort(x.sort)

                // the truncated quotient must be increased iff the exact quotient is positive and not integer
                val isPositive = mkBvSignedLessExpr(x, zero) eq mkBvSignedLessExpr(y, zero)
                val computedDiv = mkBvSignedDivExpr(x, y)
                val computedMod = mkBvSignedModExpr(x, y)
                val needToCorrect = isPositive and (computedMod neq zero)

                mkIte(
                    needToCorrect,
                    trueBranch = { mkBvAddExpr(computedDiv, one) },
                    falseBranch = { computedDiv },
                )
            }

        /**
         * round(x / y) with halves rounded towards +infinity = floor((2x + y) / 2y).
         *
         * Computed in a sort that is 2 bits wider, so that `2x + y` and `2y` do not overflow.
         * If the result does not fit into [Sort] (only `MIN / -1`), the value is irrelevant:
         * the caller throws an integer overflow in this case.
         */
        private fun <Sort : UBvSort> nearestDivBv(
            x: UExpr<Sort>,
            y: UExpr<Sort>,
        ): UExpr<Sort> =
            with(x.ctx.tctx()) {
                val wideSort = mkBvSort(x.sort.sizeBits + 2u)
                val wideX = x.signExtendToSort(wideSort)
                val wideY = y.signExtendToSort(wideSort)
                val wideTwo = twoValue.signExtendToSort(wideSort)

                val numerator = mkBvAddExpr(mkBvMulExpr(wideTwo, wideX), wideY)
                val denominator = mkBvMulExpr(wideTwo, wideY)

                floorDivBv(numerator, denominator).extractToSort(x.sort)
            }
    }
}

class TvmSignedModulo<Sort : UBvSort>(
    ctx: TvmContext,
    val lhs: UExpr<Sort>,
    val rhs: UExpr<Sort>,
    override val sort: Sort,
) : USymbol<Sort>(ctx) {
    override fun accept(transformer: KTransformerBase): KExpr<Sort> {
        require(transformer is TvmTransformer) {
            "Unexpected transformer: $transformer"
        }
        return transformer.transform(this)
    }

    override fun print(printer: ExpressionPrinter) {
        printer.append("tvm_signed_mod")
        printer.append("(")
        printer.append(lhs)
        printer.append(" % ")
        printer.append(rhs)
        printer.append(")")
    }

    override fun internEquals(other: Any): Boolean =
        structurallyEqual(
            other,
            { lhs },
            { rhs },
        )

    override fun internHashCode(): Int = hash(lhs, rhs)

    init {
        check(lhs.sort == rhs.sort) {
            "Incompatible sorts"
        }
    }

    fun transformToBv(transformArg: (UExpr<Sort>) -> UExpr<Sort>): UExpr<Sort> {
        val x = transformArg(lhs)
        val y = transformArg(rhs)
        return transformToBv(x, y)
    }

    companion object {
        fun <Sort : UBvSort> transformToBv(
            x: UExpr<Sort>,
            y: UExpr<Sort>,
        ): UExpr<Sort> =
            with(x.ctx.tctx()) {
                mkBvSignedModExpr(x, y)
            }
    }
}

class TvmMultiplication<Sort : UBvSort>(
    ctx: TvmContext,
    val lhs: UExpr<Sort>,
    val rhs: UExpr<Sort>,
    override val sort: Sort,
) : USymbol<Sort>(ctx) {
    override fun accept(transformer: KTransformerBase): KExpr<Sort> {
        require(transformer is TvmTransformer) {
            "Unexpected transformer: $transformer"
        }
        return transformer.transform(this)
    }

    override fun print(printer: ExpressionPrinter) {
        printer.append("tvm_mul")
        printer.append("(")
        printer.append(lhs)
        printer.append(" * ")
        printer.append(rhs)
        printer.append(")")
    }

    override fun internEquals(other: Any): Boolean =
        structurallyEqual(
            other,
            { lhs },
            { rhs },
        )

    override fun internHashCode(): Int = hash(lhs, rhs)

    init {
        check(lhs.sort == rhs.sort) {
            "Incompatible sorts"
        }
    }

    fun transformToBv(transformArg: (UExpr<Sort>) -> UExpr<Sort>): UExpr<Sort> {
        val x = transformArg(lhs)
        val y = transformArg(rhs)
        return transformToBv(x, y)
    }

    companion object {
        fun <Sort : UBvSort> transformToBv(
            x: UExpr<Sort>,
            y: UExpr<Sort>,
        ): UExpr<Sort> =
            with(x.ctx.tctx()) {
                return mkBvMulExpr(x, y)
            }
    }
}
