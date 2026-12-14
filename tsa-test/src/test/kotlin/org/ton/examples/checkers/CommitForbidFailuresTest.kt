package org.ton.examples.checkers

import org.ton.test.utils.assertPropertiesFound
import org.ton.test.utils.checkInvariants
import org.ton.test.utils.doesNotEndWithExitCode
import org.ton.test.utils.extractCheckerContractFromResource
import org.ton.test.utils.extractFuncContractFromResource
import org.ton.test.utils.hasExitCode
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmOptions
import org.usvm.machine.analyzeInterContract
import org.usvm.test.resolver.TvmSymbolicTestSuite
import kotlin.test.Test

/**
 * `tsa_forbid_failures` must not drop the executions that fail after COMMIT:
 * they change the contract state (and send the committed messages).
 */
class CommitForbidFailuresTest {
    private val checkerPath = "/checkers/commit-forbid-failures/checker.fc"
    private val contractPath = "/checkers/commit-forbid-failures/contract.fc"

    private fun analyze(enableOutMessageAnalysis: Boolean): TvmSymbolicTestSuite {
        val checker = extractCheckerContractFromResource(checkerPath)
        val contract = extractFuncContractFromResource(contractPath)

        return analyzeInterContract(
            listOf(checker, contract),
            startContractId = 0,
            methodId = TvmContext.RECEIVE_INTERNAL_ID,
            options = TvmOptions(enableOutMessageAnalysis = enableOutMessageAnalysis),
        )
    }

    @Test
    fun failureAfterCommitIsKept() {
        val tests = analyze(enableOutMessageAnalysis = false)

        tests.assertPropertiesFound(hasExitCode(101), hasExitCode(103))
        // failure without commit is still forbidden
        checkInvariants(tests, listOf(doesNotEndWithExitCode(102)))
    }

    @Test
    fun committedMessagesAreProcessedAfterFailure() {
        val tests = analyze(enableOutMessageAnalysis = true)

        // 1003 is thrown by the checker in on_out_message, so the committed message reached the action phase
        tests.assertPropertiesFound(hasExitCode(101), hasExitCode(1003))
        checkInvariants(tests, listOf(doesNotEndWithExitCode(102)))
    }
}
