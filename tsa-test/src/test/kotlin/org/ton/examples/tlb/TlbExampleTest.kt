package org.ton.examples.tlb

import org.ton.test.utils.executionCode
import org.ton.test.utils.extractResource
import org.ton.test.utils.funcCompileAndAnalyzeAllMethods
import org.ton.test.utils.testOptionsToAnalyzeSpecificMethod
import org.usvm.machine.TvmOptions
import org.usvm.test.resolver.TvmSymbolicTest
import org.usvm.test.resolver.TvmSymbolicTestFull
import kotlin.test.Test
import kotlin.test.assertTrue

class TlbTest {
    fun List<TvmSymbolicTest>.toExitCodes() =
        map {
            it.executionCode()
        }

    @Test
    fun testStore1Store1Load2() {
        val path = "/tlb/store-1-store-1-load-2.fc"
        assertNoTlbMissesInAnalysis(path)
    }

    @Test
    fun testStoreZeroesLoadAddress() {
        val path = "/tlb/store-256-zeroes-load-addr.fc"
        assertNoTlbMissesInAnalysis(path)
    }

    @Test
    fun copyingConstantTailOfSymbolicCellPreservesTlb() {
        assertNoTlbMissesInAnalysis("/tlb/copy-constant-tail.fc")
    }

    @Test
    fun differentLengthComparisonPreservesTlbForLaterReads() {
        val tests =
            funcCompileAndAnalyzeAllMethods(
                extractResource("/tlb/compare-then-load.fc"),
                tvmOptions = TvmOptions(collectTlbMemoryStats = true, analyzeBouncedMessaged = false),
            ).testSuites.single()

        val exitCodes = tests.toExitCodes()
        assertTrue(exitCodes.containsAll(listOf(500, 501, 502)))
        assertTrue(exitCodes.none { it == 400 || it == 401 })
        val differentLengths = tests.filterIsInstance<TvmSymbolicTestFull>().filter { it.executionCode() == 500 }
        assertTrue(differentLengths.isNotEmpty())
        assertTrue(
            differentLengths.all { it.debugInfo.tlbMemoryMisses == 0 },
            "SDEQ forced a later LDU to read raw bits",
        )
    }

    @Test
    fun loadsFromInputDictValuesInLoop() {
        val tests =
            funcCompileAndAnalyzeAllMethods(
                extractResource("/tlb/input-dict-value-ite.fc"),
                tvmOptions = TvmOptions(quietMode = false, analyzeBouncedMessaged = false),
            ).testSuites.single()

        assertTrue(tests.toExitCodes().containsAll(listOf(200, 201)))
    }

    private fun assertNoTlbMissesInAnalysis(path: String) {
        val resourcePath = extractResource(path)
        val symbolicResult =
            funcCompileAndAnalyzeAllMethods(
                resourcePath,
                tvmOptions = testOptionsToAnalyzeSpecificMethod.copy(collectTlbMemoryStats = true),
            )
        val tests = symbolicResult.testSuites.single()
        val assertionViolations = tests.toExitCodes().filter { it in 400..499 }
        if (assertionViolations.isNotEmpty()) {
            assert(false) { "Found assertion violations: $assertionViolations" }
        }
        assert(tests.toExitCodes().any { it == 500 }) { "No successfull execution found" }
        tests.filterIsInstance<TvmSymbolicTestFull>().filter { it.executionCode() == 500 }.forEach {
            assert(it.debugInfo.tlbMemoryMisses == 0) { "TLb memory miss detected" }
        }
    }
}
