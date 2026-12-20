package org.usvm.machine

import org.ton.TvmContractHandlers
import org.usvm.machine.TvmMachine.Companion.DEFAULT_LOOP_ITERATIONS_LIMIT
import org.usvm.machine.TvmMachine.Companion.DEFAULT_MAX_CELL_DEPTH_FOR_DEFAULT_CELLS_CONSISTENT_WITH_TLB
import org.usvm.machine.TvmMachine.Companion.DEFAULT_MAX_RECURSION_DEPTH
import org.usvm.machine.TvmMachine.Companion.DEFAULT_MAX_TLB_DEPTH
import org.usvm.machine.state.ContractId
import java.math.BigInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class TvmOptions(
    val quietMode: Boolean = false,
    val enableExternalAddress: Boolean = false,
    val useReceiverInputs: Boolean = true,
    val enableInputValues: Boolean = true,
    val turnOnTLBParsingChecks: Boolean = true,
    val performAdditionalChecksWhileResolving: Boolean = false,
    val tlbOptions: TlbOptions = TlbOptions(),
    val maxRecursionDepth: Int? = DEFAULT_MAX_RECURSION_DEPTH,
    val timeout: Duration = Duration.INFINITE,
    val solverTimeout: Duration = 1.seconds,
    val excludeExecutionsWithFailures: Boolean = false,
    /**
     * Represents the maximum number of iterations (specifically, loop body executions) in
     * a symbolic context (that is, when forking occurs during iteration).
     */
    val loopIterationLimit: Int? = DEFAULT_LOOP_ITERATIONS_LIMIT,
    val intercontractOptions: IntercontractOptions = IntercontractOptions(),
    val useMainMethodForInitialMethodJump: Boolean = true,
    val analyzeBouncedMessaged: Boolean = false,
    val enableOutMessageAnalysis: Boolean = false,
    /**
     * Must be set to `false` when analyzing bounced messages.
     * When set to `true`, the analysis terminates at the first unhandled exception handled;
     * in this case, the `result` will contain the first thrown error code.
     * When set to false, the `result` of the state will contain the error code of the last
     * executed contract (the order of contract executions not bound by happens-before relationship
     * is unspecified).
     */
    val stopOnFirstError: Boolean = true,
    val useIntBlasting: Boolean = true,
    val useSoftConstraints: Boolean = true,
    val collectTlbMemoryStats: Boolean = false,
    val pathSelectionStrategy: TvmPathSelectionStrategy = TvmPathSelectionStrategy.DFS_BASED,
    val divideTimeBetweenOpcodes: TimeDivisionBetweenOpcodes? = null,
    val collectNonTerminatedState: Boolean = false,
    /**
     * If non-null, the analysis explores only the states whose path is a prefix of (or equal to)
     * the locations specified in this trace. Useful for replaying a previously observed execution.
     */
    val followTrace: FollowTrace? = null,
    val addTimeoutIfNotSatiated: Boolean = false,
    val shortResolve: Boolean = false,
    val groupByOutOpcodes: Boolean = false,
    val groupStatesByOutMessages: Boolean = false,
    /**
     * The limit of how many models will be extracted for any expression fetched by the `TvmState.fetchedValuesForModelEnum`
     * variable.
     */
    val enumeratingModelsCountLimit: Int = 5,
    val ignoreLowPriorityStates: Boolean = false,
    val forkOnEachPossibleElementInDictGet: Boolean = false,
    /**
     * In postprocessing, substitute the values fixed from the model into the path constraints instead of only
     * adding the fixing equalities, so that the solver gets smaller queries.
     */
    val substituteFixedValuesInPostprocess: Boolean = true,
) {
    init {
        check(enableOutMessageAnalysis || !intercontractOptions.isIntercontractEnabled) {
            "Cannot perform inter-contract analysis without enabling out messages analysis"
        }
        check(!addTimeoutIfNotSatiated || timeout != Duration.INFINITE) {
            "Cannot add timeout when not satiated if no timeout is given"
        }
        check(!addTimeoutIfNotSatiated || divideTimeBetweenOpcodes == null) {
            "Cannot use strategy [addTimeoutIfNotSatiated] together with [divideTimeBetweenOpcodes]"
        }
    }
}

data class TimeDivisionBetweenOpcodes(
    val inputId: Int,
    val opcodes: Set<BigInteger>,
)

data class TlbOptions(
    val performTlbChecksOnAllocatedCells: Boolean = false,
    val maxTlbDepth: Int = DEFAULT_MAX_TLB_DEPTH,
    val maxCellDepthForDefaultCellsConsistentWithTlb: Int =
        DEFAULT_MAX_CELL_DEPTH_FOR_DEFAULT_CELLS_CONSISTENT_WITH_TLB,
) {
    init {
        check(maxTlbDepth >= 0) {
            "maxTlbDepth must be non-negative, but it is $maxTlbDepth"
        }
        check(maxCellDepthForDefaultCellsConsistentWithTlb >= 0) {
            "maxCellDepthForDefaultCellsConsistentWithTlb must be non-negative, " +
                "but it is $maxCellDepthForDefaultCellsConsistentWithTlb"
        }
    }
}

data class IntercontractOptions(
    val communicationScheme: Map<ContractId, TvmContractHandlers>? = null,
) {
    val isIntercontractEnabled: Boolean
        get() = communicationScheme != null
}

enum class TvmPathSelectionStrategy {
    DFS_BASED,
    DFS_STRICT,
    BFS_BASED,
}
