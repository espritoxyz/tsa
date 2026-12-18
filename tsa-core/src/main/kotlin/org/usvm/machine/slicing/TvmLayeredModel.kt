package org.usvm.machine.slicing

import io.ksmt.utils.uncheckedCast
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import org.usvm.UExpr
import org.usvm.UMockEvaluator
import org.usvm.UMockSymbol
import org.usvm.USort
import org.usvm.collection.field.UFieldLValue
import org.usvm.collection.field.UFieldsRegionId
import org.usvm.machine.TvmContext
import org.usvm.machine.types.TvmModel
import org.usvm.machine.types.TvmType
import org.usvm.memory.UMemoryRegionId
import org.usvm.memory.UReadOnlyMemoryRegion
import org.usvm.memory.UReadOnlyRegistersStack
import org.usvm.model.UModelBase
import org.usvm.model.modelEnsureConcreteInputRef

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
): TvmModel {
    val previous = (regions as? TvmLayeredRegions)?.layers ?: TvmModelLayers(base = this)
    val layers = previous.withOwner(solved, solvedSymbols)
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
    val latest: UModelBase<TvmType> = base,
) {
    fun modelOf(key: TvmSymbolKey): UModelBase<TvmType> = owners[key] ?: base

    fun withOwner(
        model: UModelBase<TvmType>,
        symbols: Set<TvmSymbolKey>,
    ) = TvmModelLayers(base, owners.putAll(symbols.associateWith { model }), latest = model)
}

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
        if (key is UFieldsRegionId<*, *>) {
            TvmLayeredFieldsRegion<Any?, USort>(key.uncheckedCast(), layers)
        } else {
            layers.latest.regions[key]
        }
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
