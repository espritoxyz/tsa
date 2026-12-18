package org.usvm.machine.slicing

import io.ksmt.expr.KExpr
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KBvSort
import org.usvm.UTrackedSymbol
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.isTrue
import org.usvm.machine.TvmComponents
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmOptions
import org.usvm.machine.state.TvmPathConstraints
import org.usvm.machine.types.TvmModel
import org.usvm.machine.types.TvmType
import org.usvm.machine.types.wrap
import org.usvm.solver.USatResult
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TvmLayeredModelTest {
    private val options = TvmOptions(solverTimeout = 10.seconds)
    private val components = TvmComponents(options)
    private val ctx = TvmContext(options, components)
    private val solver = ctx.solver<TvmType>()

    @AfterTest
    fun close() {
        components.close()
    }

    private fun symbol(name: String): UTrackedSymbol<KBvSort> = with(ctx) { mkTrackedSymbol(mkBvSort(32u), name) }

    private fun number(value: Int): KExpr<KBvSort> = with(ctx) { mkBv(value, mkBvSort(32u)) }

    private val x = symbol("x")
    private val y = symbol("y")
    private val z = symbol("z")

    private fun pathConstraints(vararg constraints: KExpr<KBoolSort>) =
        TvmPathConstraints(ctx, MutabilityOwnership()).also { pc -> constraints.forEach { pc += it } }

    private fun solve(pc: TvmPathConstraints): TvmModel {
        val result = solver.check(pc)
        assertIs<USatResult<org.usvm.model.UModelBase<TvmType>>>(result)
        return result.model.wrap(ctx)
    }

    @Test
    fun `slice keeps constraints connected through a shared subexpression or other constraints`() =
        with(ctx) {
            val sum = mkBvAddExpr(x, y)
            val pc = pathConstraints(mkBvSignedGreaterExpr(sum, number(0)), mkBvSignedGreaterExpr(z, number(5)))

            val slice = pc.sliceRelatedTo(this, listOf(mkBvSignedLessExpr(x, number(10))))

            assertEquals(setOf(TvmSymbolKey.Mock(x), TvmSymbolKey.Mock(y)), slice?.symbols)
            assertTrue(slice!!.constraints.none { collectSymbolKeys(this, it)!!.contains(TvmSymbolKey.Mock(z)) })
        }

    @Test
    fun `combined model takes solved symbols from the new model and the others from the old one`() =
        with(ctx) {
            val zConstraint = mkBvSignedGreaterExpr(z, number(5))
            val xConstraint = mkBvSignedGreaterExpr(x, number(0))
            val oldModel = solve(pathConstraints(zConstraint, xConstraint))
            val oldZ = oldModel.eval(z)

            val newConstraint = mkBvSignedLessExpr(x, mkBvNegationExpr(number(3)))
            val pc = pathConstraints(zConstraint, xConstraint)
            val slice = pc.sliceRelatedTo(this, listOf(newConstraint))
            assertEquals(setOf(TvmSymbolKey.Mock(x)), slice?.symbols)

            // the slice alone is UNSAT here: x > 0 and x < -3
            val sliced = solver.check(pc.withTvmConstraints(slice!!.constraints + newConstraint))
            assertTrue(sliced !is USatResult<*>)

            val relaxedPc = pathConstraints(zConstraint)
            val relaxedSlice = relaxedPc.sliceRelatedTo(this, listOf(newConstraint))!!
            val newModel = solve(relaxedPc.withTvmConstraints(relaxedSlice.constraints + newConstraint))
            val combined = oldModel.combinedWith(this, newModel, relaxedSlice.symbols)

            assertEquals(oldZ, combined.eval(z))
            assertTrue(combined.eval(newConstraint).isTrue)
            assertTrue(combined.eval(zConstraint).isTrue)
        }
}
