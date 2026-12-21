package org.usvm.machine.slicing

import io.ksmt.expr.KApp
import io.ksmt.expr.KExpr
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KBvSort
import org.ton.bytecode.TvmFieldImpl
import org.usvm.INITIAL_STATIC_ADDRESS
import org.usvm.UTrackedSymbol
import org.usvm.api.readField
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.isTrue
import org.usvm.machine.TvmComponents
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmOptions
import org.usvm.machine.state.TvmPathConstraints
import org.usvm.machine.types.TvmCellType
import org.usvm.machine.types.TvmModel
import org.usvm.machine.types.TvmType
import org.usvm.machine.types.wrap
import org.usvm.memory.UMemory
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

    // the engine reads cell data only through TvmCellDataFieldManager; an equal field gives the same reading here
    private val cellData =
        with(ctx) {
            val memory = UMemory<TvmType, Any?>(this, MutabilityOwnership(), pathConstraints().typeConstraints)
            memory.readField(mkConcreteHeapRef(INITIAL_STATIC_ADDRESS), TvmFieldImpl(TvmCellType, "data"), cellDataSort)
        }

    /** Bits [low]..[high] of [cellData] taken the way slice loads take them: a shift and an extract. */
    private fun dataBits(
        high: Int,
        low: Int,
    ): KExpr<KBvSort> =
        with(ctx) {
            mkBvExtractExpr(high - low, 0, mkBvLogicalShiftRightExpr(cellData, mkBv(low, cellDataSort)))
        }

    private fun bitsEqual(
        high: Int,
        low: Int,
        value: Int,
    ) = with(ctx) { dataBits(high, low) eq mkBv(value, (high - low + 1).toUInt()) }

    @Test
    fun `loads of different bits of a cell do not relate constraints`() =
        with(ctx) {
            val lowByte = bitsEqual(7, 0, 5)
            val nextByte = bitsEqual(15, 8, 6)
            val pc = pathConstraints(lowByte, nextByte)

            val maybeBit = bitsEqual(16, 16, 1)
            assertEquals(emptyList(), pc.sliceRelatedTo(this, listOf(maybeBit))?.constraints)

            val overlapping = bitsEqual(11, 4, 0)
            assertEquals(setOf(lowByte, nextByte), pc.sliceRelatedTo(this, listOf(overlapping))?.constraints?.toSet())

            val wholeData = mkBvUnsignedGreaterExpr(cellData, mkBv(0, cellDataSort))
            assertEquals(setOf(lowByte, nextByte), pc.sliceRelatedTo(this, listOf(wholeData))?.constraints?.toSet())
        }

    /** Checks [pc] with [newConstraint] as the engine does and returns the model and the constraints sent. */
    private fun checkSliced(
        pc: TvmPathConstraints,
        model: TvmModel,
        newConstraint: KExpr<KBoolSort>,
    ): Pair<TvmModel, List<KExpr<KBoolSort>>> {
        val sent = mutableListOf<KExpr<KBoolSort>>()
        val result =
            pc.checkSliced(ctx, model, listOf(newConstraint)) { query, _ ->
                sent += (query as TvmPathConstraints).tvmConstraintsSequence()
                solver.check(query)
            }
        assertIs<USatResult<TvmModel>>(result)
        pc += newConstraint
        return result.model to sent
    }

    @Test
    fun `combined model takes solved bits of cell data from the new model and the other bits from the old one`() =
        with(ctx) {
            val lowByte = bitsEqual(7, 0, 5)
            val nextByte = bitsEqual(15, 8, 6)
            val pc = pathConstraints(lowByte, nextByte)
            val oldModel = solve(pc)

            val maybeBit = bitsEqual(16, 16, 1)
            val (combined, _) = checkSliced(pc, oldModel, maybeBit)

            assertTrue(combined.eval(lowByte).isTrue)
            assertTrue(combined.eval(nextByte).isTrue)
            assertTrue(combined.eval(maybeBit).isTrue)

            val newLowByte = bitsEqual(3, 0, 9)
            val pcWithoutLowByte = pathConstraints(nextByte, maybeBit)
            val (combinedTwice, _) = checkSliced(pcWithoutLowByte, combined, newLowByte)

            assertTrue(combinedTwice.eval(newLowByte).isTrue)
            assertTrue(combinedTwice.eval(nextByte).isTrue)
            assertTrue(combinedTwice.eval(maybeBit).isTrue)
            // bits next to the newly solved ones still come from the first model: 5 has zero high bits
            assertEquals(mkBv(0, 4u), combinedTwice.eval(dataBits(7, 4)))
        }

    @Test
    fun `solver gets only the bits of cell data the slice reads`() =
        with(ctx) {
            val lowByte = bitsEqual(7, 0, 5)
            val pc = pathConstraints(lowByte)
            val oldModel = solve(pc)

            // overlaps the low byte, so its bits 0..3 and 4..7 and the new ones 8..11 are separate parts
            val overlapping = bitsEqual(11, 4, 0x30)
            val (model, sent) = checkSliced(pc, oldModel, overlapping)

            assertTrue(sent.isNotEmpty())
            assertTrue(sent.none { cellData in it.subexpressions() })
            assertTrue(model.eval(lowByte).isTrue)
            assertTrue(model.eval(overlapping).isTrue)
            assertEquals(mkBv(0x305, 12u), model.eval(dataBits(11, 0)))
        }

    @Test
    fun `data read as a whole is not split`() =
        with(ctx) {
            val lowByte = bitsEqual(7, 0, 5)
            val pc = pathConstraints(lowByte)
            val oldModel = solve(pc)

            val wholeData = mkBvUnsignedLessExpr(cellData, mkBv(0x100, cellDataSort))
            val (model, sent) = checkSliced(pc, oldModel, wholeData)

            assertTrue(sent.all { cellData in it.subexpressions() })
            assertTrue(model.eval(lowByte).isTrue)
            assertTrue(model.eval(wholeData).isTrue)
        }

    private fun KExpr<*>.subexpressions(): Set<KExpr<*>> {
        val result = mutableSetOf<KExpr<*>>()
        val stack = ArrayDeque(listOf(this))
        while (stack.isNotEmpty()) {
            val expr = stack.removeLast()
            if (result.add(expr) && expr is KApp<*, *>) {
                stack.addAll(expr.args)
            }
        }
        return result
    }
}
