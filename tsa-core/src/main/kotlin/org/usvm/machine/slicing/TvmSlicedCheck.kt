package org.usvm.machine.slicing

import org.usvm.UBoolExpr
import org.usvm.constraints.UPathConstraints
import org.usvm.isTrue
import org.usvm.machine.TvmContext
import org.usvm.machine.state.TvmPathConstraints
import org.usvm.machine.state.TvmState
import org.usvm.machine.types.TvmModel
import org.usvm.machine.types.TvmType
import org.usvm.machine.types.wrap
import org.usvm.model.UModelBase
import org.usvm.solver.USatResult
import org.usvm.solver.USolverResult
import org.usvm.solver.UUnknownResult
import org.usvm.solver.UUnsatResult

/**
 * Checks these path constraints together with [newConstraints] by solving only the path constraints connected to
 * [seeds] by shared free values. [model] must satisfy all the other path constraints: they share no free values
 * with the connected ones, so a model of the slice combined with [model] satisfies the whole query, and UNSAT of
 * the slice is UNSAT of the query. If the path cannot be sliced, there is no [model] or the slice is UNKNOWN,
 * the whole query is checked.
 *
 * The parts of the path the new constraints do not touch are often the hardest ones (nonlinear arithmetic), and
 * the solver does not have to solve them again on every check.
 *
 * [check] gets the query and the rewriting of constraints into its terms (see [TvmConstraintSlice.toQuery]): other
 * constraints that [check] adds to the query must be rewritten with it.
 */
fun TvmPathConstraints.checkSliced(
    ctx: TvmContext,
    model: TvmModel?,
    newConstraints: List<UBoolExpr>,
    seeds: Collection<UBoolExpr> = newConstraints,
    check: (UPathConstraints<TvmType>, (UBoolExpr) -> UBoolExpr) -> USolverResult<UModelBase<TvmType>>,
): USolverResult<TvmModel> {
    val slice = model?.let { sliceRelatedTo(ctx, seeds) }
    if (model != null && slice != null) {
        val query = withTvmConstraints((slice.constraints + newConstraints).map(slice::toQuery))
        when (val slicedResult = check(query, slice::toQuery)) {
            is USatResult -> {
                val combined = model.combinedWith(ctx, slicedResult.model, slice.symbols, slice.cellDataParts)
                return USatResult(combined)
            }

            is UUnsatResult -> return UUnsatResult()
            is UUnknownResult -> Unit
        }
    }

    val wholeQuery = clone().also { query -> newConstraints.forEach { query += it } }
    return when (val result = check(wholeQuery) { it }) {
        is USatResult -> USatResult(result.model.wrap(ctx))
        is UUnsatResult -> UUnsatResult()
        is UUnknownResult -> UUnknownResult()
    }
}

/** Checks the path constraints of this state together with [newConstraint], see [checkSliced]. */
fun TvmState.checkWithNewConstraint(newConstraint: UBoolExpr): USolverResult<TvmModel> =
    pathConstraints.checkSliced(ctx, tvmModels.firstOrNull(), listOf(newConstraint)) { query, _ ->
        ctx.solver<TvmType>().check(query)
    }

/**
 * Forks this state on disjoint [conditions] like `WithSolverStateForker.forkMulti` of USVM, but checks the
 * conditions that no model of the state satisfies with [checkWithNewConstraint].
 *
 * @return a state for each condition, or `null` if the condition is UNSAT or UNKNOWN. The first satisfiable
 * condition gets this state, the others get its clones.
 */
fun TvmState.forkMulti(conditions: List<UBoolExpr>): List<TvmState?> {
    val modelsOfConditions =
        conditions.map { condition ->
            tvmModels.filter { it.eval(condition).isTrue }.ifEmpty { null }
                ?: (checkWithNewConstraint(condition) as? USatResult)?.let { listOf(it.model) }
        }

    val lastSatisfiable = modelsOfConditions.indexOfLast { it != null }
    var nextState = this
    return conditions.mapIndexed { index, condition ->
        val models = modelsOfConditions[index] ?: return@mapIndexed null
        val state = nextState
        if (index != lastSatisfiable) {
            nextState = state.clone()
        }
        state.models = models
        state.pathConstraints += condition
        state
    }
}
