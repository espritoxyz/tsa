package org.ton.examples.checkers

import org.junit.jupiter.api.Tag
import org.ton.TvmContractHandlers
import org.ton.bitstring.BitString
import org.ton.cell.Cell
import org.ton.cell.CellBuilder
import org.ton.communicationSchemeFromJson
import org.ton.test.utils.FIFT_STDLIB_RESOURCE
import org.ton.test.utils.assertInvariantsHold
import org.ton.test.utils.assertPropertiesFound
import org.ton.test.utils.checkInvariants
import org.ton.test.utils.doesNotEndWithExitCode
import org.ton.test.utils.exitCode
import org.ton.test.utils.extractCheckerContractFromResource
import org.ton.test.utils.extractFuncContractFromResource
import org.ton.test.utils.extractResource
import org.ton.test.utils.hasExitCode
import org.ton.test.utils.propertiesFound
import org.usvm.machine.ExploreExitCodesStopStrategy
import org.usvm.machine.IntercontractOptions
import org.usvm.machine.TactSourcesDescription
import org.usvm.machine.TvmConcreteContractData
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmOptions
import org.usvm.machine.analyzeInterContract
import org.usvm.machine.getFuncContract
import org.usvm.machine.getTactContract
import org.usvm.machine.state.ContractId
import org.usvm.machine.state.TvmDoubleSendRemainingValue
import org.usvm.test.resolver.TvmExecutionWithSoftFailure
import org.usvm.test.resolver.TvmSuccessfulExecution
import org.usvm.test.resolver.TvmSymbolicTestFull
import org.usvm.test.resolver.TvmTestFailure
import org.usvm.test.resolver.TvmTestInput
import org.usvm.test.resolver.TvmTestResult
import kotlin.io.path.readText
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Tag("intercontract")
class CheckersTest {
    private val internalCallChecker = "/checkers/send_internal.fc"
    private val internalCallCheckerWithCapture = "/checkers/send_internal_with_capture.fc"
    private val externalCallCheckerWithCapture = "/checkers/send_external_with_capture.fc"
    private val balancePath = "/args/balance.fc"
    private val balanceExternalPath = "/args/balance_external.fc"
    private val getC4CheckerPath = "/checkers/get_c4.fc"
    private val setC4CheckerPath = "/checkers/set_c4.fc"
    private val getBalanceCheckerPath = "/checkers/get_balance.fc"
    private val emptyContractPath = "/empty_contract.fc"
    private val tactConfig = "/tact/tact.config.json"
    private val pathExplosionChecker = "/checkers/int_optimization.fc"
    private val forkWithoutSolverChecker = "/checkers/fork_without_solver.fc"

    private object TransactionRollBackTestData {
        const val SENDER = "/checkers/transaction-rollback/sender-checker.fc"
        const val RECEIVER = "/checkers/transaction-rollback/receiver.fc"
    }

    private object OnOutMessageTestData {
        const val CHECKER = "/checkers/on-out-message-test/checker.fc"
        const val CHECKER_FAIL = "/checkers/on-out-message-test/checker_fail.fc"
        const val SENDER = "/checkers/on-out-message-test/sender.fc"
        const val RECEIVER = "/checkers/on-out-message-test/receiver.fc"
        const val SCHEME = "/checkers/on-out-message-test/communication-scheme.json"
    }

    private object OnOutMessageCounterTestData {
        const val CHECKER = "/checkers/on-out-message-counter-test/checker.fc"
        const val SENDER = "/checkers/on-out-message-counter-test/sender.fc"
        const val RECEIVER = "/checkers/on-out-message-counter-test/receiver.fc"
        const val SCHEME = "/checkers/on-out-message-counter-test/communication-scheme.json"
    }

    private object MsgIdsWithoutOnOutMessageTestData {
        const val CHECKER = "/checkers/msg-ids-without-on-out-message/checker.fc"
        const val SENDER = "/checkers/msg-ids-without-on-out-message/sender.fc"
    }

    private object MsgIdAfterCatchTestData {
        const val CHECKER = "/checkers/msg-id-after-catch/checker.fc"
        const val SENDER = "/checkers/msg-id-after-catch/sender.fc"
    }

    private object BodyAsRefTest {
        const val CHECKER = "/checkers/body-as-ref-test/checker.fc"
        const val SENDER = "/checkers/body-as-ref-test/sender.fc"
    }

    private object GetC5 {
        const val CHECKER = "/checkers/get-c5/checker.fc"
        const val SENDER = "/checkers/get-c5/sender.fc"
    }

    private object OnComputePhaseExitTestData {
        const val CHECKER = "/checkers/on-compute-phase-exit-test/checker.fc"
        const val CHECKER_FAIL = "/checkers/on-compute-phase-exit-test/checker_fail.fc"
        const val SENDER = "/checkers/on-compute-phase-exit-test/sender.fc"
        const val RECEIVER_NO_THROW = "/checkers/on-compute-phase-exit-test/receiver-nothrow.fc"
        const val RECEIVER_THROW = "/checkers/on-compute-phase-exit-test/receiver-throw.fc"
        const val SCHEME = "/checkers/on-compute-phase-exit-test/communication-scheme.json"
    }

    private object OnComputePhaseExitStopOnFirstErrorTestData {
        const val CHECKER = "/checkers/on-compute-phase-exit-stop-on-first-error-test/checker.fc"
        const val SENDER = "/checkers/on-compute-phase-exit-stop-on-first-error-test/sender.fc"
    }

    private object TimeTickingTestData {
        const val CHECKER = "/checkers/time/checker.fc"
        const val CONTRACT = "/checkers/time/time_dependant_contract.fc"
    }

    private object AcceptTestData {
        const val CHECKER = "/checkers/accept/checker.fc"
        const val CONTRACT = "/checkers/accept/contract_with_external.fc"
    }

    private object SendWithBodyExternalTestData {
        const val CHECKER = "/checkers/send-with-body/checker_external.fc"
        const val CONTRACT = "/checkers/send-with-body/contract_with_external.fc"
    }

    private object SendWithBodyInternalTestData {
        const val CHECKER = "/checkers/send-with-body/checker_internal.fc"
        const val CONTRACT = "/checkers/send-with-body/contract_with_internal.fc"
    }

    private object FunctionalDepsTestData {
        const val DEPENDS = "/checkers/functional-deps/depends.fc"
        const val DOES_NOT_DEPEND = "/checkers/functional-deps/does-not-depend.fc"
    }

    @Test
    fun testConsistentBalanceThroughChecker() {
        runTestConsistentBalanceThroughChecker(internalCallChecker, fetchedKeys = emptySet(), balancePath)
    }

    @Test
    fun testConsistentBalanceThroughCheckerWithCapture() {
        runTestConsistentBalanceThroughChecker(internalCallCheckerWithCapture, fetchedKeys = setOf(-1, -2), balancePath)
    }

    @Test
    fun testConsistentBalanceThroughCheckerWithCaptureExternal() {
        runTestConsistentBalanceThroughChecker(
            externalCallCheckerWithCapture,
            fetchedKeys = setOf(-1),
            balanceExternalPath,
        ) {
            if (it.additionalInputs.size != 1) {
                return@runTestConsistentBalanceThroughChecker false
            }
            if (it.result is TvmSuccessfulExecution) {
                (it.additionalInputs.values.single() as? TvmTestInput.RecvExternalInput)?.wasAccepted == true
            } else {
                (it.additionalInputs.values.single() as? TvmTestInput.RecvExternalInput)?.wasAccepted == false
            }
        }
    }

    private fun runTestConsistentBalanceThroughChecker(
        checkerPathStr: String,
        fetchedKeys: Set<Int>,
        contractPath: String,
        additionalCheck: (TvmSymbolicTestFull) -> Boolean = { true },
    ) {
        val path = extractResource(contractPath)
        val checkerPath = extractResource(checkerPathStr)

        val checkerContract =
            getFuncContract(
                checkerPath,
                FIFT_STDLIB_RESOURCE,
                isTSAChecker = true,
            )
        val analyzedContract = getFuncContract(path, FIFT_STDLIB_RESOURCE)

        val tests =
            analyzeInterContract(
                listOf(checkerContract, analyzedContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
            )

        propertiesFound(
            tests,
            listOf(
                { test -> test.result is TvmSuccessfulExecution },
                { test -> (test.result as? TvmTestFailure)?.exitCode == 1001 },
            ),
        )

        checkInvariants(
            tests,
            listOf(
                { test -> (test.result as? TvmTestFailure)?.exitCode != 1000 },
                additionalCheck,
            ),
        )

        val successfulTests = tests.filter { it.result is TvmSuccessfulExecution }
        checkInvariants(
            successfulTests,
            listOf { test -> fetchedKeys.all { it in test.fetchedValues } },
        )
    }

    @Test
    fun testGetC4() {
        val path = extractResource(emptyContractPath)
        val checkerPath = extractResource(getC4CheckerPath)

        val checkerContract =
            getFuncContract(
                checkerPath,
                FIFT_STDLIB_RESOURCE,
                isTSAChecker = true,
            )
        val analyzedContract = getFuncContract(path, FIFT_STDLIB_RESOURCE)

        val tests =
            analyzeInterContract(
                listOf(checkerContract, analyzedContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                concreteContractData =
                    listOf(
                        TvmConcreteContractData(),
                        TvmConcreteContractData(contractC4 = Cell(BitString.of("00000100"))),
                    ),
            )

        assertTrue { tests.isNotEmpty() }

        checkInvariants(
            tests,
            listOf { test -> test.result is TvmSuccessfulExecution },
        )
    }

    @Test
    fun testSetC4() {
        val path = extractResource(emptyContractPath)
        val checkerPath = extractResource(setC4CheckerPath)

        val checkerContract =
            getFuncContract(
                checkerPath,
                FIFT_STDLIB_RESOURCE,
                isTSAChecker = true,
            )
        val analyzedContract = getFuncContract(path, FIFT_STDLIB_RESOURCE)

        val tests =
            analyzeInterContract(
                listOf(checkerContract, analyzedContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
            )

        propertiesFound(
            tests,
            listOf { test -> test.exitCode() == 1001 },
        )

        checkInvariants(
            tests,
            listOf { test -> test.exitCode() != 1000 },
        )
    }

    @Test
    fun testGetBalance() {
        val path = extractResource(emptyContractPath)
        val checkerPath = extractResource(getBalanceCheckerPath)

        val checkerContract =
            getFuncContract(
                checkerPath,
                FIFT_STDLIB_RESOURCE,
                isTSAChecker = true,
            )
        val analyzedContract = getFuncContract(path, FIFT_STDLIB_RESOURCE)

        val tests =
            analyzeInterContract(
                listOf(checkerContract, analyzedContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                concreteContractData =
                    listOf(
                        TvmConcreteContractData(),
                        TvmConcreteContractData(initialBalance = 1000.toBigInteger()),
                    ),
            )

        assertTrue { tests.isNotEmpty() }

        checkInvariants(
            tests,
            listOf { test -> test.result is TvmSuccessfulExecution },
        )
    }

    @Test
    fun transactionRollBackTest() {
        val senderContract = extractCheckerContractFromResource(TransactionRollBackTestData.SENDER)
        val receiverContract = extractFuncContractFromResource(TransactionRollBackTestData.RECEIVER)
        val options = TvmOptions(stopOnFirstError = false)
        val tests =
            analyzeInterContract(
                listOf(senderContract, receiverContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
                concreteContractData =
                    listOf(
                        TvmConcreteContractData(),
                        TvmConcreteContractData(contractC4 = Cell(BitString.of("0"))),
                    ),
            )

        propertiesFound(
            tests,
            listOf { test -> (test.result as? TvmTestFailure)?.exitCode == 258 },
        )

        checkInvariants(
            tests,
            listOf { test -> (test.result as? TvmTestFailure)?.exitCode != 257 },
        )
    }

    @Test
    fun `on_out_message gets called`() {
        val checkerContract = extractCheckerContractFromResource(OnOutMessageTestData.CHECKER)
        val senderContract = extractFuncContractFromResource(OnOutMessageTestData.SENDER)
        val receiverContract = extractFuncContractFromResource(OnOutMessageTestData.RECEIVER)
        val communicationScheme = extractCommunicationSchemeFromResource(OnOutMessageTestData.SCHEME)
        val options = createIntercontractOptions(communicationScheme)
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract, receiverContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
            )

        checkInvariants(
            tests,
            listOf { test -> test.exitCode() !in listOf(300, 301) },
        )
        propertiesFound(
            tests,
            listOf { test -> test.exitCode() == 400 },
        )
    }

    @Test
    fun `on_out_message counter works`() {
        val checkerContract = extractCheckerContractFromResource(OnOutMessageCounterTestData.CHECKER)
        val senderContract = extractFuncContractFromResource(OnOutMessageCounterTestData.SENDER)
        val receiverContract = extractFuncContractFromResource(OnOutMessageCounterTestData.RECEIVER)
        val communicationScheme = extractCommunicationSchemeFromResource(OnOutMessageCounterTestData.SCHEME)
        val options = createIntercontractOptions(communicationScheme)
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract, receiverContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
            )

        checkInvariants(
            tests,
            listOf { test -> test.exitCode() !in 400..499 },
        )
        propertiesFound(
            tests,
            listOf { test -> test.exitCode() == 500 },
        )
    }

    @Test
    fun `message identifiers are recorded without on_out_message`() {
        val checkerContract = extractCheckerContractFromResource(MsgIdsWithoutOnOutMessageTestData.CHECKER)
        val senderContract = extractFuncContractFromResource(MsgIdsWithoutOnOutMessageTestData.SENDER)
        val options =
            TvmOptions(
                turnOnTLBParsingChecks = false,
                enableOutMessageAnalysis = true,
                stopOnFirstError = false,
            )
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
            )

        propertiesFound(
            tests,
            listOf { test -> test.exitCode() == 500 },
        )
        checkInvariants(
            tests,
            listOf { test -> test.exitCode() != 500 || test.messageIdentifierMapping.size == 2 },
        )
    }

    @Test
    fun `message identifier does not depend on a caught exception`() {
        val checkerContract = extractCheckerContractFromResource(MsgIdAfterCatchTestData.CHECKER)
        val senderContract = extractFuncContractFromResource(MsgIdAfterCatchTestData.SENDER)
        val options =
            TvmOptions(
                turnOnTLBParsingChecks = false,
                enableOutMessageAnalysis = true,
                stopOnFirstError = false,
            )
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
            )

        propertiesFound(
            tests,
            listOf({ test -> test.exitCode() == 500 }, { test -> test.exitCode() == 501 }),
        )
        val withoutException =
            tests
                .filter { it.exitCode() == 500 }
                .flatMap { it.messageIdentifierMapping.keys }
                .toSet()
        val afterCatch = tests.filter { it.exitCode() == 501 }.flatMap { it.messageIdentifierMapping.keys }.toSet()
        assertEquals(withoutException, afterCatch)
    }

    @Test
    fun `internal message has not-inline body`() {
        val checkerContract = extractCheckerContractFromResource(BodyAsRefTest.CHECKER)
        val senderContract = extractFuncContractFromResource(BodyAsRefTest.SENDER)
        val options =
            TvmOptions(
                turnOnTLBParsingChecks = false,
                enableOutMessageAnalysis = true,
                stopOnFirstError = false,
            )
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
            )

        checkInvariants(
            tests,
            listOf { test -> test.exitCode() !in 400..499 },
        )
        propertiesFound(
            tests,
            listOf { test -> test.exitCode() == 500 },
        )
    }

    @Test
    fun `get c5 test 0 message`() {
        runMultipleMessageSend(0)
    }

    @Test
    fun `get c5 test 1 message`() {
        runMultipleMessageSend(1)
    }

    @Test
    fun `get c5 test 2 message`() {
        runMultipleMessageSend(2)
    }

    private fun runMultipleMessageSend(msgCount: Int) {
        val checkerContract = extractCheckerContractFromResource(GetC5.CHECKER)
        val senderContract = extractFuncContractFromResource(GetC5.SENDER)
        val options =
            TvmOptions(
                turnOnTLBParsingChecks = false,
                enableOutMessageAnalysis = true,
                stopOnFirstError = false,
                loopIterationLimit = 10, // >= 2
            )
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
                concreteContractData =
                    listOf(
                        TvmConcreteContractData(contractC4 = CellBuilder().storeUInt(msgCount, 32).endCell()),
                        TvmConcreteContractData(),
                    ),
            )

        val expectedCode = 600 + msgCount
        tests.assertPropertiesFound(
            hasExitCode(expectedCode),
        )
    }

    @Test
    fun `fail in on_out_message is global`() {
        val checkerContract = extractCheckerContractFromResource(OnOutMessageTestData.CHECKER_FAIL)
        val senderContract = extractFuncContractFromResource(OnOutMessageTestData.SENDER)
        val receiverContract = extractFuncContractFromResource(OnOutMessageTestData.RECEIVER)
        val communicationScheme = extractCommunicationSchemeFromResource(OnOutMessageTestData.SCHEME)
        val options = createIntercontractOptions(communicationScheme)
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract, receiverContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
                additionalStopStrategy = ExploreExitCodesStopStrategy(setOf(300)),
            )

        propertiesFound(
            tests,
            listOf { test -> test.result.exitCode() == 300 },
        )
    }

    @Test
    fun `on_compute_phase_exit gets called without exception`() {
        onComputePhaseBaseTest(OnComputePhaseExitTestData.RECEIVER_NO_THROW)
    }

    @Test
    fun `on_compute_phase_exit gets called with exception`() {
        onComputePhaseBaseTest(OnComputePhaseExitTestData.RECEIVER_THROW)
    }

    @Test
    fun `on_compute_phase_exit isn't called with exception when stopFirstError == true`() {
        val checkerContract = extractCheckerContractFromResource(OnComputePhaseExitStopOnFirstErrorTestData.CHECKER)
        val senderContract = extractFuncContractFromResource(OnComputePhaseExitStopOnFirstErrorTestData.SENDER)
        val options = TvmOptions(stopOnFirstError = true)
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
            )

        propertiesFound(
            tests,
            listOf { test -> test.exitCode() == 300 },
        )
        checkInvariants(
            tests,
            listOf { test -> test.exitCode() !in listOf(400, 401) },
        )
    }

    private fun onComputePhaseBaseTest(receiverContractPath: String) {
        val checkerContract = extractCheckerContractFromResource(OnComputePhaseExitTestData.CHECKER)
        val senderContract = extractFuncContractFromResource(OnComputePhaseExitTestData.SENDER)
        val receiverContract = extractFuncContractFromResource(receiverContractPath)
        val communicationScheme = extractCommunicationSchemeFromResource(OnComputePhaseExitTestData.SCHEME)
        val options = createIntercontractOptions(communicationScheme)
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract, receiverContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
            )
        propertiesFound(
            tests,
            listOf { test -> test.exitCode() == 400 },
        )
    }

    @Test
    fun `fail in compute_phase_exit is global`() {
        val checkerContract = extractCheckerContractFromResource(OnComputePhaseExitTestData.CHECKER_FAIL)
        val senderContract = extractFuncContractFromResource(OnComputePhaseExitTestData.SENDER)
        val receiverContract = extractFuncContractFromResource(OnComputePhaseExitTestData.RECEIVER_NO_THROW)
        val communicationScheme = extractCommunicationSchemeFromResource(OnComputePhaseExitTestData.SCHEME)
        val options = createIntercontractOptions(communicationScheme)
        val tests =
            analyzeInterContract(
                listOf(checkerContract, senderContract, receiverContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = options,
                additionalStopStrategy = ExploreExitCodesStopStrategy(setOf(300)),
            )

        propertiesFound(
            tests,
            listOf { test -> test.result.exitCode() == 300 },
        )
    }

    private fun TvmTestResult.exitCode(): Int =
        when (this) {
            is TvmSuccessfulExecution -> exitCode
            is TvmTestFailure -> exitCode
            else -> error("Soft failure in a test")
        }

    private fun extractCommunicationSchemeFromResource(
        communicationSchemeResourcePath: String,
    ): Map<ContractId, TvmContractHandlers> {
        val communicationSchemePath = extractResource(communicationSchemeResourcePath)
        val communicationScheme = communicationSchemeFromJson(communicationSchemePath.readText())
        return communicationScheme
    }

    private fun createIntercontractOptions(communicationScheme: Map<ContractId, TvmContractHandlers>): TvmOptions =
        TvmOptions(
            intercontractOptions =
                IntercontractOptions(
                    communicationScheme = communicationScheme,
                ),
            turnOnTLBParsingChecks = false,
            enableOutMessageAnalysis = true,
            stopOnFirstError = false,
        )

    @Test
    fun `double SendRemainingValue should cause SoftFailure`() {
        val checkerContract = extractCheckerContractFromResource("/checkers/random-sender/drain_checker.fc")
        val pathTactConfig = extractResource(tactConfig)
        val analyzedContract = getTactContract(TactSourcesDescription(pathTactConfig, "BadCounter", "Counter"))

        val tests =
            analyzeInterContract(
                listOf(checkerContract, analyzedContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = TvmOptions(stopOnFirstError = false, enableOutMessageAnalysis = true),
            )

        propertiesFound(
            tests,
            listOf { test ->
                val result = test.result
                result is TvmExecutionWithSoftFailure && result.failure.exit is TvmDoubleSendRemainingValue
            },
        )
    }

    @Test
    fun pathExplosionTest() {
        val checkerContract = extractCheckerContractFromResource(pathExplosionChecker)
        val pathTactConfig = extractResource(tactConfig)
        val analyzedContract = getTactContract(TactSourcesDescription(pathTactConfig, "IntOptimization", "GuessGame"))

        val tests =
            analyzeInterContract(
                listOf(checkerContract, analyzedContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = TvmOptions(timeout = 180.seconds),
            )

        // There is at least one failed execution with exit code 257
        propertiesFound(
            tests,
            listOf { test -> (test.result as? TvmTestFailure)?.exitCode == 257 },
        )

        // All executions are either failed executions with exit code 257, or successful
        checkInvariants(
            tests,
            listOf { test ->
                val result = test.result
                if (result is TvmTestFailure) {
                    result.exitCode == 257
                } else {
                    result is TvmSuccessfulExecution
                }
            },
        )
    }

    @Test
    fun testTimeTicking() {
        val checkerContract = extractCheckerContractFromResource(TimeTickingTestData.CHECKER)
        val contract = extractFuncContractFromResource(TimeTickingTestData.CONTRACT)

        val tests =
            analyzeInterContract(
                listOf(checkerContract, contract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options =
                    TvmOptions(
                        enableOutMessageAnalysis = true,
                        stopOnFirstError = true,
                    ),
            )

        propertiesFound(
            tests,
            listOf { test -> test.exitCode() == 12345 },
        )
    }

    @Test
    fun testAccept() {
        val checkerContract = extractCheckerContractFromResource(AcceptTestData.CHECKER)
        val contract = extractFuncContractFromResource(AcceptTestData.CONTRACT)

        val tests =
            analyzeInterContract(
                listOf(checkerContract, contract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options =
                    TvmOptions(
                        enableOutMessageAnalysis = false,
                        stopOnFirstError = false,
                    ),
            )

        propertiesFound(
            tests,
            listOf(
                { test -> test.exitCode() == 1000 },
                { test -> test.exitCode() == 1001 },
            ),
        )
    }

    @Test
    fun testSendWithBodyExternal() {
        val checkerContract = extractCheckerContractFromResource(SendWithBodyExternalTestData.CHECKER)
        val contract = extractFuncContractFromResource(SendWithBodyExternalTestData.CONTRACT)

        val tests =
            analyzeInterContract(
                listOf(checkerContract, contract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options =
                    TvmOptions(
                        enableOutMessageAnalysis = false,
                        stopOnFirstError = true,
                    ),
            )

        propertiesFound(
            tests,
            listOf(
                { test -> test.exitCode() == 1001 },
                { test -> test.exitCode() == 1002 },
            ),
        )

        checkInvariants(
            tests,
            listOf { test -> test.exitCode() != 1000 },
        )
    }

    @Test
    fun testSendWithBodyInternal() {
        val checkerContract = extractCheckerContractFromResource(SendWithBodyInternalTestData.CHECKER)
        val contract = extractFuncContractFromResource(SendWithBodyInternalTestData.CONTRACT)

        val tests =
            analyzeInterContract(
                listOf(checkerContract, contract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options =
                    TvmOptions(
                        enableOutMessageAnalysis = false,
                        stopOnFirstError = true,
                    ),
            )

        propertiesFound(
            tests,
            listOf(
                { test -> test.exitCode() == 1001 },
                { test -> test.exitCode() == 1002 },
            ),
        )

        checkInvariants(
            tests,
            listOf { test -> test.exitCode() != 1000 },
        )
    }

    @Test
    fun `works when there is dependency`() {
        val checkerContract = extractCheckerContractFromResource(FunctionalDepsTestData.DEPENDS)

        val tests =
            analyzeInterContract(
                listOf(checkerContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = TvmOptions(stopOnFirstError = true),
            )
        // if there is a dependency, the assertion will always fail
        tests.assertInvariantsHold(doesNotEndWithExitCode(1000))
    }

    @Ignore("Incorrect implementation of dependency")
    @Test
    fun `works when there is independence`() {
        val checkerContract = extractCheckerContractFromResource(FunctionalDepsTestData.DOES_NOT_DEPEND)

        val tests =
            analyzeInterContract(
                listOf(checkerContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
                options = TvmOptions(stopOnFirstError = true),
            )
        // if there is at least a potential independence, there will be a surviving execution
        tests.assertPropertiesFound(hasExitCode(1000))
    }

    @Test
    fun testForkWithoutSolver() {
        val checkerContract = extractCheckerContractFromResource(forkWithoutSolverChecker)

        val tests =
            analyzeInterContract(
                listOf(checkerContract),
                startContractId = 0,
                methodId = TvmContext.RECEIVE_INTERNAL_ID,
            )

        val expectedExitCodes = (3..7).map { 1000 + it }

        tests.assertPropertiesFound(expectedExitCodes.map { hasExitCode(it) })

        tests.assertInvariantsHold(
            { test -> test.exitCode() in expectedExitCodes },
        )
    }
}
