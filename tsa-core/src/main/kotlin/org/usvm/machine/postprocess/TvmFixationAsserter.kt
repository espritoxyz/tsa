package org.usvm.machine.postprocess

import mu.KLogging
import org.usvm.UBoolExpr
import org.usvm.forkblacklists.UForkBlackList
import org.usvm.isTrue
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmStepScopeManager
import org.usvm.machine.slicing.checkSliced
import org.usvm.machine.state.TvmState
import org.usvm.machine.state.killCurrentState
import org.usvm.machine.types.TvmType
import org.usvm.model.UModelBase
import org.usvm.solver.USatResult

/**
 * Asserts fixations of postprocessing on the state of [scope]. With [substitute], the fixed free values are
 * substituted into the path constraints, and only short equalities binding them to the constants are added;
 * otherwise the fixations are asserted as constraints.
 *
 * A substitution replaces the path constraints, so it produces a new state with a new [scope]: postprocessing
 * must continue with [scope] and [state] of the asserter after each [assert].
 */
class TvmFixationAsserter(
    private val ctx: TvmContext,
    initialScope: TvmStepScopeManager,
    private val substitute: Boolean,
) {
    var scope: TvmStepScopeManager = initialScope
        private set

    val state: TvmState
        get() = scope.calcOnState { this }

    private var substitution = TvmFixationSubstitution()

    /** @return `null` if the fixation contradicts the path constraints or the solver cannot check it. */
    fun assert(fixation: FixationResult): Unit? {
        if (!substitute) {
            return scope.assert(fixation.toConstraint(ctx))
        }

        logger.debug {
            "Fixation: ${fixation.fixations.size} substituted atoms, ${fixation.residual.size} residual constraints"
        }
        val newSubstitution =
            substitution.with(fixation.fixations)
                ?: run {
                    logger.debug("Contradicting fixations")
                    return scope.killCurrentState()
                }
        val composer = TvmPartialComposer(ctx, newSubstitution)
        val bindings = fixation.fixations.map { it.toConstraint(ctx) }
        val residual = fixation.residual.map { composer.compose(it) }

        val state = scope.calcOnState { this }
        val newPathConstraints = state.pathConstraints.substituted(composer, bindings)
        residual.forEach { newPathConstraints += it }
        if (newPathConstraints.isFalse) {
            logger.debug("Contradicting constraints after substitution of fixed values")
            return scope.killCurrentState()
        }

        // the models satisfy the old constraints, so they satisfy the new ones iff they satisfy the fixation
        val newConstraints = bindings + fixation.residual
        val trueModels = state.models.filter { model -> newConstraints.all { model.eval(it).isTrue } }
        val newModels =
            trueModels.ifEmpty {
                val model = state.tvmModels.first()
                val violated = newPathConstraints.tvmConstraintsSequence().filterNot { model.eval(it).isTrue }.toList()
                val solver = ctx.solver<TvmType>()
                val solverResult =
                    newPathConstraints.checkSliced(
                        ctx,
                        model,
                        violated,
                    ) { query, _ -> solver.check(query) }
                val newModel =
                    (solverResult as? USatResult)?.model
                        ?: run {
                            logger.debug { "Cannot check substituted constraints (solver result: $solverResult)" }
                            return scope.killCurrentState()
                        }
                listOf(newModel)
            }

        if (ctx.tvmOptions.performAdditionalChecksWhileResolving) {
            checkSubstitutionIsSound(
                state.pathConstraints.tvmConstraintsSequence() + fixation.toConstraint(ctx),
                newModels,
            )
        }

        substitution = newSubstitution
        val newState = state.clone(newPathConstraints).also { it.models = newModels }
        scope = TvmStepScopeManager(newState, UForkBlackList.createDefault(), scope.allowFailuresOnCurrentStep)
        return Unit
    }

    // a model of the substituted constraints must satisfy the original constraints together with the fixation
    private fun checkSubstitutionIsSound(
        originalConstraints: Sequence<UBoolExpr>,
        models: List<UModelBase<TvmType>>,
    ) {
        for (model in models) {
            val violated = originalConstraints.firstOrNull { !model.eval(it).isTrue }
            check(violated == null) { "Substitution of fixed values is unsound, violated constraint: $violated" }
        }
    }

    companion object {
        private val logger = object : KLogging() {}.logger
    }
}
