package org.ton.examples.division

import org.ton.test.gen.dsl.render.TsRenderer
import org.ton.test.utils.TvmTestExecutor
import org.ton.test.utils.extractResource
import org.ton.test.utils.funcCompileAndAnalyzeAllMethods
import org.ton.test.utils.hasExitCode
import org.ton.test.utils.propertiesFound
import org.usvm.machine.TvmOptions
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Divisions with floor, ceil and nearest rounding on symbolic operands, including negative divisors.
 * Every found input must give the same exit code in the sandbox.
 *
 * Only the int-blasting mode is checked: without it, 257-bit divisions go to the bit-vector solver,
 * which mostly answers UNKNOWN on them. The bit-vector lowering itself is checked in `TvmSignedDivisionSolverTest`.
 */
class SymbolicDivisionRoundingTest {
    private val path = "/division/rounding/symbolic_rounding.fc"

    private val reachableExitCodes = (101..110).toList()

    @Test
    fun `symbolic division rounding`() {
        val resourcePath = extractResource(path)
        val options =
            TvmOptions(
                analyzeBouncedMessaged = false,
                performAdditionalChecksWhileResolving = true,
            )
        val results = funcCompileAndAnalyzeAllMethods(resourcePath, tvmOptions = options)
        assertEquals(1, results.testSuites.size)
        val tests = results.testSuites.single()

        propertiesFound(tests, reachableExitCodes.map { hasExitCode(it) })

        TvmTestExecutor.executeGeneratedTests(tests, resourcePath, TsRenderer.ContractType.Func)
    }
}
