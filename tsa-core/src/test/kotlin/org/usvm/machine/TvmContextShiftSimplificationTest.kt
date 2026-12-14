package org.usvm.machine

import io.ksmt.solver.KSolverStatus
import io.ksmt.solver.yices.KYicesSolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class TvmContextShiftSimplificationTest {
    @Test
    fun repeatedTruncationUsesOnePairOfShifts() {
        val options = TvmOptions()
        val components = TvmComponents(options)
        try {
            val context = TvmContext(options, components)
            with(context) {
                for (width in listOf(8u, 1023u)) {
                    val sort = mkBvSort(width)
                    val x = mkConst("x", sort)
                    val shift = mkConst("shift", sort)
                    val once = mkBvShiftLeftExpr(mkBvLogicalShiftRightExpr(x, shift), shift)
                    val twice = mkBvShiftLeftExpr(mkBvLogicalShiftRightExpr(once, shift), shift)
                    assertEquals(once, twice)
                    if (width == 8u) {
                        val reference =
                            mkBvShiftLeftExprNoSimplify(
                                mkBvLogicalShiftRightExprNoSimplify(once, shift),
                                shift,
                            )
                        KYicesSolver(this).use { solver ->
                            solver.assert(mkNot(mkEq(reference, twice)))
                            assertEquals(KSolverStatus.UNSAT, solver.check(3.seconds))
                        }
                    }
                }
            }
        } finally {
            components.close()
        }
    }
}
