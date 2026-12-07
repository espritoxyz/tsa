package org.usvm.machine

import io.ksmt.expr.KExpr
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.yices.KYicesSolver
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KBvSort
import io.ksmt.utils.uncheckedCast
import java.math.BigInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Checks the shape and solver equivalence of comparisons involving zero-extensions. */
class TvmContextComparisonSimplificationTest {
    private val options = TvmOptions()
    private val components = TvmComponents(options)
    private val ctx = TvmContext(options, components)

    @AfterTest
    fun close() {
        components.close()
    }

    private val innerBits = 8
    private val extension = 24

    private fun zeroExtended(): KExpr<KBvSort> =
        with(ctx) {
            mkBvZeroExtensionExpr(extension, mkConst("x", mkBvSort(innerBits.toUInt())))
        }

    private fun const(value: Long): KExpr<KBvSort> =
        with(ctx) {
            mkBv(BigInteger.valueOf(value), (innerBits + extension).toUInt()).uncheckedCast()
        }

    /** Values around the bounds of `[0, 2^8 - 1]` and the signed range of the outer sort. */
    private val values =
        listOf(Int.MIN_VALUE.toLong(), -1000, -1, 0, 1, 100, 254, 255, 256, 1000, Int.MAX_VALUE.toLong())

    @Test
    fun constLessOrEqualZeroExtension() {
        for (c in values) {
            val folded =
                when {
                    c <= 0 -> true
                    c > 255 -> false
                    else -> null
                }
            check(ctx.mkBvSignedLessOrEqualExpr(const(c), zeroExtended()), folded, "$c <= zext(x)")
        }
    }

    @Test
    fun zeroExtensionLessOrEqualConst() {
        for (c in values) {
            val folded =
                when {
                    c >= 255 -> true
                    c < 0 -> false
                    else -> null
                }
            check(ctx.mkBvSignedLessOrEqualExpr(zeroExtended(), const(c)), folded, "zext(x) <= $c")
        }
    }

    @Test
    fun signedComparisonOfZeroExtensionsUsesNarrowUnsignedOperands() {
        with(ctx) {
            for ((operandBits, extendedBits) in listOf(1 to 2, 8 to 32, 256 to 1023)) {
                val sort = mkBvSort(operandBits.toUInt())
                val x = mkConst("x$operandBits", sort)
                val y = mkConst("y$operandBits", sort)
                val extendedX = mkBvZeroExtensionExpr(extendedBits - operandBits, x)
                val extendedY = mkBvZeroExtensionExpr(extendedBits - operandBits, y)
                val simplified = mkBvSignedLessOrEqualExpr(extendedX, extendedY)
                val description = "$operandBits-bit operands extended to $extendedBits bits"

                assertEquals(mkBvUnsignedLessOrEqualExpr(x, y), simplified, description)
                checkEquivalent(simplified, rawSle(extendedX, extendedY), description)
            }
        }
    }

    @Test
    fun equalityWithZeroExtensionUsesNarrowOperandOrFoldsToFalse() {
        with(ctx) {
            val x = mkConst("x", mkBvSort(innerBits.toUInt()))
            val extended = zeroExtended()
            for (c in values) {
                val wideConstant = const(c)
                val expected = if (c in 0L..255L) mkEq(mkBv(c.toBigInteger(), x.sort), x) else falseExpr
                // Mutual unsigned comparison is equality and bypasses the new equality rule.
                val reference =
                    mkAnd(
                        mkBvUnsignedLessOrEqualExpr(wideConstant, extended),
                        mkBvUnsignedLessOrEqualExpr(extended, wideConstant),
                    )
                for ((lhs, rhs) in listOf(wideConstant to extended, extended to wideConstant)) {
                    val description = "$lhs == $rhs"
                    val simplified = mkEq(lhs, rhs)
                    assertEquals(expected, simplified, description)
                    checkEquivalent(simplified, reference, description)
                }
            }
        }
    }

    @Test
    fun cellLengthBoundUsesNarrowUnsignedComparison() {
        with(ctx) {
            val length = mkConst("length", mkBvSort(10u))
            val wideLength = mkBvZeroExtensionExpr(22, length)
            val offset = mkBv(514, wideLength.sort)
            val maxLength = mkBv(1023, wideLength.sort)
            val sum = mkBvAddExprNoSimplify(wideLength, offset)
            val simplified = mkBvSignedLessOrEqualExpr(sum, maxLength)
            assertEquals(mkBvUnsignedLessOrEqualExpr(length, mkBv(509, length.sort)), simplified)
            checkEquivalent(simplified, rawSle(sum, maxLength), "cell length with constant offset")
        }
    }

    @Test
    fun cellLengthBoundDoesNotFoldReversedOrOverflowingComparisons() {
        with(ctx) {
            val length = mkConst("length4", mkBvSort(4u))
            val extended = mkBvZeroExtensionExpr(4, length)
            val sort = extended.sort
            val sum = mkBvAddExprNoSimplify(mkBv(120, sort), extended)
            val bound = mkBv(125, sort)
            checkEquivalent(mkBvSignedLessOrEqualExpr(sum, bound), rawSle(sum, bound), "signed sum may wrap")

            val safeSum = mkBvAddExprNoSimplify(extended, mkBv(1, sort))
            val lowerBound = mkBv(5, sort)
            checkEquivalent(
                mkBvSignedLessOrEqualExpr(lowerBound, safeSum),
                rawSle(lowerBound, safeSum),
                "constant is a lower bound",
            )
        }
    }

    @Test
    fun derivedComparisons() {
        with(ctx) {
            // `<`, `>`, `>=` are built from `<=`
            for (c in values) {
                check(mkBvSignedLessExpr(const(c), zeroExtended()), null, "$c < zext(x)", requireFolding = false)
                check(mkBvSignedGreaterExpr(const(c), zeroExtended()), null, "$c > zext(x)", requireFolding = false)
                check(
                    mkBvSignedGreaterOrEqualExpr(const(c), zeroExtended()),
                    null,
                    "$c >= zext(x)",
                    requireFolding = false,
                )
            }
        }
    }

    /**
     * Checks that [simplified] is equivalent to the same comparison built without simplifications,
     * and, if [folded] is not null, that it was folded to this constant.
     */
    private fun check(
        simplified: KExpr<KBoolSort>,
        folded: Boolean?,
        description: String,
        requireFolding: Boolean = true,
    ) {
        with(ctx) {
            if (requireFolding && folded != null) {
                assertEquals(if (folded) trueExpr else falseExpr, simplified, "$description must be folded")
            }

            checkEquivalent(simplified, reference(description), description)
        }
    }

    private fun checkEquivalent(
        simplified: KExpr<KBoolSort>,
        reference: KExpr<KBoolSort>,
        description: String,
    ) = with(ctx) {
        KYicesSolver(this).use { solver ->
            solver.assert(mkNot(mkEq(simplified, reference)))
            assertEquals(KSolverStatus.UNSAT, solver.check(10.seconds), "$description: wrong simplification")
        }
    }

    /** The same comparison built from raw ksmt expressions, bypassing [TvmContext] simplifications. */
    private fun reference(description: String): KExpr<KBoolSort> =
        with(ctx) {
            val c = BigInteger(description.split(" ").first { it.toBigIntegerOrNull() != null })
            val x = mkConst("x", mkBvSort(innerBits.toUInt()))
            val ext: KExpr<KBvSort> = rawZeroExtension(x)
            val k: KExpr<KBvSort> = mkBv(c, (innerBits + extension).toUInt()).uncheckedCast()
            val constFirst = description.startsWith(c.toString())
            val (lhs, rhs) = if (constFirst) k to ext else ext to k
            when {
                " <= " in description -> rawSle(lhs, rhs)
                " < " in description -> mkAnd(rawSle(lhs, rhs), mkNot(mkEq(lhs, rhs)))
                " >= " in description -> rawSle(rhs, lhs)
                " > " in description -> mkAnd(rawSle(rhs, lhs), mkNot(mkEq(lhs, rhs)))
                else -> error("Unexpected description $description")
            }
        }

    private fun rawZeroExtension(x: KExpr<KBvSort>): KExpr<KBvSort> =
        // `x` is a constant symbol, so the zero extension is not simplified
        ctx.mkBvZeroExtensionExpr(extension, x)

    private fun rawSle(
        lhs: KExpr<KBvSort>,
        rhs: KExpr<KBvSort>,
    ): KExpr<KBoolSort> =
        // signed `<=` via the sign-flipped unsigned comparison, so that the TvmContext rule is not applied
        with(ctx) {
            val signBit = mkBv(BigInteger.ONE.shiftLeft(lhs.sort.sizeBits.toInt() - 1), lhs.sort)
            mkBvUnsignedLessOrEqualExpr(mkBvXorExpr(lhs, signBit), mkBvXorExpr(rhs, signBit))
        }
}
