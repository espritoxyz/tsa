package org.usvm.machine.intblast

import io.ksmt.expr.KExpr
import io.ksmt.solver.KSolver
import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.wrapper.bv2int.KBv2IntRewriter.SignednessMode
import io.ksmt.solver.wrapper.bv2int.KBv2IntRewriterConfig
import io.ksmt.solver.yices.KYicesSolver
import io.ksmt.solver.z3.KZ3Solver
import io.ksmt.sort.KBoolSort
import org.usvm.UBvSort
import org.usvm.UExpr
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.machine.TvmComponents
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmOptions
import org.usvm.machine.state.TvmPathConstraints
import org.usvm.machine.types.TvmType
import org.usvm.solver.USatResult
import org.usvm.solver.UUnsatResult
import java.math.BigInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Checks that [TvmSignedDivision] has the TVM semantics (`DIV`/`DIVC`/`DIVR`, `MULDIV`/`MULDIVC`/`MULDIVR`, ...)
 * in both encodings:
 *  - bit-vector lowering ([TvmSignedDivision.transformToBv]) solved by Yices;
 *  - int-blasting ([TvmBv2IntRewriter]) solved by Z3.
 *
 * For each pair `(x, y)` it checks that the result is uniquely equal to the reference value:
 * `x == a && y == b && div(x, y) == expected` is SAT, and `... && div(x, y) != expected` is UNSAT.
 */
class TvmSignedDivisionSolverTest {
    /** An operation under test: a division with some rounding, or the floor modulo. */
    private sealed interface Op {
        data class Div(
            val rounding: TvmDivisionRounding,
        ) : Op

        data object Mod : Op
    }

    private val options = TvmOptions()
    private val components = TvmComponents(options)
    private val ctx = TvmContext(options, components)

    @AfterTest
    fun close() {
        components.close()
    }

    private val smallValues = (-13..13).map { it.toBigInteger() }
    private val smallPairs =
        smallValues.flatMap { x ->
            smallValues.filter { it.signum() != 0 }.map { y -> x to y }
        }

    // operands of the size used by `MULDIV*` (513 bits): products of two 257-bit integers
    private val bigPairs: List<Pair<BigInteger, BigInteger>> =
        run {
            val big = BigInteger.TWO.pow(256) - BigInteger.ONE
            val x = big * (big - BigInteger.valueOf(12345))
            listOf(
                x to BigInteger.valueOf(7),
                x to BigInteger.valueOf(-7),
                -x to BigInteger.valueOf(7),
                -x to BigInteger.valueOf(-7),
                x to BigInteger.valueOf(-2),
                (x + BigInteger.ONE) to BigInteger.valueOf(-2),
                -(x + BigInteger.ONE) to BigInteger.valueOf(2),
                x to -big,
                -x to big,
                (big * BigInteger.valueOf(3) + BigInteger.ONE) to big.negate(),
            )
        }

    @Test
    fun floorDivisionWithYices() = checkWithBvLowering(Op.Div(TvmDivisionRounding.FLOOR))

    @Test
    fun ceilDivisionWithYices() = checkWithBvLowering(Op.Div(TvmDivisionRounding.CEIL))

    @Test
    fun nearestDivisionWithYices() = checkWithBvLowering(Op.Div(TvmDivisionRounding.NEAREST))

    @Test
    fun moduloWithYices() = checkWithBvLowering(Op.Mod)

    @Test
    fun floorDivisionWithZ3IntBlasting() = checkWithIntBlasting(Op.Div(TvmDivisionRounding.FLOOR))

    @Test
    fun ceilDivisionWithZ3IntBlasting() = checkWithIntBlasting(Op.Div(TvmDivisionRounding.CEIL))

    @Test
    fun nearestDivisionWithZ3IntBlasting() = checkWithIntBlasting(Op.Div(TvmDivisionRounding.NEAREST))

    @Test
    fun moduloWithZ3IntBlasting() = checkWithIntBlasting(Op.Mod)

    @Test
    fun divisionWithProductionSolverYicesMode() = checkWithProductionSolver(useIntBlasting = false)

    @Test
    fun divisionWithProductionSolverZ3Mode() = checkWithProductionSolver(useIntBlasting = true)

    @Test
    fun referenceMatchesTvm() {
        // values obtained from the TVM (fift `runvmcode`)
        val divr =
            listOf(1 to -2, 3 to -2, -1 to -2, -3 to -2, -1 to 2, 1 to 2, 7 to -2, -7 to 2, 5 to -3, -5 to 3)
        assertEquals(listOf(0, -1, 1, 2, 0, 1, -3, -3, -2, -2), divr.map { (x, y) -> nearest(x, y) })

        val divc = listOf(7 to -2, -7 to 2, -7 to -2, 7 to 2, 6 to -2)
        assertEquals(listOf(-3, -3, 4, 4, -3), divc.map { (x, y) -> ceil(x, y) })

        val div = listOf(7 to -2, -7 to 2, -7 to -2, 7 to 2)
        assertEquals(listOf(-4, -4, 3, 3), div.map { (x, y) -> floor(x, y) })

        val mod = listOf(7 to -2, -7 to 2, -7 to -2, 7 to 2)
        assertEquals(
            listOf(-1, 1, -1, 1),
            mod.map { (x, y) ->
                reference(x.toBigInteger(), y.toBigInteger(), Op.Mod).toInt()
            },
        )
    }

    private fun nearest(
        x: Int,
        y: Int,
    ) = reference(x.toBigInteger(), y.toBigInteger(), Op.Div(TvmDivisionRounding.NEAREST)).toInt()

    private fun ceil(
        x: Int,
        y: Int,
    ) = reference(x.toBigInteger(), y.toBigInteger(), Op.Div(TvmDivisionRounding.CEIL)).toInt()

    private fun floor(
        x: Int,
        y: Int,
    ) = reference(x.toBigInteger(), y.toBigInteger(), Op.Div(TvmDivisionRounding.FLOOR)).toInt()

    private fun checkWithBvLowering(op: Op) {
        val lowering = TvmBvNonRecursiveTransformer(ctx)
        KYicesSolver(ctx).use { solver ->
            checkAllPairs(op, solver) { lowering.apply(it) }
        }
    }

    private fun checkWithIntBlasting(op: Op) {
        val intSolver =
            TvmBv2IntSolver(
                ctx,
                KZ3Solver(ctx),
                KBv2IntRewriterConfig(signednessMode = SignednessMode.SIGNED),
            )
        intSolver.use { solver ->
            checkAllPairs(op, solver) { it }
        }
    }

    private fun checkAllPairs(
        op: Op,
        solver: KSolver<*>,
        prepare: (KExpr<KBoolSort>) -> KExpr<KBoolSort>,
    ) {
        val cases =
            smallPairs.map { Triple(it.first, it.second, ctx.int257sort as UBvSort) } +
                bigPairs.map { Triple(it.first, it.second, ctx.int257Ext256Sort as UBvSort) }

        for ((a, b, sort) in cases) {
            val expected = reference(a, b, op)
            val (eqCondition, neqCondition) = conditions(a, b, expected, sort, op)

            assertEquals(
                KSolverStatus.SAT,
                solver.checkOne(prepare(eqCondition)),
                "$op: $a, $b must give $expected",
            )
            assertEquals(
                KSolverStatus.UNSAT,
                solver.checkOne(prepare(neqCondition)),
                "$op: $a, $b must give only $expected",
            )
        }
    }

    private fun checkWithProductionSolver(useIntBlasting: Boolean) {
        val prodOptions = TvmOptions(useIntBlasting = useIntBlasting, solverTimeout = 10.seconds)
        TvmComponents(prodOptions).use { prodComponents ->
            val prodCtx = TvmContext(prodOptions, prodComponents)
            val solver = prodCtx.solver<TvmType>()

            val cases =
                listOf(
                    BigInteger.valueOf(7) to BigInteger.valueOf(-2),
                    BigInteger.valueOf(-7) to BigInteger.valueOf(2),
                    BigInteger.valueOf(-7) to BigInteger.valueOf(-2),
                    BigInteger.valueOf(1) to BigInteger.valueOf(-2),
                    BigInteger.valueOf(-5) to BigInteger.valueOf(3),
                    BigInteger.valueOf(12) to BigInteger.valueOf(-4),
                ) + bigPairs.take(4)

            val ops = TvmDivisionRounding.entries.map { Op.Div(it) } + Op.Mod
            for (op in ops) {
                for ((a, b) in cases) {
                    val sort = prodCtx.int257Ext256Sort
                    val expected = reference(a, b, op)
                    val (eqCondition, neqCondition) =
                        conditions(a, b, expected, sort, op, prodCtx)

                    val sat = solver.check(constraints(prodCtx, eqCondition))
                    assertIs<USatResult<*>>(sat, "$op: $a, $b must give $expected")

                    val unsat = solver.check(constraints(prodCtx, neqCondition))
                    assertIs<UUnsatResult<*>>(unsat, "$op: $a, $b must give only $expected")
                }
            }
        }
    }

    private fun constraints(
        tvmCtx: TvmContext,
        condition: KExpr<KBoolSort>,
    ) = TvmPathConstraints(tvmCtx, MutabilityOwnership()).also { it += condition }

    /**
     * Returns `(x == a && y == b && op(x, y) == expected, x == a && y == b && op(x, y) != expected)`
     * with symbolic `x` and `y`, so that the operation is not simplified to a constant.
     */
    private fun conditions(
        a: BigInteger,
        b: BigInteger,
        expected: BigInteger,
        sort: UBvSort,
        op: Op,
        tvmCtx: TvmContext = ctx,
    ): Pair<KExpr<KBoolSort>, KExpr<KBoolSort>> =
        with(tvmCtx) {
            // the names depend on the sort: the int-blasting solver caches the range of a variable by its name
            val x: UExpr<UBvSort> = mkConst("x_${sort.sizeBits}", sort)
            val y: UExpr<UBvSort> = mkConst("y_${sort.sizeBits}", sort)
            val result =
                when (op) {
                    is Op.Div -> mkTvmSignedDiv(x, y, op.rounding)
                    Op.Mod -> mkTvmSignedMod(x, y)
                }
            check(result is TvmSignedDivision<*> || result is TvmSignedModulo<*>) {
                "The operation must not be simplified: $result"
            }

            val inputs = mkAnd(mkEq(x, mkBv(a, sort)), mkEq(y, mkBv(b, sort)))
            val expectedValue = mkBv(expected, sort)
            mkAnd(inputs, mkEq(result, expectedValue)) to mkAnd(inputs, mkNot(mkEq(result, expectedValue)))
        }

    private fun KSolver<*>.checkOne(condition: KExpr<KBoolSort>): KSolverStatus {
        push()
        try {
            assert(condition)
            return check(SOLVER_TIMEOUT)
        } finally {
            pop()
        }
    }

    companion object {
        private val SOLVER_TIMEOUT = 10.seconds

        private fun floorDiv(
            x: BigInteger,
            y: BigInteger,
        ): BigInteger {
            val (q, r) = x.divideAndRemainder(y) // truncated
            return if (r.signum() != 0 && r.signum() != y.signum()) q - BigInteger.ONE else q
        }

        /**
         * TVM semantics: `DIV` rounds towards -infinity, `DIVC` towards +infinity,
         * `DIVR` to the nearest, halves towards +infinity; `MOD` is `x - y * floor(x / y)`.
         */
        private fun reference(
            x: BigInteger,
            y: BigInteger,
            op: Op,
        ): BigInteger =
            when (op) {
                is Op.Div ->
                    when (op.rounding) {
                        TvmDivisionRounding.FLOOR -> floorDiv(x, y)
                        TvmDivisionRounding.CEIL -> -floorDiv(-x, y)
                        TvmDivisionRounding.NEAREST -> floorDiv(x * BigInteger.TWO + y, y * BigInteger.TWO)
                    }
                Op.Mod -> x - y * floorDiv(x, y)
            }
    }
}
