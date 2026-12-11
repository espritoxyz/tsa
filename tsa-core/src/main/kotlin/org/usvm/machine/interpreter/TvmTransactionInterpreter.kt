package org.usvm.machine.interpreter

import io.ksmt.expr.KExpr
import io.ksmt.sort.KBoolSort
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.persistentListOf
import mu.KLogging
import org.ton.DestinationDescription
import org.ton.LinearDestinations
import org.ton.OpcodeToDestination
import org.ton.bytecode.ADDRESS_PARAMETER_IDX
import org.ton.bytecode.TsaArtificialActionParseInst
import org.ton.bytecode.UnparsedAction
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.makeSymbolicPrimitive
import org.usvm.api.readField
import org.usvm.isFalse
import org.usvm.isTrue
import org.usvm.machine.Int257Expr
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmContext.Companion.OP_BITS
import org.usvm.machine.TvmSizeSort
import org.usvm.machine.TvmStepScopeManager
import org.usvm.machine.bigIntValue
import org.usvm.machine.intValue
import org.usvm.machine.splitHeadTail
import org.usvm.machine.state.C5ActionIdentifier
import org.usvm.machine.state.ContractId
import org.usvm.machine.state.IncompatibleMessageModes
import org.usvm.machine.state.InsufficientFunds
import org.usvm.machine.state.TvmCellUnderflowError
import org.usvm.machine.state.TvmDoubleSendRemainingValue
import org.usvm.machine.state.TvmFailureType
import org.usvm.machine.state.TvmFwdFee
import org.usvm.machine.state.TvmReserveMode4NotFirst
import org.usvm.machine.state.TvmResult
import org.usvm.machine.state.TvmState
import org.usvm.machine.state.TvmSymbolicC5
import org.usvm.machine.state.allocSliceFromCell
import org.usvm.machine.state.extractFullCellIfItIsConcrete
import org.usvm.machine.state.getBalance
import org.usvm.machine.state.getCellContractInfoParam
import org.usvm.machine.state.getContractInfoParamOf
import org.usvm.machine.state.getInboundMessageValue
import org.usvm.machine.state.getSliceRemainingRefsCount
import org.usvm.machine.state.makeCellToSliceTlbNoFork
import org.usvm.machine.state.messages.ActionParseResult
import org.usvm.machine.state.messages.FwdFeeInfo
import org.usvm.machine.state.messages.MessageActionParseResult
import org.usvm.machine.state.messages.MessageMode
import org.usvm.machine.state.messages.Ok
import org.usvm.machine.state.messages.ParsingState
import org.usvm.machine.state.messages.ReserveAction
import org.usvm.machine.state.messages.TlbInternalMessageContent
import org.usvm.machine.state.messages.ValueOrDeadScope
import org.usvm.machine.state.messages.asCellRefUnsafe
import org.usvm.machine.state.messages.asSlice
import org.usvm.machine.state.messages.calculateConcreteForwardFeeOfCells
import org.usvm.machine.state.messages.calculateTwoThirdLikeInTVM
import org.usvm.machine.state.messages.scopeDied
import org.usvm.machine.state.messages.unwrap
import org.usvm.machine.state.newStmt
import org.usvm.machine.state.setExit
import org.usvm.machine.state.sliceLoadGramsTlbNoFork
import org.usvm.machine.state.sliceLoadIntTlbNoForkAndNoRegister
import org.usvm.machine.state.sliceLoadRefNoFork
import org.usvm.machine.state.slicePreloadNextRef
import org.usvm.machine.state.slicesDataBitsAreEqual
import org.usvm.machine.tailUnsafe
import org.usvm.machine.types.SliceRef
import org.usvm.machine.types.asCellRef
import org.usvm.machine.types.asSliceRef
import org.usvm.mkSizeExpr
import org.usvm.test.resolver.TvmTestStateResolver

private typealias MsgHandlingPredicate = TvmTransactionInterpreter.MessageHandlingState.Ok.() -> UExpr<KBoolSort>
private typealias Transformation =
    TvmTransactionInterpreter.MessageHandlingState.Ok.() -> TvmTransactionInterpreter.MessageHandlingState

private typealias MutableTransformation =
    TvmTransactionInterpreter.MessageHandlingState.OkBuilder.() -> TvmTransactionInterpreter.MessageHandlingState

class TvmTransactionInterpreter(
    val ctx: TvmContext,
) {
    sealed interface ResolvedAndParsedAction

    data class ParsedReserveAction(
        val mode: Int,
        val amount: Int257Expr,
    ) : ResolvedAndParsedAction

    sealed interface ParsedMessageWithResolvedReceiver : ResolvedAndParsedAction {
        val receiver: ContractId?
        val content: TlbInternalMessageContent?
        val sendMessageMode: Int257Expr
        val msgIdentifier: C5ActionIdentifier.MsgIdentifier?

        companion object {
            fun construct(
                receiver: ContractId?,
                outMessage: MessageActionParseResult,
            ): ParsedMessageWithResolvedReceiver =
                if (receiver == null) {
                    ParsedMessageWithResolvedNullReceiver(
                        outMessage.sendMessageMode,
                        outMessage.content,
                        outMessage.identifier,
                    )
                } else {
                    ParsedMessageWithResolvedNonnullReceiver(
                        receiver,
                        outMessage.sendMessageMode,
                        outMessage.content,
                        outMessage.identifier,
                    )
                }
        }
    }

    data class ParsedMessageWithResolvedNullReceiver(
        override val sendMessageMode: Int257Expr,
        override val content: TlbInternalMessageContent?,
        override val msgIdentifier: C5ActionIdentifier.MsgIdentifier?,
    ) : ParsedMessageWithResolvedReceiver {
        override val receiver: ContractId? = null
    }

    data class ParsedMessageWithResolvedNonnullReceiver(
        override val receiver: ContractId,
        override val sendMessageMode: Int257Expr,
        override val content: TlbInternalMessageContent?,
        override val msgIdentifier: C5ActionIdentifier.MsgIdentifier?,
    ) : ParsedMessageWithResolvedReceiver

    /**
     * @property parsedOrderedActions are ordered in the same way they were in the action list
     */
    class ActionsParsingResult(
        val parsedOrderedActions: List<ResolvedAndParsedAction>,
    )

    sealed interface MessageHandlingState {
        /**
         * @param remainingInboundMessageValue represents the value we received with the inbound message that we have
         * not yet spent.
         */
        data class OkBuilder(
            val ctx: TvmContext,
            var currentContractBalance: Int257Expr,
            var messageValue: Int257Expr,
            var messageValueBrutto: Int257Expr,
            var remainingInboundMessageValue: Int257Expr,
            var sentMessages: PersistentList<DispatchedUnconstructedMessage> = persistentListOf(),
            var alreadyHasMsgsWithSendRemainingValue: UBoolExpr,
            var reserved: Int257Expr,
        ) {
            fun build() =
                Ok(
                    ctx,
                    currentContractBalance,
                    messageValue,
                    messageValueBrutto,
                    remainingInboundMessageValue,
                    sentMessages,
                    alreadyHasMsgsWithSendRemainingValue,
                    reserved,
                )
        }

        data class Ok(
            val ctx: TvmContext,
            val remainingBalance: Int257Expr,
            val messageValue: Int257Expr,
            val messageValueBrutto: Int257Expr,
            val remainingInboundMessageValue: Int257Expr,
            val sentMessages: PersistentList<DispatchedUnconstructedMessage> = persistentListOf(),
            val alreadyHasMsgsWithSendRemainingValue: UBoolExpr,
            val reserved: Int257Expr,
        ) : MessageHandlingState {
            fun toBuilder() =
                OkBuilder(
                    ctx,
                    remainingBalance,
                    messageValue,
                    messageValueBrutto,
                    remainingInboundMessageValue,
                    sentMessages,
                    alreadyHasMsgsWithSendRemainingValue,
                    reserved,
                )
        }

        sealed interface Failure : MessageHandlingState

        data class RealFailure(
            val exit: TvmResult.TvmErrorExit,
        ) : Failure

        data class SoftFailure(
            val exit: TvmResult.TvmSoftFailureExit,
        ) : Failure

        companion object {
            fun insufficientFundsError(contractId: ContractId) = RealFailure(InsufficientFunds(contractId))

            fun incompatibleModsError(contractId: ContractId) = RealFailure(IncompatibleMessageModes(contractId))

            fun doubleSendRemainingValue(contractId: ContractId) = SoftFailure(TvmDoubleSendRemainingValue(contractId))

            fun cellUnderflow() = RealFailure(TvmCellUnderflowError)
        }
    }

    private fun MessageHandlingState.applyTransform(f: Transformation): MessageHandlingState =
        when (this) {
            is MessageHandlingState.Failure -> this
            is MessageHandlingState.Ok -> f(this)
        }

    private fun MessageHandlingState.applyPredicate(
        ctx: TvmContext,
        f: MsgHandlingPredicate,
    ): KExpr<KBoolSort> =
        when (this) {
            is MessageHandlingState.Failure -> ctx.trueExpr
            is MessageHandlingState.Ok -> f(this)
        }

    data class CondTransform(
        val predicate: MsgHandlingPredicate,
        val transform: Transformation,
    )

    private fun asOnCopy(transformation: MutableTransformation): Transformation =
        { ok: MessageHandlingState.Ok -> ok.copy().toBuilder().transformation() }

    fun handleMessageCosts(
        scope: TvmStepScopeManager,
        actions: List<ResolvedAndParsedAction>,
        restActions: TvmStepScopeManager.(ActionHandlingResult) -> Unit?,
    ) {
        val mode4NotFirst =
            actions
                .drop(1)
                .filterIsInstance<ParsedReserveAction>()
                .any { ReserveMode(it.mode).hasReserveAddOriginalBalance() }
        if (mode4NotFirst) {
            ActionHandlingResult.SoftFailure(TvmReserveMode4NotFirst(scope.calcOnState { currentContract }))
        }
        val messageHandlingState =
            scope.calcOnState {
                val balance = getBalance() ?: error("Balance not set")
                val inboundMsgValue = getInboundMessageValue() ?: error("Inbound message not set")
                MessageHandlingState.Ok(
                    ctx = ctx,
                    remainingBalance = balance,
                    messageValue = ctx.zeroValue, // not important, will be reassigned at each message
                    messageValueBrutto = ctx.zeroValue,
                    remainingInboundMessageValue = inboundMsgValue,
                    sentMessages = persistentListOf(),
                    alreadyHasMsgsWithSendRemainingValue = ctx.falseExpr,
                    reserved = ctx.zeroValue,
                )
            }
        val compatibleRestActions: TvmStepScopeManager.(MessageHandlingState) -> Unit = {
            val arg =
                when (it) {
                    is MessageHandlingState.RealFailure -> {
                        ActionHandlingResult.RealFailure(it.exit)
                    }

                    is MessageHandlingState.SoftFailure -> {
                        ActionHandlingResult.SoftFailure(it.exit)
                    }

                    is MessageHandlingState.Ok -> {
                        ActionHandlingResult.Success(
                            with(ctx) { it.remainingBalance bvAdd it.reserved },
                            it.sentMessages,
                        )
                    }
                }
            this.restActions(arg)
        }
        return scope.handleActionsImpl(actions, messageHandlingState, compatibleRestActions)
    }

    private fun TvmStepScopeManager.handleActionsImpl(
        messages: List<ResolvedAndParsedAction>,
        currentMessageHandlingState: MessageHandlingState,
        restActions: TvmStepScopeManager.(MessageHandlingState) -> Unit,
    ): Unit =
        with(ctx) {
            val (head, tail) =
                messages.splitHeadTail() ?: run {
                    restActions(currentMessageHandlingState)
                    return
                }
            when (head) {
                is ParsedMessageWithResolvedReceiver -> {
                    val mode = head.sendMessageMode
                    val sendRemainingValue = mode.hasBitSet(MessageMode.SEND_REMAINING_VALUE_BIT)
                    val sendRemainingBalance = mode.hasBitSet(MessageMode.SEND_REMAINING_BALANCE_BIT)
                    val sendFwdFeesSeparately = mode.hasBitSet(MessageMode.SEND_FEES_SEPARATELY)
                    val sendIgnoreErrors = mode.hasBitSet(MessageMode.SEND_IGNORE_ERRORS)

                    val content = head.content
                    if (content != null) {
                        this@handleActionsImpl.handleSuccessfullyParsedMessage(
                            content,
                            sendRemainingValue,
                            sendRemainingBalance,
                            sendFwdFeesSeparately,
                            this@with,
                            currentMessageHandlingState,
                            head,
                            sendIgnoreErrors,
                        ) { stateAfterHandlingMessage ->
                            handleActionsImpl(tail, stateAfterHandlingMessage, restActions)
                        }
                    } else {
                        concretizeBySplit(sendIgnoreErrors) { sendIgnoreErrors ->
                            if (sendIgnoreErrors) {
                                // eat the error and continue the handling
                                handleActionsImpl(tail, currentMessageHandlingState, restActions)
                            } else {
                                val result = MessageHandlingState.cellUnderflow()
                                restActions(result)
                            }
                        }
                    }
                }

                is ParsedReserveAction -> {
                    handleReserveAction(
                        currentMessageHandlingState,
                        head,
                        calcOnState { currentContract },
                        definitelyNotIgnoreError = false,
                    ) { newState ->
                        handleActionsImpl(tail, newState, restActions)
                    }
                }
            }
        }

    private fun TvmStepScopeManager.handleSuccessfullyParsedMessage(
        content: TlbInternalMessageContent,
        sendRemainingValue: UBoolExpr,
        sendRemainingBalance: UBoolExpr,
        sendFwdFeesSeparately: UBoolExpr,
        context: TvmContext,
        currentMessageHandlingState: MessageHandlingState,
        currentMessage: ParsedMessageWithResolvedReceiver,
        sendIgnoreErrors: UBoolExpr,
        restActions: TvmStepScopeManager.(MessageHandlingState) -> Unit,
    ) {
        val messageValue = content.commonMessageInfo.msgValue
        this.ctx.handleSingleMessage(
            scope = this,
            sendRemainingValue = sendRemainingValue,
            sendRemainingBalance = sendRemainingBalance,
            sendFwdFeesSeparately = sendFwdFeesSeparately,
            computeFees = context.zeroValue,
            initMsgValue = messageValue,
            currentState = currentMessageHandlingState,
            currentMessage = currentMessage,
            sendIgnoreErrors = sendIgnoreErrors,
        ) { newCurrentState ->
            val actions =
                listOf(
                    TvmStepScopeManager.ActionOnCondition(
                        action = {},
                        caseIsExceptional = false,
                        condition = sendIgnoreErrors,
                        paramForDoForAllBlock =
                            if (newCurrentState is MessageHandlingState.RealFailure) {
                                currentMessageHandlingState
                            } else {
                                newCurrentState
                            },
                    ),
                    TvmStepScopeManager.ActionOnCondition(
                        action = {},
                        caseIsExceptional = false,
                        condition = with(this.ctx) { sendIgnoreErrors.not() },
                        paramForDoForAllBlock = newCurrentState,
                    ),
                )
            doWithConditions(
                actions,
            ) { stateAfterHandlingMessage ->
                restActions(stateAfterHandlingMessage)
            }
        }
    }

    @JvmInline
    value class ReserveMode(
        val flags: Int,
    ) {
        fun hasReserveAllExcept() = flags.and(1) != 0

        fun hasReserveAtMost() = flags.and(2) != 0

        fun hasReserveAddOriginalBalance() = flags.and(4) != 0

        fun hasInvertSign() = flags.and(8) != 0

        fun hasReserveBounceIfActionFail() = flags.and(16) != 0
    }

    private fun TvmStepScopeManager.handleReserveAction(
        currentMessageHandlingState: MessageHandlingState,
        reserveAction: ParsedReserveAction,
        currentContractId: ContractId,
        definitelyNotIgnoreError: Boolean,
        restActions: TvmStepScopeManager.(MessageHandlingState) -> Unit,
    ) {
        val mode = ReserveMode(reserveAction.mode)
        if (mode.hasReserveAllExcept() || mode.hasInvertSign()) {
            TODO("The unsupported reserve mode: ${mode.flags}")
        }
        val reserve =
            run {
                var reserveTmp = reserveAction.amount
                if (mode.hasReserveAddOriginalBalance() && currentMessageHandlingState is MessageHandlingState.Ok) {
                    // should be original balance, but we assert that this mode occurs only as the first in the list pf actions
                    reserveTmp =
                        with(ctx) {
                            val originalBalance =
                                currentMessageHandlingState.remainingBalance bvSub
                                    currentMessageHandlingState.remainingInboundMessageValue
                            reserveTmp bvAdd originalBalance
                        }
                }
                if (mode.hasReserveAtMost() && currentMessageHandlingState is MessageHandlingState.Ok) {
                    // reserve = min(reserve, remaining_balance)
                    reserveTmp =
                        with(ctx) {
                            val remainingBalance = currentMessageHandlingState.remainingBalance
                            mkIte(reserveTmp bvUle remainingBalance, reserveTmp, remainingBalance)
                        }
                }
                reserveTmp
            }
        val transformation =
            listOf(
                CondTransform(
                    predicate = {
                        with(ctx) { this@CondTransform.remainingBalance bvUge reserve }
                    },
                    transform =
                        asOnCopy {
                            with(ctx) {
                                this@asOnCopy.reserved = this@asOnCopy.reserved bvAdd reserve
                                this@asOnCopy.currentContractBalance =
                                    this@asOnCopy.currentContractBalance bvSub reserve
                                this@asOnCopy.build()
                            }
                        },
                ),
                CondTransform(
                    predicate = {
                        with(ctx) { this@CondTransform.remainingBalance bvUlt reserve }
                    },
                    transform =
                        asOnCopy {
                            MessageHandlingState.insufficientFundsError(currentContractId)
                        },
                ),
            )
        applyConsecutiveTransformations(
            this,
            currentMessageHandlingState,
            listOf(transformation),
            definitelyNotIgnoreError,
        ) { newCurrentState: MessageHandlingState ->
            restActions(newCurrentState)
        }
    }

    private fun ParsedMessageWithResolvedReceiver.withSetMessageValue(
        messageValue: Int257Expr,
    ): ParsedMessageWithResolvedReceiver {
        val oldContent = content
        val content = oldContent?.copy(commonMessageInfo = oldContent.commonMessageInfo.copy(msgValue = messageValue))
        return when (this) {
            is ParsedMessageWithResolvedNonnullReceiver -> copy(content = content)
            is ParsedMessageWithResolvedNullReceiver -> copy(content = content)
        }
    }

    /**
     *
     * See `org.ton.docs.ContractState.processFeesOfMessage` in the test module for the code-like
     * documentation of what is happening here.
     * @return list of transformations that are applied to the initial state during the message handling
     *
     */
    private fun TvmContext.createMessageHandlingTransformations(
        sendRemainingValue: UBoolExpr,
        sendRemainingBalance: UBoolExpr,
        sendFwdFeesSeparately: UBoolExpr,
        computeFees: Int257Expr,
        msgFwdFees: Int257Expr,
        currentMessage: ParsedMessageWithResolvedReceiver,
        currentContractId: ContractId,
    ): List<List<CondTransform>> {
        val content = currentMessage.content
        requireNotNull(content) {
            "Only nonnull content should reach here"
        }
        val payFeesSeparately = sendFwdFeesSeparately and sendRemainingBalance.not()
        val transform1: List<CondTransform> =
            listOf(
                CondTransform(
                    predicate = {
                        alreadyHasMsgsWithSendRemainingValue and sendRemainingValue
                    },
                    transform =
                        asOnCopy {
                            MessageHandlingState.doubleSendRemainingValue(currentContractId)
                        },
                ),
                CondTransform(
                    predicate = {
                        (alreadyHasMsgsWithSendRemainingValue and sendRemainingValue).not()
                    },
                    transform = asOnCopy { build() },
                ),
            )
        val transform2: List<CondTransform> =
            listOf(
                CondTransform(
                    predicate = { sendRemainingBalance and sendRemainingValue.not() },
                    transform =
                        asOnCopy {
                            remainingInboundMessageValue = zeroValue
                            messageValue = currentContractBalance
                            build()
                        },
                ),
                CondTransform(
                    predicate = { sendRemainingBalance and sendRemainingValue },
                    transform =
                        asOnCopy {
                            MessageHandlingState.incompatibleModsError(currentContractId)
                        },
                ),
                CondTransform(
                    predicate = {
                        sendRemainingBalance.not() and sendRemainingValue and
                            ((messageValue bvAdd remainingInboundMessageValue) bvUge computeFees)
                    },
                    transform =
                        asOnCopy {
                            messageValue = messageValue bvAdd remainingInboundMessageValue bvSub computeFees
                            remainingInboundMessageValue = zeroValue
                            build()
                        },
                ),
                CondTransform(
                    predicate = {
                        sendRemainingBalance.not() and sendRemainingValue and
                            ((messageValue bvAdd remainingInboundMessageValue) bvUge computeFees).not()
                    },
                    transform =
                        asOnCopy {
                            MessageHandlingState.insufficientFundsError(currentContractId)
                        },
                ),
                CondTransform(
                    predicate = {
                        sendRemainingBalance.not() and sendRemainingValue.not()
                    },
                    transform = asOnCopy { build() },
                ),
            )
        val transform3: List<CondTransform> =
            listOf(
                CondTransform(
                    predicate = { payFeesSeparately },
                    transform =
                        asOnCopy {
                            messageValueBrutto = messageValue bvAdd msgFwdFees
                            build()
                        },
                ),
                CondTransform(
                    predicate = { payFeesSeparately.not() and (this.messageValue bvUge msgFwdFees) },
                    transform =
                        asOnCopy {
                            messageValueBrutto = messageValue
                            messageValue = messageValue bvSub msgFwdFees
                            build()
                        },
                ),
                CondTransform(
                    predicate = { payFeesSeparately.not() and (this.messageValue bvUge msgFwdFees).not() },
                    transform =
                        asOnCopy {
                            MessageHandlingState.insufficientFundsError(currentContractId)
                        },
                ),
            )
        val transform4: List<CondTransform> =
            listOf(
                CondTransform(
                    predicate = { remainingBalance bvUge messageValueBrutto },
                    transform =
                        asOnCopy {
                            currentContractBalance = currentContractBalance bvSub messageValueBrutto
                            currentMessage.withSetMessageValue(messageValue)
                            val updatedCommonMessageInfo =
                                content.commonMessageInfo.copy(
                                    msgValue = this.messageValue,
                                    fwdFee = ctx.calculateTwoThirdLikeInTVM(msgFwdFees),
                                )
                            sentMessages =
                                sentMessages.add(
                                    DispatchedUnconstructedMessage(
                                        receiver = currentMessage.receiver,
                                        content =
                                            content.copy(commonMessageInfo = updatedCommonMessageInfo),
                                        identifier = currentMessage.msgIdentifier,
                                    ),
                                )
                            build()
                        },
                ),
                CondTransform(
                    predicate = { (remainingBalance bvUge messageValueBrutto).not() },
                    transform =
                        asOnCopy {
                            MessageHandlingState.insufficientFundsError(currentContractId)
                        },
                ),
            )
        val transformApplyValue: List<CondTransform> =
            listOf(
                CondTransform(
                    predicate = { trueExpr },
                    transform =
                        asOnCopy {
                            alreadyHasMsgsWithSendRemainingValue =
                                ctx.mkOr(alreadyHasMsgsWithSendRemainingValue, sendRemainingValue)
                            build()
                        },
                ),
            )
        val transformations = listOf(transform1, transform2, transform3, transform4, transformApplyValue)
        return transformations
    }

    private fun applyConsecutiveTransformations(
        scope: TvmStepScopeManager,
        currentState: MessageHandlingState,
        transformations: List<List<CondTransform>>,
        definitelyNotIgnoreError: Boolean,
        restActions: TvmStepScopeManager.(MessageHandlingState) -> Unit,
    ) {
        if (currentState is MessageHandlingState.Failure) {
            scope.restActions(currentState)
            return
        }
        val (head, tail) =
            transformations.splitHeadTail() ?: run {
                scope.restActions(currentState)
                return
            }
        val actions =
            head.mapNotNull {
                val predicate = currentState.applyPredicate(ctx, it.predicate)
                if (predicate.isFalse) {
                    return@mapNotNull null
                }
                val updatedMessageHandlingState = currentState.applyTransform(it.transform)
                val error =
                    when (updatedMessageHandlingState) {
                        is MessageHandlingState.RealFailure -> {
                            TvmResult.TvmFailure(
                                updatedMessageHandlingState.exit,
                                TvmFailureType.UnknownError,
                                scope.calcOnState { phase },
                                scope.calcOnState { pathNode },
                            )
                        }

                        is MessageHandlingState.SoftFailure -> {
                            TvmResult.TvmSoftFailure(updatedMessageHandlingState.exit, scope.calcOnState { phase })
                        }

                        is MessageHandlingState.Ok -> {
                            null
                        }
                    }
                val (isActionExceptional, action) =
                    if (error != null && definitelyNotIgnoreError) {
                        true to

                            fun TvmState.() {
                                setExit(error)
                            }
                    } else {
                        false to

                            fun TvmState.() {}
                    }

                TvmStepScopeManager.ActionOnCondition(
                    action,
                    isActionExceptional,
                    condition = predicate,
                    paramForDoForAllBlock = updatedMessageHandlingState,
                )
            }
        scope.doWithConditions(actions) { updatedState ->
            applyConsecutiveTransformations(this, updatedState, tail, definitelyNotIgnoreError, restActions)
        }
    }

    private fun TvmContext.handleSingleMessage(
        scope: TvmStepScopeManager,
        sendRemainingValue: UBoolExpr,
        sendRemainingBalance: UBoolExpr,
        sendFwdFeesSeparately: UBoolExpr,
        computeFees: Int257Expr,
        initMsgValue: Int257Expr,
        currentState: MessageHandlingState,
        currentMessage: ParsedMessageWithResolvedReceiver,
        sendIgnoreErrors: UBoolExpr,
        restActions: TvmStepScopeManager.(MessageHandlingState) -> Unit,
    ) {
        val content = currentMessage.content
        requireNotNull(content) {
            "The caller must check that the content is non-null"
        }
        val stateInitRef = content.stateInit.asCellRefUnsafe()?.value
        val bodyRef = content.bodyOriginalRef

        // If the cells the forward fee depends on are concrete (in particular, when there are no such cells),
        // the fee is computed right away. Otherwise, it is a symbol that is fixated in the postprocess,
        // and the infeasible branches (e.g. "the message value is not enough to pay the fee") are explored to the end.
        val concreteFwdFee =
            scope.calcOnState {
                val stateInitCell =
                    stateInitRef?.let {
                        (it as? UConcreteHeapRef)?.let { ref -> extractFullCellIfItIsConcrete(ref) }
                            ?: return@calcOnState null
                    }
                val bodyCell =
                    bodyRef?.let {
                        (it as? UConcreteHeapRef)?.let { ref -> extractFullCellIfItIsConcrete(ref) }
                            ?: return@calcOnState null
                    }
                calculateConcreteForwardFeeOfCells(stateInitCell, bodyCell)
            }

        val fwdFee =
            if (concreteFwdFee != null) {
                concreteFwdFee.toBv257()
            } else {
                val symbol =
                    scope.calcOnState {
                        makeSymbolicPrimitive(
                            mkBvSort(TvmContext.BITS_FOR_FWD_FEE),
                            TvmFwdFee(),
                        ).zeroExtendToSort(int257sort)
                    }
                scope.doWithState {
                    forwardFees = forwardFees.add(FwdFeeInfo(symbol, stateInitRef, bodyRef))
                }
                symbol
            }
        val isDefinitelyNotIgnoreError = sendIgnoreErrors.isFalse

        when (currentState) {
            is MessageHandlingState.Failure -> {
                scope.restActions(currentState)
                return
            }

            is MessageHandlingState.Ok -> {
                val initialState = currentState.copy(messageValue = initMsgValue, messageValueBrutto = zeroValue)
                val transformations =
                    createMessageHandlingTransformations(
                        sendRemainingValue,
                        sendRemainingBalance,
                        sendFwdFeesSeparately,
                        computeFees,
                        fwdFee,
                        currentMessage,
                        scope.calcOnState { currentContract },
                    )
                applyConsecutiveTransformations(
                    scope,
                    initialState,
                    transformations,
                    isDefinitelyNotIgnoreError,
                    restActions,
                )
            }
        }
    }

    /**
     * Does not store a message identifier in the returned value.
     * @return the possible results
     */
    fun parseSingleActionSlice(
        scope: TvmStepScopeManager,
        unparsedAction: UnparsedAction,
        originalStmt: TsaArtificialActionParseInst,
    ): ValueOrDeadScope<List<Pair<ActionParseResult, UBoolExpr>>?> =
        with(scope.ctx) {
            val actionSlice = unparsedAction.slice
            val model = scope.calcOnState { tvmModels.first() }
            val resolver =
                TvmTestStateResolver(
                    ctx,
                    model,
                    scope.calcOnState { this },
                    ctx.tvmOptions.performAdditionalChecksWhileResolving,
                )
            val (actionBody, tag) =
                sliceLoadIntTlbNoForkAndNoRegister(scope, actionSlice.value, 32)
                    ?: return scopeDied

            val isSendMsgAction = tag eq sendMsgActionTag.unsignedExtendToInteger()
            val isReserveAction = tag eq reserveActionTag.unsignedExtendToInteger()

            when {
                resolver.eval(isSendMsgAction).isTrue -> {
                    scope.assert(isSendMsgAction)
                        ?: return scopeDied

                    val msgs =
                        parseAndPreprocessMessageAction(
                            scope,
                            resolver,
                            actionBody,
                            originalStmt,
                            originalStmt.destinationResolver,
                            unparsedAction.identifier,
                        )
                            ?: return scopeDied

                    Ok(msgs)
                }

                resolver.eval(isReserveAction).isTrue -> {
                    scope.assert(isReserveAction)
                        ?: return scopeDied
                    val parsingState = ParsingState(actionBody)
                    val mode =
                        sliceLoadIntTlbNoForkAndNoRegister(
                            scope,
                            actionBody,
                            sizeBits = 8,
                            isSigned = true,
                        )?.unwrap(parsingState) ?: return@with scopeDied
                    val fixedMode = scope.calcOnState { this.models.first().eval(mode) }
                    scope.assert(with(ctx) { fixedMode eq mode })
                        ?: return@with scopeDied
                    val modeConcrete = fixedMode.intValue()
                    logger.debug("Fixed the mode to be $modeConcrete")
                    val grams =
                        sliceLoadGramsTlbNoFork(
                            scope,
                            parsingState.slice,
                            null,
                        )?.unwrap(parsingState) ?: return@with scopeDied
                    Ok(
                        listOf(
                            ReserveAction(
                                modeConcrete,
                                grams,
                            ) to trueExpr,
                        ),
                    )
                }

                else -> {
                    error("Unknown action in C5 register")
                }
            }
        }

    fun resolveMessageReceivers(
        scope: TvmStepScopeManager,
        actions: List<ActionParseResult>,
        restActions: TvmStepScopeManager.(ActionsParsingResult) -> Unit,
    ) {
        val actionsParsingResult =
            ActionsParsingResult(
                actions.map {
                    when (it) {
                        is ReserveAction -> {
                            ParsedReserveAction(it.mode, it.grams)
                        }

                        is MessageActionParseResult -> {
                            ParsedMessageWithResolvedReceiver.construct(
                                it.resolvedReceiver,
                                MessageActionParseResult(
                                    it.content,
                                    it.sendMessageMode,
                                    it.resolvedReceiver,
                                    it.identifier,
                                ),
                            )
                        }
                    }
                },
            )
        return scope.restActions(actionsParsingResult)
    }

    private fun <T> listAllCombinations(
        variants: List<List<T>>,
        result: MutableList<List<T>>,
        curResult: MutableList<T> = mutableListOf(),
    ) {
        if (curResult.size == variants.size) {
            result.add(curResult.toList())
            return
        }
        val index = curResult.size
        variants[index].forEach { elem ->
            curResult.add(elem)
            listAllCombinations(variants, result, curResult)
            curResult.removeLast()
        }
    }

    fun extractListOfActions(
        scope: TvmStepScopeManager,
        actionsCell: UHeapRef,
    ): List<SliceRef>? {
        var cur = actionsCell.asCellRef()
        val actionList = mutableListOf<SliceRef>()

        while (true) {
            val slice = makeCellToSliceTlbNoFork(scope, cur)
            val remainingRefs = scope.calcOnState { getSliceRemainingRefsCount(slice.value) }

            val isEnd =
                scope.checkHasNextAction(remainingRefs)
                    ?: return null
            if (isEnd) {
                // TODO check that `remainingBits` is also zero
                break
            }

            val action =
                sliceLoadRefNoFork(scope, slice.value)?.let {
                    cur = it.second
                    it.first
                }
                    ?: return null
            actionList.add(action.asSliceRef())

            if (actionList.size > TvmContext.MAX_ACTIONS) {
                // TODO set error code
                return null
            }
        }

        return actionList.reversed()
    }

    /**
     * @return a list of possible parse results for [slice] paired with corresponding guards
     */
    private fun parseAndPreprocessMessageAction(
        scope: TvmStepScopeManager,
        resolver: TvmTestStateResolver,
        slice: UHeapRef,
        originalStmt: TsaArtificialActionParseInst,
        handler: DestinationDescription?,
        identifier: C5ActionIdentifier?,
    ): List<Pair<MessageActionParseResult, UBoolExpr>>? {
        val (_, sendMsgMode) =
            sliceLoadIntTlbNoForkAndNoRegister(scope, slice, 8, false)
                ?: return null
        val msg =
            scope.slicePreloadNextRef(slice)
                ?: return null

        logger.debug {
            "Parsing message from cell $msg"
        }

        val msgSlice = scope.calcOnState { allocSliceFromCell(msg) }
        makeCellToSliceTlbNoFork(scope, msg, msgSlice) // for further TL-B readings

        val nextStmtAction: TvmState.() -> Unit = {
            val nextStmt =
                originalStmt.copy(
                    yetUnparsedActions =
                        originalStmt.yetUnparsedActions.tailUnsafe(),
                    parsedAndPreprocessedActions =
                        originalStmt.parsedAndPreprocessedActions +
                            MessageActionParseResult(
                                content = null,
                                sendMessageMode = sendMsgMode,
                                resolvedReceiver = null,
                                identifier = null,
                            ),
                )
            newStmt(nextStmt)
        }
        val messageContentActual =
            parseMessageInfo(scope, resolver, msgSlice, nextStmtAction)
                ?: return null

        val senderAddressCell =
            scope.getCellContractInfoParam(ADDRESS_PARAMETER_IDX)
                ?: return null
        val senderAddressSlice = scope.calcOnState { allocSliceFromCell(senderAddressCell) }

        scope.calcOnState {
            dataCellInfoStorage.mapper.addAddressSlice(senderAddressSlice)
        }

        val commonMessageInfo =
            messageContentActual.commonMessageInfo.copy(
                srcAddressSlice = senderAddressSlice,
            )
        val messageContent =
            messageContentActual.copy(commonMessageInfo = commonMessageInfo)

        val receiverOptions =
            when (handler) {
                is LinearDestinations -> {
                    val index = originalStmt.parsedAndPreprocessedActions.size
                    val receiver = handler.destinations[index]
                    listOf(receiver)
                }

                is OpcodeToDestination -> {
                    val destinationVariants =
                        run {
                            val (result, innerStatus) =
                                chooseHandlerBasedOnOpcode(
                                    messageContent.body.asSlice().value,
                                    handler.outOpcodeToDestination,
                                    handler.other,
                                    resolver,
                                    scope,
                                )

                            innerStatus ?: return null

                            result ?: listOf(null)
                        }
                    destinationVariants
                }

                null -> {
                    listOf(null)
                }
            }.ifEmpty {
                listOf(null)
            }

        return receiverOptions.map { possibleReceiver ->
            val equality =
                run {
                    if (possibleReceiver != null) {
                        val destinationContractAddress =
                            scope.calcOnState {
                                (
                                    getContractInfoParamOf(
                                        ADDRESS_PARAMETER_IDX,
                                        possibleReceiver,
                                    ).cellValue as? UConcreteHeapRef
                                )?.let { allocSliceFromCell(it) }
                                    ?: error("Cannot extract contract address")
                            }
                        scope.slicesDataBitsAreEqual(
                            destinationContractAddress,
                            messageContentActual.commonMessageInfo.dstAddressSlice,
                        ) ?: return null
                    } else {
                        ctx.trueExpr
                    }
                }
            if (identifier is C5ActionIdentifier.Reserve) {
                error("Bad type")
            }

            MessageActionParseResult(
                content = messageContent,
                sendMessageMode = sendMsgMode,
                resolvedReceiver = possibleReceiver,
                identifier = identifier as? C5ActionIdentifier.MsgIdentifier,
            ) to equality
        }
    }

    private fun parseMessageInfo(
        scope: TvmStepScopeManager,
        resolver: TvmTestStateResolver,
        msgSlice: UConcreteHeapRef,
        nextStmtAction: TvmState.() -> Unit,
    ): TlbInternalMessageContent? =
        with(ctx) {
            val ptr = ParsingState(msgSlice)
            val tag =
                sliceLoadIntTlbNoForkAndNoRegister(scope, ptr.slice, 1)?.second
                    ?: return@with null
            val isInternalCond = tag eq zeroValue
            scope.assert(isInternalCond)
                ?: return@with null
            val messageContent =
                TlbInternalMessageContent.extractFromSlice(scope, ptr, resolver, quietBlock = nextStmtAction)
                    ?: return@with null

            return messageContent
        }

    private fun TvmStepScopeManager.checkHasNextAction(remainingRefs: UExpr<TvmSizeSort>): Boolean? =
        with(ctx) {
            val cond = remainingRefs eq zeroSizeExpr
            val checkRes = checkSat(cond)
            val invertedRes = checkSat(cond.not())

            if (checkRes != null && invertedRes != null) {
                doWithState {
                    setExit(TvmResult.TvmSoftFailure(TvmSymbolicC5, phase))
                }
                return null
            }

            if (checkRes == null && invertedRes == null) {
                error("Should not be reachable")
            }

            checkRes != null
        }

    companion object {
        private val logger = object : KLogging() {}.logger
    }
}

fun <T> chooseHandlerBasedOnOpcode(
    msgBodySlice: UHeapRef,
    variants: Map<String, T>,
    defaultVariant: T?,
    resolver: TvmTestStateResolver,
    scope: TvmStepScopeManager,
): Pair<T?, Unit?> =
    with(scope.ctx) {
        val msgBodyCell =
            scope.calcOnState {
                memory.readField(
                    msgBodySlice,
                    TvmContext.sliceCellField,
                    addressSort,
                )
            }

        val leftBits =
            scope.calcOnState {
                fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, msgBodyCell)
            }

        val hasOpcode = mkBvSignedGreaterOrEqualExpr(leftBits, mkSizeExpr(OP_BITS.toInt()))
        val handler =
            if (resolver.eval(hasOpcode).isTrue) {
                scope.assert(hasOpcode)
                    ?: return null to null

                val inOpcode =
                    sliceLoadIntTlbNoForkAndNoRegister(scope, msgBodySlice, OP_BITS.toInt())?.second
                        ?: return null to null

                val concreteOp = resolver.eval(inOpcode)
                val concreteOpHex =
                    concreteOp.bigIntValue().toString(16).padStart(TvmContext.OP_BYTES.toInt(), '0')
                val concreteHandler = variants[concreteOpHex]

                if (concreteHandler != null) {
                    scope.assert(inOpcode eq concreteOp)
                        ?: return null to null

                    concreteHandler
                } else {
                    defaultVariant
                }
            } else {
                defaultVariant
            }

        return handler to Unit
    }

fun TvmStepScopeManager.concretizeBySplit(
    flag: UBoolExpr,
    restActions: TvmStepScopeManager.(Boolean) -> Unit,
) {
    val actions =
        listOf(
            TvmStepScopeManager.ActionOnCondition(
                action = {},
                caseIsExceptional = false,
                condition = flag,
                paramForDoForAllBlock = true,
            ),
            TvmStepScopeManager.ActionOnCondition(
                action = {},
                caseIsExceptional = false,
                condition = with(ctx) { flag.not() },
                paramForDoForAllBlock = false,
            ),
        )
    doWithConditions(actions, restActions)
}
