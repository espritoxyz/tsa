package org.usvm.machine.postprocess

import io.ksmt.expr.KAndExpr
import io.ksmt.expr.KBitVecValue
import io.ksmt.expr.KBvConcatExpr
import io.ksmt.expr.KBvExtractExpr
import io.ksmt.expr.KBvLogicalShiftRightExpr
import io.ksmt.expr.KBvZeroExtensionExpr
import io.ksmt.expr.KEqExpr
import io.ksmt.expr.KInterpretedValue
import io.ksmt.expr.KIteExpr
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KBvSort
import io.ksmt.utils.BvUtils.toBigIntegerUnsigned
import io.ksmt.utils.uncheckedCast
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapAddress
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UMockSymbol
import org.usvm.USort
import org.usvm.collection.field.UInputFieldReading
import org.usvm.isStaticHeapRef
import org.usvm.machine.TvmContext
import org.usvm.machine.state.hash.TvmSymbolicHashSymbol
import org.usvm.memory.UPinpointUpdateNode
import java.math.BigInteger

/** A free value of the path constraints that can be replaced by a constant. */
sealed interface FixationAtomKey {
    data class Mock(
        val symbol: UMockSymbol<*>,
    ) : FixationAtomKey

    data class InputField(
        val field: Any?,
        val sort: USort,
        val address: UConcreteHeapAddress,
    ) : FixationAtomKey
}

/** [atom] (an expression that reads a free value) is equal to a constant on some of its bits. */
sealed interface AtomFixation {
    val key: FixationAtomKey
    val atom: UExpr<*>

    fun toConstraint(ctx: TvmContext): UBoolExpr
}

class BoolAtomFixation(
    override val key: FixationAtomKey,
    override val atom: UExpr<KBoolSort>,
    val value: Boolean,
) : AtomFixation {
    override fun toConstraint(ctx: TvmContext): UBoolExpr = with(ctx) { atom eq mkBool(value) }
}

/** Bits from [high] down to [low] of [atom] are equal to [value]. */
class BitsAtomFixation(
    override val key: FixationAtomKey,
    override val atom: UExpr<KBvSort>,
    val high: Int,
    val low: Int,
    val value: BigInteger,
) : AtomFixation {
    override fun toConstraint(ctx: TvmContext): UBoolExpr =
        with(ctx) {
            val width = high - low + 1
            val bits =
                if (low == 0 && width.toUInt() == atom.sort.sizeBits) {
                    atom
                } else {
                    mkBvExtractExpr(high, low, atom)
                }
            bits eq mkBv(value, width.toUInt())
        }
}

/**
 * The result of fixing values from a model: [fixations] say that some bits of free values are constants,
 * and [residual] holds the fixing constraints that cannot be expressed that way. Together they are equivalent to
 * [originalConstraints], the fixing constraints as they were built.
 */
class FixationResult(
    val fixations: PersistentList<AtomFixation> = persistentListOf(),
    val residual: PersistentList<UBoolExpr> = persistentListOf(),
    val originalConstraints: PersistentList<UBoolExpr> = persistentListOf(),
) {
    infix fun and(other: FixationResult): FixationResult =
        FixationResult(
            fixations.addAll(other.fixations),
            residual.addAll(other.residual),
            originalConstraints.addAll(other.originalConstraints),
        )

    infix fun and(constraint: UBoolExpr): FixationResult =
        if (constraint == constraint.ctx.trueExpr) {
            this
        } else {
            FixationResult(fixations, residual.add(constraint), originalConstraints.add(constraint))
        }

    /** The fixing constraints in the form they were built. */
    fun toConstraint(ctx: TvmContext): UBoolExpr = ctx.mkAnd(originalConstraints)

    companion object {
        val EMPTY = FixationResult()

        fun residual(constraint: UBoolExpr): FixationResult = EMPTY and constraint
    }
}

fun List<FixationResult>.combine(): FixationResult = fold(FixationResult.EMPTY) { acc, result -> acc and result }

/**
 * Fixation `[symbolic] == [concrete]` for a constant [concrete]. The bits of [symbolic] that come directly from
 * free values (through extracts, concatenations, zero extensions and constant logical shifts) become
 * [AtomFixation]s; any other form is kept as a residual constraint.
 */
fun <Sort : USort> TvmContext.fixationOf(
    symbolic: UExpr<Sort>,
    concrete: UExpr<Sort>,
): FixationResult {
    val collector = BitFixationCollector()
    val isDecomposed =
        when {
            concrete is KBitVecValue<*> && symbolic.sort is KBvSort -> {
                val width = (symbolic.sort as KBvSort).sizeBits.toInt()
                collector.collect(symbolic.uncheckedCast(), width - 1, 0, concrete.toBigIntegerUnsigned())
            }

            concrete == trueExpr || concrete == falseExpr -> {
                atomKey(symbolic)?.let { key ->
                    collector.fixations += BoolAtomFixation(key, symbolic.uncheckedCast(), concrete == trueExpr)
                } != null
            }

            else -> {
                false
            }
        }
    val original = symbolic eq concrete
    return when {
        original == trueExpr -> {
            FixationResult.EMPTY
        }

        isDecomposed -> {
            FixationResult(
                persistentListOf<AtomFixation>().addAll(collector.fixations),
                persistentListOf<UBoolExpr>().addAll(collector.residual),
                persistentListOf(original),
            )
        }

        else -> {
            FixationResult.residual(original)
        }
    }
}

/**
 * Fixations in [constraint], a conjunction of equalities of expressions to constants (like the guards built
 * while reading a value from the model); the other conjuncts are kept as residual constraints.
 */
fun TvmContext.fixationOfConstraint(constraint: UBoolExpr): FixationResult {
    if (constraint == trueExpr) {
        return FixationResult.EMPTY
    }
    val decomposed = decomposeConstraint(constraint)
    return FixationResult(decomposed.fixations, decomposed.residual, persistentListOf(constraint))
}

private fun TvmContext.decomposeConstraint(constraint: UBoolExpr): FixationResult =
    when {
        constraint == trueExpr -> {
            FixationResult.EMPTY
        }

        constraint is KAndExpr -> {
            constraint.args.map { decomposeConstraint(it) }.combine()
        }

        constraint is KEqExpr<*> && constraint.rhs is KInterpretedValue<*> -> {
            fixationOf(constraint.lhs.uncheckedCast<_, UExpr<USort>>(), constraint.rhs.uncheckedCast())
        }

        constraint is KEqExpr<*> && constraint.lhs is KInterpretedValue<*> -> {
            fixationOf(constraint.rhs.uncheckedCast<_, UExpr<USort>>(), constraint.lhs.uncheckedCast())
        }

        constraint is UMockSymbol<*> || constraint is UInputFieldReading<*, *> -> {
            fixationOf(constraint, trueExpr)
        }

        else -> {
            FixationResult.residual(constraint)
        }
    }

/**
 * Splits `bits high..low of expr == value` into fixations of atoms and residual constraints
 * (the conditions of `ite`s with a constant branch). [collect] returns false if the expression has another form,
 * or if the equality is trivially false.
 */
private class BitFixationCollector {
    val fixations = mutableListOf<AtomFixation>()
    val residual = mutableListOf<UBoolExpr>()

    fun collect(
        expr: UExpr<KBvSort>,
        high: Int,
        low: Int,
        value: BigInteger,
    ): Boolean =
        when (expr) {
            is KBitVecValue<*> -> {
                constantBits(expr, high, low) == value
            }

            is KBvExtractExpr -> {
                collect(expr.value, high + expr.low, low + expr.low, value)
            }

            is KBvConcatExpr -> {
                collectFromParts(
                    expr.arg0,
                    expr.arg1,
                    expr.arg1.sort.sizeBits
                        .toInt(),
                    high,
                    low,
                    value,
                )
            }

            is KBvZeroExtensionExpr -> {
                collectFromShiftedArg(
                    expr.value,
                    expr.value.sort.sizeBits
                        .toInt(),
                    shift = 0,
                    high,
                    low,
                    value,
                )
            }

            is KBvLogicalShiftRightExpr -> {
                // bit i of the result is bit (i + shift) of the argument, or zero above the argument
                val shift = (expr.shift as? KBitVecValue<*>)?.toBigIntegerUnsigned()
                val argWidth =
                    expr.arg.sort.sizeBits
                        .toInt()
                when {
                    shift == null -> false
                    shift >= argWidth.toBigInteger() -> value.signum() == 0
                    else -> collectFromShiftedArg(expr.arg, argWidth - shift.toInt(), shift.toInt(), high, low, value)
                }
            }

            is KIteExpr<*> -> {
                collectFromIte(expr.uncheckedCast(), high, low, value)
            }

            else -> {
                val key = atomKey(expr)
                key?.let { fixations += BitsAtomFixation(it, expr, high, low, value) } != null
            }
        }

    // `ite(c, a, b) == v` with a constant `a != v` is `!c && b == v` (and symmetrically)
    private fun collectFromIte(
        expr: KIteExpr<KBvSort>,
        high: Int,
        low: Int,
        value: BigInteger,
    ): Boolean {
        val trueBranch = expr.trueBranch
        val falseBranch = expr.falseBranch
        return when {
            trueBranch is KBitVecValue<*> && constantBits(trueBranch, high, low) != value -> {
                residual += expr.ctx.mkNot(expr.condition)
                collect(falseBranch, high, low, value)
            }

            falseBranch is KBitVecValue<*> && constantBits(falseBranch, high, low) != value -> {
                residual += expr.condition
                collect(trueBranch, high, low, value)
            }

            else -> {
                false
            }
        }
    }

    private fun collectFromParts(
        highPart: UExpr<KBvSort>,
        lowPart: UExpr<KBvSort>,
        lowWidth: Int,
        high: Int,
        low: Int,
        value: BigInteger,
    ): Boolean {
        if (low < lowWidth) {
            val lowPartHigh = minOf(high, lowWidth - 1)
            if (!collect(lowPart, lowPartHigh, low, value.and(mask(lowPartHigh - low + 1)))) {
                return false
            }
        }
        if (high >= lowWidth) {
            val highPartLow = maxOf(low, lowWidth)
            if (!collect(highPart, high - lowWidth, highPartLow - lowWidth, value.shiftRight(highPartLow - low))) {
                return false
            }
        }
        return true
    }

    /**
     * Bit `i` of the expression is bit `i + [shift]` of [arg] for `i < [visibleWidth]` and zero above it
     * (a zero extension or a logical right shift by a constant).
     */
    private fun collectFromShiftedArg(
        arg: UExpr<KBvSort>,
        visibleWidth: Int,
        shift: Int,
        high: Int,
        low: Int,
        value: BigInteger,
    ): Boolean {
        if (high >= visibleWidth) {
            val firstZeroBit = maxOf(visibleWidth, low)
            if (value.shiftRight(firstZeroBit - low).signum() != 0) {
                return false
            }
        }
        if (low >= visibleWidth) {
            return true
        }
        val argHigh = minOf(high, visibleWidth - 1)
        return collect(arg, argHigh + shift, low + shift, value.and(mask(argHigh - low + 1)))
    }

    private fun constantBits(
        expr: KBitVecValue<*>,
        high: Int,
        low: Int,
    ): BigInteger = expr.toBigIntegerUnsigned().shiftRight(low).and(mask(high - low + 1))
}

private fun mask(width: Int): BigInteger = BigInteger.ONE.shiftLeft(width) - BigInteger.ONE

internal fun atomKey(expr: UExpr<*>): FixationAtomKey? =
    when (expr) {
        is UMockSymbol<*> -> FixationAtomKey.Mock(expr)
        is TvmSymbolicHashSymbol -> FixationAtomKey.Mock(expr.fallbackExpr)
        is UInputFieldReading<*, *> -> inputFieldKey(expr)
        else -> null
    }

/**
 * The key of an input field reading that returns the initial value of the field: the address is a static
 * (input) reference, and no write to the collection hits it.
 */
private fun inputFieldKey(expr: UInputFieldReading<*, *>): FixationAtomKey.InputField? {
    val address = expr.address
    if (!isStaticHeapRef(address)) {
        return null
    }
    for (update in expr.collection.updates) {
        val updatedRef = (update as? UPinpointUpdateNode<*, *>)?.key as? UConcreteHeapRef ?: return null
        if (updatedRef.address == address.address) {
            return null
        }
    }
    val collectionId = expr.collection.collectionId
    return FixationAtomKey.InputField(collectionId.field, collectionId.sort, address.address)
}
