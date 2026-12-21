package org.usvm.machine.slicing

import io.ksmt.expr.KBitVecValue
import io.ksmt.expr.KBvConcatExpr
import io.ksmt.expr.KBvExtractExpr
import io.ksmt.expr.KBvLogicalShiftRightExpr
import io.ksmt.expr.KBvShiftLeftExpr
import io.ksmt.expr.KBvSignExtensionExpr
import io.ksmt.expr.KBvZeroExtensionExpr
import io.ksmt.expr.KExpr
import io.ksmt.sort.KBvSort
import io.ksmt.utils.BvUtils.toBigIntegerUnsigned
import io.ksmt.utils.uncheckedCast
import org.usvm.UAddressSort
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UConcreteHeapAddress
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UIndexedMethodReturnValue
import org.usvm.UIsSubtypeExpr
import org.usvm.UIsSupertypeExpr
import org.usvm.UNullRef
import org.usvm.USort
import org.usvm.UTrackedSymbol
import org.usvm.collection.field.UInputFieldReading
import org.usvm.machine.TvmContext
import org.usvm.machine.fields.TvmCellDataFieldManager
import org.usvm.machine.intblast.TvmMultiplication
import org.usvm.machine.intblast.TvmSignedDivision
import org.usvm.machine.intblast.TvmSignedModulo
import org.usvm.machine.intblast.TvmTransformer
import org.usvm.machine.state.TsaAccountIdSymbol
import org.usvm.machine.state.hash.DefaultUExprTransformer
import org.usvm.machine.state.hash.TvmConstantHashSymbol
import org.usvm.machine.state.hash.TvmSymbolicHashSymbol
import org.usvm.machine.state.hash.transformDefault
import org.usvm.machine.types.TvmType
import java.math.BigInteger

/**
 * A reading of cell data that a query can replace by parts: at a concrete address and without writes over it.
 * Other readings keep the data of their cells whole.
 */
internal fun UInputFieldReading<*, *>.isSplittableCellDataReading(): Boolean =
    address is UConcreteHeapRef && !collection.updates.any()

/** The [bits] of the data of a cell that a query replaces by the solver constant [symbol]. */
class TvmCellDataPart(
    val bits: IntRange,
    val symbol: UTrackedSymbol<KBvSort>,
)

/**
 * Splits the data of a cell, read in a query at [ranges] of bits, into disjoint parts: the bits covered by the
 * same set of ranges form one part, so every range is a union of parts.
 */
internal fun TvmContext.cellDataParts(
    address: UConcreteHeapAddress,
    ranges: Collection<IntRange>,
): List<TvmCellDataPart> {
    val bounds = ranges.flatMap { listOf(it.first, it.last + 1) }.toSortedSet().toList()
    return bounds.zipWithNext().mapNotNull { (low, end) ->
        val bits = low until end
        if (ranges.none { bits.first in it }) {
            return@mapNotNull null
        }
        val sort = mkBvSort(bits.count().toUInt())
        TvmCellDataPart(bits, mkTrackedSymbol(sort, "cell_data_${address}_${bits.first}_${bits.last}"))
    }
}

/**
 * Rewrites extracts of cell data at constant positions into concatenations of the solver constants of
 * [parts] (by cell address), so that the solver reasons only about the bits a query reads. A reading of a cell
 * without parts stays as it is: then no reading of that cell in the query is replaced.
 */
internal class TvmCellDataSplitter(
    ctx: TvmContext,
    private val parts: Map<UConcreteHeapAddress, List<TvmCellDataPart>>,
) : DefaultUExprTransformer(ctx),
    TvmTransformer {
    private val builder =
        object : CellDataBitsBuilder<KExpr<KBvSort>> {
            override fun data(
                reading: UInputFieldReading<*, *>,
                bits: IntRange,
            ): KExpr<KBvSort> {
                val cellParts =
                    (reading.address as? UConcreteHeapRef)
                        ?.takeIf { reading.isSplittableCellDataReading() }
                        ?.let { parts[it.address] }
                        ?: return ctx.mkBvExtractExpr(bits.last, bits.first, reading.uncheckedCast<_, KExpr<KBvSort>>())
                val covering = cellParts.filter { it.bits.first >= bits.first && it.bits.last <= bits.last }
                check(covering.sumOf { it.bits.count() } == bits.count()) {
                    "Bits $bits of cell data are not a union of its parts"
                }
                return covering.map { it.symbol as KExpr<KBvSort> }.reduce {
                    low,
                    high,
                    ->
                    ctx.mkBvConcatExpr(high, low)
                }
            }

            override fun constant(
                value: KBitVecValue<*>,
                bits: IntRange,
            ): KExpr<KBvSort> = ctx.mkBvExtractExpr(bits.last, bits.first, value.uncheckedCast<_, KExpr<KBvSort>>())

            override fun zeros(width: Int): KExpr<KBvSort> = ctx.mkBv(0, width.toUInt()).uncheckedCast()

            override fun concat(
                high: KExpr<KBvSort>,
                low: KExpr<KBvSort>,
            ): KExpr<KBvSort> = ctx.mkBvConcatExpr(high, low)

            override fun signExtend(
                value: KExpr<KBvSort>,
                extension: Int,
            ): KExpr<KBvSort> = ctx.mkBvSignExtensionExpr(extension, value)
        }

    override fun transform(expr: KBvExtractExpr): KExpr<KBvSort> =
        expr.buildFromCellDataBits(builder) ?: super<DefaultUExprTransformer>.transform(expr)

    override fun <Method, Sort : USort> transform(expr: UIndexedMethodReturnValue<Method, Sort>): UExpr<Sort> = expr

    override fun transform(expr: UIsSubtypeExpr<TvmType>): UBoolExpr = expr

    override fun transform(expr: UIsSupertypeExpr<TvmType>): UBoolExpr = expr

    override fun transform(expr: UNullRef): UExpr<UAddressSort> = expr

    override fun <Sort : KBvSort> transform(expr: TvmSignedDivision<Sort>): UExpr<Sort> = transformDefault(expr)

    override fun <Sort : KBvSort> transform(expr: TvmMultiplication<Sort>): UExpr<Sort> = transformDefault(expr)

    override fun <Sort : KBvSort> transform(expr: TvmSignedModulo<Sort>): UExpr<Sort> = transformDefault(expr)

    // their cell data readings keep the data of the cells whole (see the collector of symbol keys)
    override fun transform(expr: TvmSymbolicHashSymbol): UExpr<UBvSort> = expr

    override fun transform(expr: TvmConstantHashSymbol): UExpr<UBvSort> = expr

    override fun transform(expr: TsaAccountIdSymbol): UExpr<UBvSort> = expr
}

/**
 * Builds the value of an `extract` over cell data from the bits it takes. The bits of a value are numbered from
 * the lowest one, and every range passed to the builder is not empty.
 */
internal interface CellDataBitsBuilder<R> {
    /** The [bits] of the cell data that [reading] reads; `null` gives up the whole build. */
    fun data(
        reading: UInputFieldReading<*, *>,
        bits: IntRange,
    ): R?

    fun constant(
        value: KBitVecValue<*>,
        bits: IntRange,
    ): R

    fun zeros(width: Int): R

    fun concat(
        high: R,
        low: R,
    ): R

    fun signExtend(
        value: R,
        extension: Int,
    ): R
}

/**
 * Builds this `extract` with [builder] if it takes bits of cell data at constant positions: through extracts,
 * shifts by constants, extensions and concatenations with constants. Returns `null` for any other expression.
 */
internal fun <R> KBvExtractExpr.buildFromCellDataBits(builder: CellDataBitsBuilder<R>): R? =
    bitsOf(value, low..high, builder)

private fun <R> bitsOf(
    expr: KExpr<*>,
    bits: IntRange,
    builder: CellDataBitsBuilder<R>,
): R? =
    when (expr) {
        is UInputFieldReading<*, *> -> {
            if (TvmCellDataFieldManager.isCellDataReading(expr)) builder.data(expr, bits) else null
        }

        is KBitVecValue<*> -> builder.constant(expr, bits)

        is KBvExtractExpr -> bitsOf(expr.value, (bits.first + expr.low)..(bits.last + expr.low), builder)

        is KBvLogicalShiftRightExpr<*> -> {
            constantShift(expr.shift)?.let { shift ->
                // bit i is bit (i + shift) of the argument, or zero past its highest bit
                val highestShifted = expr.width() - 1 - shift
                joined(
                    high = zerosAbove(bits, highestShifted, builder),
                    low =
                        bits.below(highestShifted)?.let {
                            bitsOf(expr.arg, it.shiftedBy(shift), builder)
                                ?: return null
                        },
                    builder,
                )
            }
        }

        is KBvShiftLeftExpr<*> -> {
            constantShift(expr.shift)?.let { shift ->
                // bit i is bit (i - shift) of the argument, or zero below the shift
                val lowZeros = bits.below(shift - 1)?.let { builder.zeros(it.count()) }
                val high = bits.above(shift)?.let { bitsOf(expr.arg, it.shiftedBy(-shift), builder) ?: return null }
                joined(high, lowZeros, builder)
            }
        }

        is KBvZeroExtensionExpr -> {
            val highest = expr.value.width() - 1L
            joined(
                high = zerosAbove(bits, highest, builder),
                low = bits.below(highest)?.let { bitsOf(expr.value, it, builder) ?: return null },
                builder,
            )
        }

        is KBvSignExtensionExpr -> {
            val highest = expr.value.width() - 1
            when {
                bits.last <= highest -> bitsOf(expr.value, bits, builder)
                bits.first > highest ->
                    bitsOf(expr.value, highest..highest, builder)?.let { builder.signExtend(it, bits.count() - 1) }

                else ->
                    bitsOf(expr.value, bits.first..highest, builder)?.let {
                        builder.signExtend(
                            it,
                            bits.last - highest,
                        )
                    }
            }
        }

        is KBvConcatExpr -> {
            val lowWidth = expr.arg1.width()
            joined(
                high =
                    bits.above(lowWidth.toLong())?.let {
                        bitsOf(expr.arg0, it.shiftedBy(-lowWidth.toLong()), builder)
                            ?: return null
                    },
                low = bits.below(lowWidth - 1L)?.let { bitsOf(expr.arg1, it, builder) ?: return null },
                builder,
            )
        }

        else -> null
    }

private fun <R> joined(
    high: R?,
    low: R?,
    builder: CellDataBitsBuilder<R>,
): R? =
    when {
        high == null -> low
        low == null -> high
        else -> builder.concat(high, low)
    }

private fun <R> zerosAbove(
    bits: IntRange,
    highest: Long,
    builder: CellDataBitsBuilder<R>,
): R? = bits.above(highest + 1)?.let { builder.zeros(it.count()) }

/** The part of these bits not above [highest], or `null` if it is empty. */
private fun IntRange.below(highest: Long): IntRange? =
    if (first > highest) null else first..minOf(last.toLong(), highest).toInt()

/** The part of these bits not below [lowest], or `null` if it is empty. */
private fun IntRange.above(lowest: Long): IntRange? =
    if (last < lowest) null else maxOf(first.toLong(), lowest).toInt()..last

private fun IntRange.shiftedBy(shift: Long): IntRange = (first + shift).toInt()..(last + shift).toInt()

private fun KExpr<*>.width(): Int = (sort as KBvSort).sizeBits.toInt()

/** A shift by a constant; shifts that move out all bits are capped, they do not fit [Int]. */
private fun constantShift(shift: KExpr<*>): Long? {
    val value = (shift as? KBitVecValue<*>)?.toBigIntegerUnsigned() ?: return null
    return value.min(BigInteger.valueOf(Int.MAX_VALUE.toLong())).toLong()
}
