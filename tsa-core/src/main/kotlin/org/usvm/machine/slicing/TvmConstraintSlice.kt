package org.usvm.machine.slicing

import org.usvm.UBoolExpr
import org.usvm.machine.TvmContext
import org.usvm.machine.state.TvmPathConstraints

/**
 * The path constraints connected to some seed constraints by shared free values, directly or through other
 * constraints, and the [symbols] they and the seeds depend on.
 */
class TvmConstraintSlice(
    val constraints: List<UBoolExpr>,
    val symbols: Set<TvmSymbolKey>,
)

/**
 * Returns the slice of these path constraints related to [seeds], or `null` if some constraint depends on
 * values that cannot be keyed (see [collectSymbolKeys]). Type and reference equality constraints are not sliced:
 * they are kept in every query.
 */
fun TvmPathConstraints.sliceRelatedTo(
    ctx: TvmContext,
    seeds: Collection<UBoolExpr>,
): TvmConstraintSlice? {
    val symbols = mutableSetOf<TvmSymbolKey>()
    for (seed in seeds) {
        symbols += collectSymbolKeys(ctx, seed) ?: return null
    }
    val constraints = mutableListOf<UBoolExpr>()

    var unrelated = mutableListOf<Pair<UBoolExpr, Set<TvmSymbolKey>>>()
    for (constraint in tvmConstraintsSequence()) {
        unrelated += constraint to (collectSymbolKeys(ctx, constraint) ?: return null)
    }

    do {
        val (connected, rest) = unrelated.partition { (_, keys) -> keys.any { it in symbols } }
        connected.forEach { (constraint, keys) ->
            constraints += constraint
            symbols += keys
        }
        unrelated = rest.toMutableList()
    } while (connected.isNotEmpty())

    return TvmConstraintSlice(constraints, symbols)
}
