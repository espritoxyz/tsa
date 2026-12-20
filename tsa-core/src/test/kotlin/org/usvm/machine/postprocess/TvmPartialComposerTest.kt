package org.usvm.machine.postprocess

import io.ksmt.expr.KExpr
import io.ksmt.sort.KBvSort
import org.ton.bytecode.TvmCodeBlock
import org.ton.bytecode.TvmFieldImpl
import org.usvm.UExpr
import org.usvm.api.readField
import org.usvm.api.writeField
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.constraints.UEqualityConstraints
import org.usvm.constraints.UTypeConstraints
import org.usvm.machine.TvmComponents
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmOptions
import org.usvm.machine.intblast.TvmSignedDivision
import org.usvm.machine.state.TvmPathConstraints
import org.usvm.machine.types.TvmCellType
import org.usvm.machine.types.TvmType
import org.usvm.memory.UMemory
import org.usvm.solver.UUnsatResult
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TvmPartialComposerTest {
    private val options = TvmOptions()
    private val components = TvmComponents(options)
    private val ctx = TvmContext(options, components)

    @AfterTest
    fun close() {
        components.close()
    }

    private val ownership = MutabilityOwnership()
    private val memory =
        UMemory<TvmType, TvmCodeBlock>(
            ctx,
            ownership,
            UTypeConstraints(ownership, ctx.typeSystem(), UEqualityConstraints(ctx, ownership)),
        )

    private val dataField = TvmFieldImpl(TvmCellType, "data")
    private val bv32 = ctx.mkBvSort(32u)
    private val bv16 = ctx.mkBvSort(16u)

    private fun symbol(name: String): UExpr<KBvSort> = ctx.mkTrackedSymbol(bv32, name)

    private fun number(value: Int): KExpr<KBvSort> = ctx.mkBv(value, bv32)

    private fun int(name: String) = ctx.mkTrackedSymbol(ctx.int257sort, name)

    private fun composer(vararg fixations: FixationResult): TvmPartialComposer {
        val substitution = assertNotNull(TvmFixationSubstitution().with(fixations.flatMap { it.fixations }))
        return TvmPartialComposer(ctx, substitution)
    }

    @Test
    fun `composition without known values keeps expressions`() =
        with(ctx) {
            val cell = memory.allocStatic(TvmCellType)
            val other = memory.allocStatic(TvmCellType)
            memory.writeField(other, dataField, bv32, number(5), trueExpr)
            val data = memory.readField(cell, dataField, bv32)
            val x = symbol("x")
            val expr = mkBvSignedGreaterExpr(mkBvAddExpr(x, data), number(1))
            val division = mkTvmSignedDiv(int("a"), int("b"))
            val withDivision = mkEq(division, mkBv(3, int257sort))

            assertIs<TvmSignedDivision<*>>(division)
            val unrelated = composer(fixationOf(symbol("y"), number(7)))
            assertSame(expr, unrelated.compose(expr))
            assertSame(withDivision, unrelated.compose(withDivision))
        }

    @Test
    fun `known mock folds arithmetic over it`() =
        with(ctx) {
            val x = symbol("x")
            val y = symbol("y")
            val constraint = mkEq(mkTvmMul(x, y), number(12))

            val composed = composer(fixationOf(x, number(3)), fixationOf(y, number(4))).compose(constraint)

            assertEquals(trueExpr, composed)
        }

    @Test
    fun `known division arguments fold the division`() =
        with(ctx) {
            val x = int("x")
            val constraint = mkEq(mkTvmSignedDiv(x, mkBv(4, int257sort)), mkBv(2, int257sort))

            assertEquals(trueExpr, composer(fixationOf(x, mkBv(9, int257sort))).compose(constraint))
            assertEquals(falseExpr, composer(fixationOf(x, mkBv(12, int257sort))).compose(constraint))
        }

    @Test
    fun `fixed prefix of a field keeps the rest symbolic`() =
        with(ctx) {
            val cell = memory.allocStatic(TvmCellType)
            val data = memory.readField(cell, dataField, bv32)
            val prefix = mkBvExtractExpr(31, 24, data)
            val fixation = fixationOf(prefix, mkBv(0xAB, 8u))
            assertEquals(1, fixation.fixations.size)
            assertTrue(fixation.residual.isEmpty())

            val composer = composer(fixation)
            assertEquals(mkBv(0xAB, 8u), composer.compose(prefix))

            val rest = mkBvExtractExpr(23, 0, data)
            assertSame(rest, composer.compose(rest))
        }

    @Test
    fun `fixation through a constant shift`() =
        with(ctx) {
            val cell = memory.allocStatic(TvmCellType)
            val data = memory.readField(cell, dataField, bv32)
            // the way the data of a cell is read: shift right, then take the lowest bits
            val read = mkBvExtractExpr(7, 0, mkBvLogicalShiftRightExpr(data, number(24)))
            val fixation = fixationOf(read, mkBv(0x5C, 8u))
            assertTrue(fixation.residual.isEmpty())

            assertEquals(mkBv(0x5C, 8u), composer(fixation).compose(mkBvExtractExpr(31, 24, data)))
        }

    @Test
    fun `field written at the same address is not substituted`() =
        with(ctx) {
            val cell = memory.allocStatic(TvmCellType)
            val other = memory.allocStatic(TvmCellType)
            val guard = mkTrackedSymbol(boolSort, "guard")
            memory.writeField(other, dataField, bv16, mkBv(1, bv16), guard)
            val otherRead = memory.readField(other, dataField, bv16)
            val cellRead = memory.readField(cell, dataField, bv16)

            // a write to another address does not change the value of the field at [cell]
            assertTrue(fixationOf(cellRead, mkBv(2, bv16)).residual.isEmpty())
            // the value at [other] is not its input value
            assertTrue(fixationOf(otherRead, mkBv(2, bv16)).fixations.isEmpty())
        }

    @Test
    fun `fixations of an atom are merged and contradictions are found`() =
        with(ctx) {
            val x = symbol("x")
            val high = fixationOf(mkBvExtractExpr(31, 16, x), mkBv(0x1234, bv16))
            val low = fixationOf(mkBvExtractExpr(15, 0, x), mkBv(0x5678, bv16))

            assertEquals(number(0x12345678), composer(high, low).compose(x))

            val conflicting = fixationOf(mkBvExtractExpr(23, 8, x), mkBv(0, bv16))
            assertNull(TvmFixationSubstitution().with((high and conflicting).fixations))
        }

    private fun assertEquivalent(fixation: FixationResult): Unit =
        with(ctx) {
            val decomposed = mkAnd(fixation.fixations.map { it.toConstraint(this) } + fixation.residual)
            val pc = TvmPathConstraints(this, MutabilityOwnership())
            pc += mkNot(mkEq(decomposed, fixation.toConstraint(this)))
            assertIs<UUnsatResult<*>>(solver<TvmType>().check(pc))
            Unit
        }

    @Test
    fun `decomposition is equivalent to the original equality`(): Unit =
        with(ctx) {
            val cell = memory.allocStatic(TvmCellType)
            val data = memory.readField(cell, dataField, bv32)
            val x = symbol("x")
            val c = mkTrackedSymbol(boolSort, "c")
            val shifted = mkBvExtractExpr(11, 0, mkBvLogicalShiftRightExpr(mkBvConcatExpr(x, data), mkBv(30, 64u)))
            assertEquivalent(fixationOf(shifted, mkBv(0xABC, 12u)))

            val extended = mkBvZeroExtensionExpr(16, mkBvExtractExpr(15, 0, x))
            assertEquivalent(fixationOf(extended, number(0x1234)))

            val ite = mkIte(c, number(0), x)
            val iteFixation = fixationOf(ite, number(5))
            assertEquals(1, iteFixation.fixations.size)
            assertEquivalent(iteFixation)
        }

    @Test
    fun `unsupported form is kept as residual`() =
        with(ctx) {
            val x = symbol("x")
            val y = symbol("y")
            val fixation = fixationOf(mkBvAddExpr(x, y), number(3))

            assertTrue(fixation.fixations.isEmpty())
            assertEquals(listOf(mkEq(mkBvAddExpr(x, y), number(3))), fixation.residual.toList())
        }
}
