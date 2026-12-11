package org.ton.examples.fees.forward

import org.ton.test.utils.assertPropertiesFound
import org.ton.test.utils.extractResource
import org.ton.test.utils.funcAnalyzer
import org.ton.test.utils.hasExitCode
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmManualStateProcessor
import org.usvm.machine.TvmOptions
import org.usvm.machine.analyzeSpecificMethod
import org.usvm.machine.state.InsufficientFunds
import org.usvm.machine.state.TvmState
import kotlin.test.Test
import kotlin.test.assertTrue

class ConcreteForwardFeeTest {
    private val sender = "/fees/forward/concrete-body/sender.fc"

    @Test
    fun `forward fee of a message with concrete body is not symbolic`() {
        val contract = funcAnalyzer.convertToTvmContractCode(extractResource(sender))
        val statesWithSymbolicFwdFee = mutableListOf<TvmState>()
        val stateProcessor =
            object : TvmManualStateProcessor() {
                override fun postProcessBeforePartialConcretization(state: TvmState): List<TvmState> {
                    if (state.forwardFees.isNotEmpty()) {
                        statesWithSymbolicFwdFee += state
                    }
                    return super.postProcessBeforePartialConcretization(state)
                }
            }

        val tests =
            analyzeSpecificMethod(
                contract,
                TvmContext.RECEIVE_INTERNAL_ID,
                tvmOptions = TvmOptions(enableOutMessageAnalysis = true, analyzeBouncedMessaged = false),
                manualStateProcessor = stateProcessor,
            )

        tests.assertPropertiesFound(hasExitCode(InsufficientFunds.EXIT_CODE))
        assertTrue(statesWithSymbolicFwdFee.isEmpty(), "Forward fee of a concrete message is a symbol")
    }
}
