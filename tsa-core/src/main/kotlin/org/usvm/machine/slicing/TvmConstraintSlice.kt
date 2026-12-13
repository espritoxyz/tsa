package org.usvm.machine.slicing

import org.usvm.UBoolExpr
import org.usvm.machine.TvmContext
import org.usvm.machine.state.TvmPathConstraints

/**
 * The constraints connected to a new constraint by shared free values, directly or through other constraints,
 * together with the new constraint itself, and the [symbols] they depend on.
 */
class TvmConstraintSlice(
    val constraints: List<UBoolExpr>,
    val symbols: Set<TvmSymbolKey>,
)

/**
 * Returns the slice of these path constraints related to [newConstraint], or `null` if some constraint depends on
 * values that cannot be keyed (see [collectSymbolKeys]). Type and reference equality constraints are not sliced:
 * they are kept in every query.
 */
fun TvmPathConstraints.sliceRelatedTo(
    ctx: TvmContext,
    newConstraint: UBoolExpr,
): TvmConstraintSlice? {
    val symbols = collectSymbolKeys(ctx, newConstraint)?.toMutableSet() ?: return null
    val constraints = mutableListOf(newConstraint)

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
