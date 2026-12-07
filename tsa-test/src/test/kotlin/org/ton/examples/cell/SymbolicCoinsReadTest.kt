package org.ton.examples.cell

import org.ton.test.utils.checkInvariants
import org.ton.test.utils.doesNotEndWithExitCode
import org.ton.test.utils.extractResource
import org.ton.test.utils.funcCompileAndAnalyzeAllMethods
import org.ton.test.utils.hasExitCode
import org.ton.test.utils.propertiesFound
import org.usvm.machine.TvmOptions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * `LDGRAMS` on a slice whose TL-B structure does not match the coins read reads the value directly
 * from the cell data, with a symbolic byte length.
 * The value and the position after it must be correct, with and without int-blasting.
 */
class SymbolicCoinsReadTest {
    private val path = "/cell/parse/load_symbolic_coins.fc"

    private val reachableExitCodes = listOf(1000, 1001, 1003, 1008, 1015, 1100, 1200)
    private val unreachableExitCodes = listOf(1996, 1997, 1998, 1999)

    @Test
    fun `symbolic coins read with yices`() = check(useIntBlasting = false)

    @Test
    fun `symbolic coins read with z3 int-blasting`() = check(useIntBlasting = true)

    private fun check(useIntBlasting: Boolean) {
        val options =
            TvmOptions(
                useIntBlasting = useIntBlasting,
                timeout = 3.minutes,
                analyzeBouncedMessaged = false,
                performAdditionalChecksWhileResolving = true,
            )
        val results =
            funcCompileAndAnalyzeAllMethods(
                extractResource(path),
                tvmOptions = options,
            )
        assertEquals(1, results.testSuites.size)
        val tests = results.testSuites.single()

        checkInvariants(tests, unreachableExitCodes.map { doesNotEndWithExitCode(it) })
        propertiesFound(tests, reachableExitCodes.map { hasExitCode(it) })
    }
}
