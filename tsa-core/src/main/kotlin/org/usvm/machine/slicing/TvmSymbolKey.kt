package org.usvm.machine.slicing

import io.ksmt.expr.KBitVecValue
import io.ksmt.expr.KBvExtractExpr
import io.ksmt.expr.KConst
import io.ksmt.expr.KExpr
import io.ksmt.expr.KFunctionApp
import io.ksmt.expr.KIteExpr
import io.ksmt.sort.KBvSort
import io.ksmt.sort.KSort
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
): Set<TvmSymbolKey>? = collectFreeValues(ctx, expr)?.keys

/**
 * The free values of an expression: [keys], and the input cells whose data it reads not only through extracts at
 * constant positions, so that their data cannot be split into parts.
 */
internal class TvmFreeValues(
    val keys: Set<TvmSymbolKey>,
    val wholeDataCells: Set<UConcreteHeapAddress>,
)

/** Returns the free values of [expr], or `null` in the cases described in [collectSymbolKeys]. */
internal fun collectFreeValues(
    ctx: TvmContext,
    expr: UBoolExpr,
): TvmFreeValues? {
    // a fresh collector per expression: the translator caches visited subexpressions and would skip
    // the ones shared with an earlier expression
    val collector = TvmSymbolKeyCollector(ctx)
    collector.apply(expr)
    return TvmFreeValues(collector.keys, collector.wholeDataCells).takeUnless { collector.foundUnsupported }
}

private class TvmSymbolKeyCollector(
    ctx: TvmContext,
    private val splitCellData: Boolean = true,
) : UExprTranslator<TvmType, TvmSizeSort>(ctx),
    TvmBvTransformer {
    val keys = mutableSetOf<TvmSymbolKey>()
    val wholeDataCells = mutableSetOf<UConcreteHeapAddress>()
    var foundUnsupported = false

    /**
     * Collects [expr] that the split of cell data into parts does not rewrite (addresses, memory updates,
     * account ids): every cell whose data it reads is keyed whole. A separate collector, since this one caches
     * visited subexpressions and would not visit them again in another context.
     */
    private fun collectNotSplit(expr: UExpr<*>) {
        val nested = TvmSymbolKeyCollector(ctx as TvmContext, splitCellData = false)
        nested.apply(expr)
        keys += nested.keys
        wholeDataCells += nested.wholeDataCells
        foundUnsupported = foundUnsupported || nested.foundUnsupported
    }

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
            return collectCellDataBits(expr, 0 until expr.sort.cellDataWidth(), inExtract = false)
        }
        val addresses = collectAddresses(expr.address) ?: return unsupported(expr)
        val fieldId = expr.collection.collectionId
        addresses.forEach { keys += TvmSymbolKey.InputField(fieldId.field, fieldId.sort, it) }
        return collectUpdates(expr)
    }

    override fun transform(expr: KBvExtractExpr): KExpr<KBvSort> {
        val readings = mutableListOf<Pair<UInputFieldReading<*, *>, IntRange>>()
        val collector =
            object : CellDataBitsBuilder<Unit> {
                override fun data(
                    reading: UInputFieldReading<*, *>,
                    bits: IntRange,
                ) {
                    readings += reading to bits
                }

                override fun constant(
                    value: KBitVecValue<*>,
                    bits: IntRange,
                ) = Unit

                override fun zeros(width: Int) = Unit

                override fun concat(
                    high: Unit,
                    low: Unit,
                ) = Unit

                override fun signExtend(
                    value: Unit,
                    extension: Int,
                ) = Unit
            }
        expr.buildFromCellDataBits(collector) ?: return super<UExprTranslator>.transform(expr)
        readings.forEach { (reading, bits) -> collectCellDataBits(reading, bits, inExtract = true) }
        return expr
    }

    private fun <Sort : USort> collectCellDataBits(
        expr: UInputFieldReading<*, Sort>,
        bits: IntRange,
        inExtract: Boolean,
    ): UExpr<Sort> {
        val addresses = collectAddresses(expr.address) ?: return unsupported(expr)
        // a reading that the split does not rewrite keeps the whole data of its cells in the query
        val splittable = inExtract && expr.isSplittableCellDataReading() && splitCellData
        val keyBits = if (splittable) bits else 0 until expr.sort.cellDataWidth()
        addresses.forEach { keys += TvmSymbolKey.CellDataBits(it, keyBits) }
        if (!splittable) {
            wholeDataCells += addresses
        }
        return collectUpdates(expr)
    }

    private fun <Sort : USort> collectUpdates(expr: UInputFieldReading<*, Sort>): UExpr<Sort> {
        for (update in expr.collection.updates) {
            if (update !is UPinpointUpdateNode) {
                return unsupported(expr)
            }
            collectNotSplit(update.key)
            collectNotSplit(update.guard)
            collectNotSplit(update.value(update.key, composer = null))
        }
        return expr
    }

    private fun USort.cellDataWidth(): Int = (this as KBvSort).sizeBits.toInt()

    /** Concrete addresses [ref] can be; the conditions choosing between them are collected as usual. */
    private fun collectAddresses(ref: UHeapRef): List<UConcreteHeapAddress>? =
        when (ref) {
            is UConcreteHeapRef -> listOf(ref.address)
            is KIteExpr<*> -> {
                collectNotSplit(ref.condition)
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
        collectNotSplit(expr.isStateInit)
        collectNotSplit(expr.boundStateInitHash)
        collectNotSplit(expr.symbolicAccountId)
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
