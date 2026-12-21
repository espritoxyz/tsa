package org.usvm.machine.slicing

import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapAddress
import org.usvm.machine.TvmContext
import org.usvm.machine.state.TvmPathConstraints

/**
 * The path constraints connected to some seed constraints by shared free values, directly or through other
 * constraints, and the [symbols] they and the seeds depend on.
 *
 * The data of input cells that the slice reads only through extracts at constant positions is split into
 * [cellDataParts]: [toQuery] replaces those extracts by the solver constants of the parts, so the solver reasons
 * only about the bits the slice reads.
 */
class TvmConstraintSlice(
    private val ctx: TvmContext,
    val constraints: List<UBoolExpr>,
    val symbols: Set<TvmSymbolKey>,
    val cellDataParts: Map<UConcreteHeapAddress, List<TvmCellDataPart>> = emptyMap(),
) {
    private val splitter by lazy { TvmCellDataSplitter(ctx, cellDataParts) }

    /** [constraint] as it is sent to the solver together with this slice. */
    fun toQuery(constraint: UBoolExpr): UBoolExpr =
        if (cellDataParts.isEmpty()) constraint else splitter.apply(constraint)
}

/**
 * Returns the slice of these path constraints related to [seeds], or `null` if some constraint depends on
 * values that cannot be keyed (see [collectSymbolKeys]). Type and reference equality constraints are not sliced:
 * they are kept in every query.
 */
fun TvmPathConstraints.sliceRelatedTo(
    ctx: TvmContext,
    seeds: Collection<UBoolExpr>,
): TvmConstraintSlice? {
    val symbols = TvmSymbolKeySet()
    val wholeDataCells = mutableSetOf<UConcreteHeapAddress>()
    for (seed in seeds) {
        val values = collectFreeValues(ctx, seed) ?: return null
        symbols += values.keys
        wholeDataCells += values.wholeDataCells
    }
    val constraints = mutableListOf<UBoolExpr>()

    var unrelated = mutableListOf<Pair<UBoolExpr, TvmFreeValues>>()
    for (constraint in tvmConstraintsSequence()) {
        unrelated += constraint to (collectFreeValues(ctx, constraint) ?: return null)
    }

    do {
        val (connected, rest) = unrelated.partition { (_, values) -> values.keys.any { it in symbols } }
        connected.forEach { (constraint, values) ->
            constraints += constraint
            symbols += values.keys
            wholeDataCells += values.wholeDataCells
        }
        unrelated = rest.toMutableList()
    } while (connected.isNotEmpty())

    val cellDataParts =
        symbols.keys
            .filterIsInstance<TvmSymbolKey.CellDataBits>()
            .filter { it.address !in wholeDataCells }
            .groupBy({ it.address }, { it.bits })
            .mapValues { (address, ranges) -> ctx.cellDataParts(address, ranges) }

    return TvmConstraintSlice(ctx, constraints, symbols.keys, cellDataParts)
}

/** Keys with a membership test by [overlaps]: bits of cell data are related to every overlapping range. */
private class TvmSymbolKeySet {
    val keys = mutableSetOf<TvmSymbolKey>()
    private val cellDataBits = mutableMapOf<UConcreteHeapAddress, MutableList<TvmSymbolKey.CellDataBits>>()

    operator fun plusAssign(added: Collection<TvmSymbolKey>) {
        for (key in added) {
            if (keys.add(key) && key is TvmSymbolKey.CellDataBits) {
                cellDataBits.getOrPut(key.address) { mutableListOf() } += key
            }
        }
    }

    operator fun contains(key: TvmSymbolKey): Boolean =
        if (key is TvmSymbolKey.CellDataBits) {
            cellDataBits[key.address].orEmpty().any { it.overlaps(key) }
        } else {
            key in keys
        }
}
