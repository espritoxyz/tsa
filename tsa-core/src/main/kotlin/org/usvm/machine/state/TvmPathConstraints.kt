package org.usvm.machine.state

import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentSetOf
import org.usvm.UBoolExpr
import org.usvm.UBv32Sort
import org.usvm.UContext
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.constraints.UEqualityConstraints
import org.usvm.constraints.ULogicalConstraints
import org.usvm.constraints.UNumericConstraints
import org.usvm.constraints.UPathConstraints
import org.usvm.constraints.UTypeConstraints
import org.usvm.machine.postprocess.TvmPartialComposer
import org.usvm.machine.types.TvmType

class TvmPathConstraints(
    ctx: UContext<*>,
    override var ownership: MutabilityOwnership,
    logicalConstraints: ULogicalConstraints = ULogicalConstraints.empty(),
    equalityConstraints: UEqualityConstraints = UEqualityConstraints(ctx, ownership),
    typeConstraints: UTypeConstraints<TvmType> =
        UTypeConstraints(
            ownership,
            ctx.typeSystem(),
            equalityConstraints,
        ),
    numericConstraints: UNumericConstraints<UBv32Sort> =
        UNumericConstraints(ctx, sort = ctx.bv32Sort, ownership = ownership),
    var tvmSoftConstraints: PersistentSet<UBoolExpr> = persistentSetOf(),
    /** Equalities of free values to constants that were substituted into the other constraints, see [substituted]. */
    fixationBindings: PersistentSet<UBoolExpr> = persistentSetOf(),
) : UPathConstraints<TvmType>(
        ctx,
        ownership,
        logicalConstraints,
        equalityConstraints,
        typeConstraints,
        numericConstraints,
    ) {
    var fixationBindings: PersistentSet<UBoolExpr> = fixationBindings
        private set

    override fun clone(
        thisOwnership: MutabilityOwnership,
        cloneOwnership: MutabilityOwnership,
    ): TvmPathConstraints {
        val clonedLogicalConstraints = logicalConstraints.clone()
        val clonedEqualityConstraints = equalityConstraints.clone(thisOwnership, cloneOwnership)
        val clonedTypeConstraints = typeConstraints.clone(clonedEqualityConstraints, thisOwnership, cloneOwnership)
        val clonedNumericConstraints = numericConstraints.clone(thisOwnership, cloneOwnership)
        this.ownership = thisOwnership
        return TvmPathConstraints(
            ctx = ctx,
            logicalConstraints = clonedLogicalConstraints,
            equalityConstraints = clonedEqualityConstraints,
            typeConstraints = clonedTypeConstraints,
            numericConstraints = clonedNumericConstraints,
            ownership = cloneOwnership,
            tvmSoftConstraints = tvmSoftConstraints,
            fixationBindings = fixationBindings,
        )
    }

    /**
     * Constraints with the free values known to [composer] replaced by constants, plus [newBindings]: the equalities
     * that tie these free values to the constants, so that models keep satisfying the original constraints.
     * The bindings are not composed. Type and equality constraints are shared with this object, which must not be
     * used afterwards.
     */
    fun substituted(
        composer: TvmPartialComposer,
        newBindings: List<UBoolExpr>,
    ): TvmPathConstraints {
        val result =
            TvmPathConstraints(
                ctx = ctx,
                ownership = ownership,
                equalityConstraints = equalityConstraints,
                typeConstraints = typeConstraints,
                numericConstraints = UNumericConstraints(ctx, sort = ctx.bv32Sort, ownership = ownership),
                tvmSoftConstraints = tvmSoftConstraints,
            )
        for (constraint in tvmConstraintsSequence()) {
            if (constraint in fixationBindings) {
                result.addBinding(constraint)
            } else {
                result += composer.compose(constraint)
            }
        }
        newBindings.forEach { result.addBinding(it) }
        return result
    }

    // added as is: the normalization in [plusAssign] would change the expression, and it would be composed later
    private fun addBinding(binding: UBoolExpr) {
        fixationBindings = fixationBindings.add(binding)
        logicalConstraints.add(binding, ownership)
    }

    /** A copy with the same type and equality constraints, and [constraints] instead of all the others. */
    fun withTvmConstraints(constraints: Iterable<UBoolExpr>): TvmPathConstraints {
        val thisOwnership = MutabilityOwnership()
        val cloneOwnership = MutabilityOwnership()
        val clonedEqualityConstraints = equalityConstraints.clone(thisOwnership, cloneOwnership)
        val clonedTypeConstraints = typeConstraints.clone(clonedEqualityConstraints, thisOwnership, cloneOwnership)
        this.ownership = thisOwnership
        val result =
            TvmPathConstraints(
                ctx = ctx,
                ownership = cloneOwnership,
                equalityConstraints = clonedEqualityConstraints,
                typeConstraints = clonedTypeConstraints,
                numericConstraints = UNumericConstraints(ctx, sort = ctx.bv32Sort, ownership = cloneOwnership),
                tvmSoftConstraints = tvmSoftConstraints,
            )
        constraints.forEach { result += it }
        return result
    }

    // exclude type and equality constraints
    fun tvmConstraintsSequence(): Sequence<UBoolExpr> {
        if (isFalse) {
            return emptySequence()
        }
        return logicalConstraints.asSequence() +
            numericConstraints.constraints()
    }
}

fun TvmState.addSoftConstraints(constraint: UBoolExpr) {
    val ps =
        pathConstraints as? TvmPathConstraints
            ?: error("Unexpected constraints: $pathConstraints")
    ps.tvmSoftConstraints = ps.tvmSoftConstraints.add(constraint)
}
