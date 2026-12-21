package org.usvm.machine.slicing

import io.ksmt.expr.KBitVecValue
import io.ksmt.expr.KBvConcatExpr
import io.ksmt.expr.KBvExtractExpr
import io.ksmt.expr.KBvLogicalShiftRightExpr
import io.ksmt.expr.KBvShiftLeftExpr
import io.ksmt.expr.KBvSignExtensionExpr
import io.ksmt.expr.KBvZeroExtensionExpr
import io.ksmt.expr.KConst
import io.ksmt.expr.KExpr
import io.ksmt.expr.KFunctionApp
import io.ksmt.expr.KIteExpr
import io.ksmt.sort.KBvSort
import io.ksmt.sort.KSort
import io.ksmt.utils.BvUtils.toBigIntegerUnsigned
import io.ksmt.utils.uncheckedCast
import org.usvm.UAddressSort
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UConcreteHeapAddress
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UIndexedMethodReturnValue
import org.usvm.UIsSubtypeExpr
import org.usvm.UIsSupertypeExpr
import org.usvm.UMockSymbol
import org.usvm.UNullRef
import org.usvm.URegisterReading
import org.usvm.USort
import org.usvm.UTrackedSymbol
import org.usvm.collection.array.UAllocatedArrayReading
import org.usvm.collection.array.UInputArrayReading
import org.usvm.collection.array.length.UInputArrayLengthReading
import org.usvm.collection.field.UInputFieldReading
import org.usvm.collection.map.length.UInputMapLengthReading
import org.usvm.collection.map.primitive.UAllocatedMapReading
import org.usvm.collection.map.primitive.UInputMapReading
import org.usvm.collection.map.ref.UAllocatedRefMapWithInputKeysReading
import org.usvm.collection.map.ref.UInputRefMapWithAllocatedKeysReading
import org.usvm.collection.map.ref.UInputRefMapWithInputKeysReading
import org.usvm.collection.set.primitive.UAllocatedSetReading
import org.usvm.collection.set.primitive.UInputSetReading
import org.usvm.collection.set.ref.UAllocatedRefSetWithInputElementsReading
import org.usvm.collection.set.ref.UInputRefSetWithAllocatedElementsReading
import org.usvm.collection.set.ref.UInputRefSetWithInputElementsReading
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmSizeSort
import org.usvm.machine.fields.TvmCellDataFieldManager
import org.usvm.machine.intblast.TvmBvTransformer
import org.usvm.machine.state.TsaAccountIdSymbol
import org.usvm.machine.state.hash.TvmConstantHashSymbol
import org.usvm.machine.state.hash.TvmSymbolicHashSymbol
import org.usvm.machine.types.TvmType
import org.usvm.memory.UPinpointUpdateNode
import org.usvm.regions.Region
import org.usvm.solver.UExprTranslator
import java.math.BigInteger

/** A free value of path constraints as a model stores it: models are combined key by key. */
sealed interface TvmSymbolKey {
    data class Register(
        val index: Int,
    ) : TvmSymbolKey

    data class Mock(
        val symbol: UMockSymbol<*>,
    ) : TvmSymbolKey

    data class InputField(
        val field: Any?,
        val sort: USort,
        val address: UConcreteHeapAddress,
    ) : TvmSymbolKey

    /**
     * The [bits] of the data of the input cell at [address] (bit 0 is the lowest one). Keys of one cell are
     * related when their bits overlap, so loads of different parts of a cell do not relate the constraints on them.
     */
    data class CellDataBits(
        val address: UConcreteHeapAddress,
        val bits: IntRange,
    ) : TvmSymbolKey
}

/** Tells whether a constraint over [other] can depend on the values of this key. */
fun TvmSymbolKey.overlaps(other: TvmSymbolKey): Boolean =
    if (this is TvmSymbolKey.CellDataBits && other is TvmSymbolKey.CellDataBits) {
        address == other.address && bits.first <= other.bits.last && other.bits.first <= bits.last
    } else {
        this == other
    }

/**
 * Returns the keys of all free values [expr] depends on, or `null` if [expr] reads a memory region whose values
 * cannot be told apart by such keys (dictionaries, arrays, sets, ranged copies) or contains raw constants.
 */
fun collectSymbolKeys(
    ctx: TvmContext,
    expr: UBoolExpr,
): Set<TvmSymbolKey>? {
    // a fresh collector per expression: the translator caches visited subexpressions and would skip
    // the ones shared with an earlier expression
    val collector = TvmSymbolKeyCollector(ctx)
    collector.apply(expr)
    return collector.keys.takeUnless { collector.foundUnsupported }
}

private class TvmSymbolKeyCollector(
    ctx: TvmContext,
) : UExprTranslator<TvmType, TvmSizeSort>(ctx),
    TvmBvTransformer {
    val keys = mutableSetOf<TvmSymbolKey>()
    var foundUnsupported = false

    private fun <Sort : USort> unsupported(expr: UExpr<Sort>): UExpr<Sort> {
        foundUnsupported = true
        return expr
    }

    override fun <Sort : USort> transform(expr: URegisterReading<Sort>): UExpr<Sort> {
        keys += TvmSymbolKey.Register(expr.idx)
        return expr
    }

    override fun <Sort : USort> transform(expr: UTrackedSymbol<Sort>): UExpr<Sort> {
        keys += TvmSymbolKey.Mock(expr)
        return expr
    }

    override fun <Method, Sort : USort> transform(expr: UIndexedMethodReturnValue<Method, Sort>): UExpr<Sort> {
        keys += TvmSymbolKey.Mock(expr)
        return expr
    }

    override fun <Field, Sort : USort> transform(expr: UInputFieldReading<Field, Sort>): UExpr<Sort> {
        if (TvmCellDataFieldManager.isCellDataReading(expr)) {
            return collectCellDataBits(expr, 0 until expr.sort.cellDataWidth())
        }
        val addresses = collectAddresses(expr.address) ?: return unsupported(expr)
        val fieldId = expr.collection.collectionId
        addresses.forEach { keys += TvmSymbolKey.InputField(fieldId.field, fieldId.sort, it) }
        return collectUpdates(expr)
    }

    override fun transform(expr: KBvExtractExpr): KExpr<KBvSort> {
        val (reading, bits) = cellDataBitsReadBy(expr) ?: return super<UExprTranslator>.transform(expr)
        collectCellDataBits(reading, bits)
        return expr
    }

    private fun <Sort : USort> collectCellDataBits(
        expr: UInputFieldReading<*, Sort>,
        bits: IntRange,
    ): UExpr<Sort> {
        val addresses = collectAddresses(expr.address) ?: return unsupported(expr)
        addresses.forEach { keys += TvmSymbolKey.CellDataBits(it, bits) }
        return collectUpdates(expr)
    }

    private fun <Sort : USort> collectUpdates(expr: UInputFieldReading<*, Sort>): UExpr<Sort> {
        for (update in expr.collection.updates) {
            if (update !is UPinpointUpdateNode) {
                return unsupported(expr)
            }
            apply(update.key)
            apply(update.guard)
            apply(update.value(update.key, composer = null))
        }
        return expr
    }

    private fun USort.cellDataWidth(): Int = (this as KBvSort).sizeBits.toInt()

    private fun KExpr<out KBvSort>.width(): Int = sort.sizeBits.toInt()

    /**
     * If [expr] takes bits of cell data at constant positions (`extract` over shifts by constants and extensions
     * of a cell data reading), returns the reading and the bits of it that [expr] depends on.
     */
    private fun cellDataBitsReadBy(expr: KBvExtractExpr): Pair<UInputFieldReading<*, *>, IntRange>? {
        var bits = expr.low..expr.high
        var current: KExpr<*> = expr.value
        while (true) {
            if (bits.isEmpty()) {
                return null
            }
            when (current) {
                is UInputFieldReading<*, *> -> {
                    return if (TvmCellDataFieldManager.isCellDataReading(current)) current to bits else null
                }

                is KBvExtractExpr -> {
                    bits = (bits.first + current.low)..(bits.last + current.low)
                    current = current.value
                }

                is KBvLogicalShiftRightExpr<*> -> {
                    val shift = constantShift(current.shift) ?: return null
                    val highest = current.width() - 1L
                    bits = (bits.first + shift).toBitIndex()..minOf(bits.last + shift, highest).toInt()
                    current = current.arg
                }

                is KBvShiftLeftExpr<*> -> {
                    val shift = constantShift(current.shift) ?: return null
                    bits = maxOf(bits.first - shift, 0L).toInt()..(bits.last - shift).toBitIndex()
                    current = current.arg
                }

                is KBvZeroExtensionExpr -> {
                    bits = bits.first..minOf(bits.last, current.value.width() - 1)
                    current = current.value
                }

                is KBvSignExtensionExpr -> {
                    val highest = current.value.width() - 1
                    bits = minOf(bits.first, highest)..minOf(bits.last, highest)
                    current = current.value
                }

                is KBvConcatExpr -> {
                    val lowWidth = current.arg1.width()
                    when {
                        bits.last < lowWidth -> current = current.arg1
                        bits.first >= lowWidth -> {
                            bits = (bits.first - lowWidth)..(bits.last - lowWidth)
                            current = current.arg0
                        }

                        else -> return null
                    }
                }

                else -> return null
            }
        }
    }

    /** A shift by a constant; shifts that move out all bits are capped, they do not fit [Int]. */
    private fun constantShift(shift: KExpr<*>): Long? {
        val value = (shift as? KBitVecValue<*>)?.toBigIntegerUnsigned() ?: return null
        return value.min(BigInteger.valueOf(Int.MAX_VALUE.toLong())).toLong()
    }

    // an index past every bit vector, so that a range starting there is empty
    private fun Long.toBitIndex(): Int = coerceIn(-1L, Int.MAX_VALUE.toLong() - 1).toInt()

    /** Concrete addresses [ref] can be; the conditions choosing between them are collected as usual. */
    private fun collectAddresses(ref: UHeapRef): List<UConcreteHeapAddress>? =
        when (ref) {
            is UConcreteHeapRef -> listOf(ref.address)
            is KIteExpr<*> -> {
                apply(ref.condition)
                val trueAddresses = collectAddresses(ref.trueBranch.uncheckedCast()) ?: return null
                val falseAddresses = collectAddresses(ref.falseBranch.uncheckedCast()) ?: return null
                trueAddresses + falseAddresses
            }

            else -> null
        }

    // the solver sees a symbolic hash as its fallback mock
    override fun transform(expr: TvmSymbolicHashSymbol): UExpr<UBvSort> {
        apply(expr.fallbackExpr)
        return expr
    }

    override fun transform(expr: TvmConstantHashSymbol): UExpr<UBvSort> = expr

    override fun transform(expr: TsaAccountIdSymbol): UExpr<UBvSort> {
        apply(expr.isStateInit)
        apply(expr.boundStateInitHash)
        apply(expr.symbolicAccountId)
        return expr
    }

    // references are concrete in TSA, and their types are fixed explicitly
    override fun transform(expr: UConcreteHeapRef): UExpr<UAddressSort> = expr

    override fun transform(expr: UNullRef): UExpr<UAddressSort> = expr

    override fun transform(expr: UIsSubtypeExpr<TvmType>): UBoolExpr = expr

    override fun transform(expr: UIsSupertypeExpr<TvmType>): UBoolExpr = expr

    override fun <T : KSort> transform(expr: KConst<T>): KExpr<T> = unsupported(expr)

    override fun <T : KSort> transform(expr: KFunctionApp<T>): KExpr<T> = unsupported(expr)

    override fun <Sort : USort> transform(expr: UAllocatedArrayReading<TvmType, Sort, TvmSizeSort>): UExpr<Sort> =
        unsupported(expr)

    override fun <Sort : USort> transform(expr: UInputArrayReading<TvmType, Sort, TvmSizeSort>): UExpr<Sort> =
        unsupported(expr)

    override fun transform(expr: UInputArrayLengthReading<TvmType, TvmSizeSort>): UExpr<TvmSizeSort> = unsupported(expr)

    override fun <KeySort : USort, Sort : USort, Reg : Region<Reg>> transform(
        expr: UAllocatedMapReading<TvmType, KeySort, Sort, Reg>,
    ): UExpr<Sort> = unsupported(expr)

    override fun <KeySort : USort, Sort : USort, Reg : Region<Reg>> transform(
        expr: UInputMapReading<TvmType, KeySort, Sort, Reg>,
    ): UExpr<Sort> = unsupported(expr)

    override fun <Sort : USort> transform(expr: UAllocatedRefMapWithInputKeysReading<TvmType, Sort>): UExpr<Sort> =
        unsupported(expr)

    override fun <Sort : USort> transform(expr: UInputRefMapWithAllocatedKeysReading<TvmType, Sort>): UExpr<Sort> =
        unsupported(expr)

    override fun <Sort : USort> transform(expr: UInputRefMapWithInputKeysReading<TvmType, Sort>): UExpr<Sort> =
        unsupported(expr)

    override fun transform(expr: UInputMapLengthReading<TvmType, TvmSizeSort>): UExpr<TvmSizeSort> = unsupported(expr)

    override fun <ElemSort : USort, Reg : Region<Reg>> transform(
        expr: UAllocatedSetReading<TvmType, ElemSort, Reg>,
    ): UBoolExpr = unsupported(expr)

    override fun <ElemSort : USort, Reg : Region<Reg>> transform(
        expr: UInputSetReading<TvmType, ElemSort, Reg>,
    ): UBoolExpr = unsupported(expr)

    override fun transform(expr: UAllocatedRefSetWithInputElementsReading<TvmType>): UBoolExpr = unsupported(expr)

    override fun transform(expr: UInputRefSetWithAllocatedElementsReading<TvmType>): UBoolExpr = unsupported(expr)

    override fun transform(expr: UInputRefSetWithInputElementsReading<TvmType>): UBoolExpr = unsupported(expr)
}
