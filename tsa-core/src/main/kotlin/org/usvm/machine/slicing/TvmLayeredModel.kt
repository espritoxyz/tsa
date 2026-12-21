package org.usvm.machine.slicing

import io.ksmt.expr.KBitVecValue
import io.ksmt.sort.KBvSort
import io.ksmt.utils.BvUtils.toBigIntegerUnsigned
import io.ksmt.utils.uncheckedCast
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import kotlinx.collections.immutable.persistentListOf
import org.usvm.UConcreteHeapAddress
import org.usvm.UExpr
import org.usvm.UMockEvaluator
import org.usvm.UMockSymbol
import org.usvm.USort
import org.usvm.UTrackedSymbol
import org.usvm.collection.field.UFieldLValue
import org.usvm.collection.field.UFieldsRegionId
import org.usvm.machine.TvmContext
import org.usvm.machine.fields.TvmCellDataFieldManager
import org.usvm.machine.types.TvmModel
import org.usvm.machine.types.TvmType
import org.usvm.memory.UMemoryRegionId
import org.usvm.memory.UReadOnlyMemoryRegion
import org.usvm.memory.UReadOnlyRegistersStack
import org.usvm.model.UModelBase
import org.usvm.model.modelEnsureConcreteInputRef
import java.math.BigInteger

/**
 * Returns a model that takes the values of [solvedSymbols] from [solved] and the values of all other symbols
 * from this model.
 *
 * It satisfies the path constraints if this model satisfies the constraints not connected to [solvedSymbols] and
 * [solved] satisfies the connected ones: no constraint mixes values of both groups. Types, the null reference and
 * regions without keyed values come from [solved], since the constraints over them are part of every query.
 */
fun TvmModel.combinedWith(
    ctx: TvmContext,
    solved: UModelBase<TvmType>,
    solvedSymbols: Set<TvmSymbolKey>,
    cellDataParts: Map<UConcreteHeapAddress, List<TvmCellDataPart>> = emptyMap(),
): TvmModel {
    val previous = (regions as? TvmLayeredRegions)?.layers ?: TvmModelLayers(base = this)
    val layers = previous.withOwner(solved, solvedSymbols, cellDataParts)
    val combined =
        TvmModel(
            ctx,
            UModelBase(
                ctx,
                TvmLayeredStack(layers),
                solved.types,
                TvmLayeredMocker(layers),
                TvmLayeredRegions(layers),
                solved.nullRef,
            ),
        )
    mocker.customValues
        .filterKeys { TvmSymbolKey.Mock(it) !in solvedSymbols }
        .let(combined.mocker.customValues::putAll)
    return combined
}

/**
 * Which model each symbol is read from: [owners] for the symbols solved after [base], [base] for the rest.
 * Kept flat, so that a long chain of combinations costs one lookup per read and does not keep replaced models.
 */
private class TvmModelLayers(
    val base: UModelBase<TvmType>,
    val owners: PersistentMap<TvmSymbolKey, UModelBase<TvmType>> = persistentHashMapOf(),
    val cellDataOwners: PersistentMap<UConcreteHeapAddress, PersistentList<CellDataOwner>> = persistentHashMapOf(),
    val latest: UModelBase<TvmType> = base,
) {
    fun modelOf(key: TvmSymbolKey): UModelBase<TvmType> = owners[key] ?: base

    /** The models that solved bits of the data of the cell at [address], from the oldest to the newest. */
    fun cellDataOwnersOf(address: UConcreteHeapAddress): List<CellDataOwner> = cellDataOwners[address].orEmpty()

    /**
     * [model] solved [symbols]. The data of the cells in [cellDataParts] was replaced in the query by the constants
     * of the parts, so their bits are taken from the values of these constants in [model].
     */
    fun withOwner(
        model: UModelBase<TvmType>,
        symbols: Set<TvmSymbolKey>,
        cellDataParts: Map<UConcreteHeapAddress, List<TvmCellDataPart>>,
    ): TvmModelLayers {
        val (cellDataBits, others) = symbols.partition { it is TvmSymbolKey.CellDataBits }
        val newOwners =
            cellDataBits.groupBy { (it as TvmSymbolKey.CellDataBits).address }.flatMap { (address, keys) ->
                cellDataParts[address]?.map { address to CellDataOwner(it.bits, model, it.symbol) }
                    ?: keys.map { address to CellDataOwner((it as TvmSymbolKey.CellDataBits).bits, model, part = null) }
            }
        var newCellDataOwners = cellDataOwners
        for ((address, owner) in newOwners) {
            val previous = newCellDataOwners[address] ?: persistentListOf()
            // a range covered by the new one is never read again
            val kept = previous.removeAll { it.bits.first >= owner.bits.first && it.bits.last <= owner.bits.last }
            newCellDataOwners = newCellDataOwners.put(address, kept.add(owner))
        }
        return TvmModelLayers(
            base,
            owners.putAll(others.associateWith { model }),
            newCellDataOwners,
            latest = model,
        )
    }
}

/** [model] solved [bits] of cell data: as the constant [part] of these bits, or as the data itself. */
private class CellDataOwner(
    val bits: IntRange,
    val model: UModelBase<TvmType>,
    val part: UTrackedSymbol<KBvSort>?,
)

private class TvmLayeredStack(
    private val layers: TvmModelLayers,
) : UReadOnlyRegistersStack {
    override fun <Sort : USort> readRegister(
        index: Int,
        sort: Sort,
    ): UExpr<Sort> = layers.modelOf(TvmSymbolKey.Register(index)).stack.readRegister(index, sort)
}

private class TvmLayeredMocker(
    private val layers: TvmModelLayers,
) : UMockEvaluator {
    override fun <Sort : USort> eval(symbol: UMockSymbol<Sort>): UExpr<Sort> =
        layers.modelOf(TvmSymbolKey.Mock(symbol)).mocker.eval(symbol)
}

private class TvmLayeredRegions(
    val layers: TvmModelLayers,
) : AbstractMap<UMemoryRegionId<*, *>, UReadOnlyMemoryRegion<*, *>>() {
    override val entries: Set<Map.Entry<UMemoryRegionId<*, *>, UReadOnlyMemoryRegion<*, *>>>
        get() =
            (layers.base.regions.keys + layers.latest.regions.keys)
                .mapTo(mutableSetOf()) { regionId -> java.util.AbstractMap.SimpleEntry(regionId, getValue(regionId)) }

    override fun get(key: UMemoryRegionId<*, *>): UReadOnlyMemoryRegion<*, *>? =
        when {
            key is UFieldsRegionId<*, *> && TvmCellDataFieldManager.isCellDataRegion(key) ->
                TvmLayeredCellDataRegion<Any?>(key.uncheckedCast(), layers)

            key is UFieldsRegionId<*, *> -> TvmLayeredFieldsRegion<Any?, USort>(key.uncheckedCast(), layers)

            else -> layers.latest.regions[key]
        }
}

/** Cell data is combined bit by bit: each bit comes from the newest model that solved it. */
private class TvmLayeredCellDataRegion<Field>(
    private val regionId: UFieldsRegionId<Field, KBvSort>,
    private val layers: TvmModelLayers,
) : UReadOnlyMemoryRegion<UFieldLValue<Field, KBvSort>, KBvSort> {
    override fun read(key: UFieldLValue<Field, KBvSort>): UExpr<KBvSort> {
        val address = modelEnsureConcreteInputRef(key.ref).address
        val owners = layers.cellDataOwnersOf(address)
        val baseValue = layers.base.getRegion(regionId).read(key)
        if (owners.isEmpty()) {
            return baseValue
        }
        val combined =
            owners.fold(baseValue.unsignedValue()) { value, owner ->
                val mask = owner.bits.mask()
                val ownerValue =
                    if (owner.part != null) {
                        owner.model
                            .eval(owner.part)
                            .unsignedValue()
                            .shiftLeft(owner.bits.first)
                    } else {
                        owner.model
                            .getRegion(regionId)
                            .read(key)
                            .unsignedValue()
                    }
                value.andNot(mask).or(ownerValue.and(mask))
            }
        return baseValue.ctx.mkBv(combined, regionId.sort.sizeBits)
    }

    private fun UExpr<KBvSort>.unsignedValue(): BigInteger = (this as KBitVecValue<*>).toBigIntegerUnsigned()

    private fun IntRange.mask(): BigInteger =
        BigInteger.ONE
            .shiftLeft(last - first + 1)
            .subtract(BigInteger.ONE)
            .shiftLeft(first)
}

private class TvmLayeredFieldsRegion<Field, Sort : USort>(
    private val regionId: UFieldsRegionId<Field, Sort>,
    private val layers: TvmModelLayers,
) : UReadOnlyMemoryRegion<UFieldLValue<Field, Sort>, Sort> {
    override fun read(key: UFieldLValue<Field, Sort>): UExpr<Sort> {
        val address = modelEnsureConcreteInputRef(key.ref).address
        val owner = layers.modelOf(TvmSymbolKey.InputField(regionId.field, regionId.sort, address))
        return owner.getRegion(regionId).read(key)
    }
}
