package org.usvm.machine.state

import io.ksmt.expr.KBitVecValue
import io.ksmt.expr.KBvZeroExtensionExpr
import io.ksmt.expr.KInterpretedValue
import io.ksmt.sort.KBvSort
import io.ksmt.utils.powerOfTwo
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toPersistentList
import org.ton.bitstring.BitString
import org.ton.bytecode.BALANCE_PARAMETER_IDX
import org.ton.bytecode.INBOUND_MESSAGE_VALUE_PARAMETER_IDX
import org.ton.bytecode.IN_MSG_PARAMS_IDX
import org.ton.bytecode.MethodId
import org.ton.bytecode.TIME_PARAMETER_IDX
import org.ton.bytecode.TsaArtificialExitInst
import org.ton.bytecode.TsaArtificialJmpToContInst
import org.ton.bytecode.TsaArtificialOnComputePhaseExitInst
import org.ton.bytecode.TsaContractCode
import org.ton.bytecode.TvmCell
import org.ton.bytecode.TvmCellData
import org.ton.bytecode.TvmCellValue
import org.ton.bytecode.TvmExceptionContinuation
import org.ton.bytecode.TvmInst
import org.ton.bytecode.TvmMethod
import org.ton.bytecode.TvmOrdContinuation
import org.ton.cell.Cell
import org.ton.cell.buildCell
import org.ton.hashmap.HashMapE
import org.ton.tlb.exception.UnknownTlbConstructorException
import org.usvm.NULL_ADDRESS
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UMockSymbol
import org.usvm.api.makeSymbolicPrimitive
import org.usvm.api.writeField
import org.usvm.isAllocated
import org.usvm.isTrue
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmContext.Companion.ADDRESS_BITS
import org.usvm.machine.TvmContext.Companion.INT_BITS
import org.usvm.machine.TvmContext.Companion.dictKeyLengthField
import org.usvm.machine.TvmContext.Companion.tctx
import org.usvm.machine.TvmContext.TvmInt257Sort
import org.usvm.machine.TvmSizeSort
import org.usvm.machine.TvmStepScopeManager
import org.usvm.machine.intValue
import org.usvm.machine.maxUnsignedValue
import org.usvm.machine.slicing.checkSliced
import org.usvm.machine.slicing.forkMulti
import org.usvm.machine.state.TvmStack.TvmStackIntValue
import org.usvm.machine.state.TvmStack.TvmStackTupleValueConcreteNew
import org.usvm.machine.state.hash.TvmSymbolicHashSymbol
import org.usvm.machine.state.messages.ReceivedMessage
import org.usvm.machine.state.messages.bounce
import org.usvm.machine.state.messages.bounced
import org.usvm.machine.state.messages.createdAt
import org.usvm.machine.state.messages.createdLt
import org.usvm.machine.state.messages.fwdFee
import org.usvm.machine.state.messages.getMsgValue
import org.usvm.machine.state.messages.msgValue
import org.usvm.machine.state.messages.srcAddressSlice
import org.usvm.machine.state.messages.stateInit
import org.usvm.machine.toTvmCell
import org.usvm.machine.types.ConcreteCellRef
import org.usvm.machine.types.TvmBuilderType
import org.usvm.machine.types.TvmCellType
import org.usvm.machine.types.TvmDataCellType
import org.usvm.machine.types.TvmDictCellType
import org.usvm.machine.types.TvmFinalReferenceType
import org.usvm.machine.types.TvmNullType
import org.usvm.machine.types.TvmSliceType
import org.usvm.machine.types.TvmType
import org.usvm.machine.types.asCellRef
import org.usvm.machine.types.getPossibleTypes
import org.usvm.memory.GuardedExpr
import org.usvm.memory.foldHeapRef
import org.usvm.mkSizeAddExpr
import org.usvm.mkSizeExpr
import org.usvm.sizeSort
import org.usvm.solver.USatResult
import org.usvm.solver.UUnknownResult
import org.usvm.solver.UUnsatResult
import org.usvm.test.resolver.HashMapESerializer
import org.usvm.types.USingleTypeStream
import org.usvm.utils.flattenReferenceIte
import java.math.BigInteger

val TvmState.lastStmt get() = pathNode.statement

fun TvmState.newStmt(stmt: TvmInst) {
    pathNode += stmt
}

fun TvmInst.nextStmt(): TvmInst =
    location.codeBlock.instList.getOrNull(location.index + 1)
        ?: error("Unexpected end of the code block ${location.codeBlock}")

fun TvmState.c2IsDefault(): Boolean {
    val c2 = registersOfCurrentContract.c2.value
    return c2 == TvmExceptionContinuation
}

fun TvmContext.setFailure(
    failure: TvmResult.TvmErrorExit,
    level: TvmFailureType = TvmFailureType.UnknownError,
    param: UExpr<TvmInt257Sort> = zeroValue,
    implicitThrow: Boolean = true,
): (TvmState) -> Unit =
    { state ->
        if (implicitThrow) {
            state.consumeGas(IMPLICIT_EXCEPTION_THROW_GAS)
        }

        // Throwing exception clears the current stack and pushes its parameter and exit code
        state.stack.clear()
        state.stack.addInt(param)
        with(state.ctx) {
            state.stack.addInt(failure.exitCode.toBv257())
        }

        val c2 = state.registersOfCurrentContract.c2.value
        if (state.c2IsDefault()) {
            state.setExit(TvmResult.TvmFailure(failure, level, state.phase, state.pathNode))
        } else {
            state.newStmt(TsaArtificialJmpToContInst(c2, state.lastStmt.location))
        }
    }

fun TvmState.setExit(result: TvmResult.TvmTerminalResult) {
    if (result.isExceptional()) {
        isExceptional = true
    }
    when (val phase = phase) {
        is TvmComputePhase -> {
            newStmt(TsaArtificialOnComputePhaseExitInst(result, lastStmt.location))
        }

        is TvmActionPhase -> {
            newStmt(TsaArtificialExitInst(phase.computePhaseResult, result, lastStmt.location))
        }

        is TvmBouncePhase -> {
            // for now, substitute error from action phase
            newStmt(TsaArtificialExitInst(phase.computePhaseResult, result, lastStmt.location))
        }

        else -> {
            error("Unexpected exit on phase: $phase")
        }
    }
}

/**
 * @param mightBeExotic if true, the cell is either ordinary or a library reference cell;
 * other exotic cell types are not supported for input cells.
 */
fun TvmState.generateSymbolicCell(mightBeExotic: Boolean = false): UConcreteHeapRef =
    generateSymbolicRef(TvmCellType).also {
        if (mightBeExotic) {
            pathConstraints += exoticCellIsLibraryReference(it)
        } else {
            fieldManagers.cellExoticFieldManager.writeIsExotic(this@generateSymbolicCell, it, ctx.falseExpr)
        }
    }

private const val EXOTIC_CELL_TYPE_BITS = 8
private const val LIBRARY_REFERENCE_CELL_TYPE = 2
private const val LIBRARY_REFERENCE_CELL_DATA_BITS = EXOTIC_CELL_TYPE_BITS + 256

/**
 * Library reference cell: `0x02` type byte followed by the 256-bit hash of the library, no refs.
 */
private fun TvmState.exoticCellIsLibraryReference(cell: UConcreteHeapRef): UBoolExpr =
    with(ctx) {
        val isExotic = fieldManagers.cellExoticFieldManager.readCellIsExotic(this@exoticCellIsLibraryReference, cell)
        val dataLength =
            fieldManagers.cellDataLengthFieldManager.readCellDataLength(
                this@exoticCellIsLibraryReference,
                cell,
            )
        val refsLength =
            fieldManagers.cellRefsLengthFieldManager.readCellRefLength(
                this@exoticCellIsLibraryReference,
                cell,
            )
        // cell data is aligned to the most significant bit
        val data =
            fieldManagers.cellDataFieldManager.readCellDataWithoutAsserts(
                this@exoticCellIsLibraryReference,
                cell,
            )
        val typeByte =
            mkBvExtractExpr(
                high = TvmContext.MAX_DATA_LENGTH - 1,
                low = TvmContext.MAX_DATA_LENGTH - EXOTIC_CELL_TYPE_BITS,
                value = data,
            )
        isExotic implies
            mkAnd(
                dataLength eq mkSizeExpr(LIBRARY_REFERENCE_CELL_DATA_BITS),
                refsLength eq mkSizeExpr(0),
                typeByte eq mkBv(LIBRARY_REFERENCE_CELL_TYPE, EXOTIC_CELL_TYPE_BITS.toUInt()),
            )
    }

// a symbolic cell may come from a refs region node created by another state, so it must be initialized
// as in [generateSymbolicCell]
fun TvmState.ensureSymbolicCellInitialized(ref: UHeapRef) =
    ensureSymbolicRefInitialized(ref, TvmCellType) {
        fieldManagers.cellExoticFieldManager.writeIsExotic(this, it, ctx.falseExpr)
    }

fun TvmState.generateSymbolicSlice(): UConcreteHeapRef =
    generateSymbolicRef(TvmSliceType).also { initializeSymbolicSlice(it) }

fun TvmState.ensureSymbolicSliceInitialized(ref: UHeapRef) =
    ensureSymbolicRefInitialized(ref, TvmSliceType) { initializeSymbolicSlice(it) }

fun TvmState.initializeSymbolicSlice(ref: UConcreteHeapRef) =
    with(ctx) {
        // Assume that all input slices were not read, that means dataPos == 0 and refsPos == 0
        fieldManagers.cellDataLengthFieldManager.writeSliceDataPos(memory, ref, zeroSizeExpr)
        memory.writeField(ref, TvmContext.sliceRefPosField, sizeSort, zeroSizeExpr, guard = trueExpr)

        // Cell in input slices must be represented with static refs to be correctly processed in TvmCellRefsRegion
        val cell = generateSymbolicCell()
        memory.writeField(ref, TvmContext.sliceCellField, addressSort, cell, guard = trueExpr)
        memory.types.allocate(cell.address, TvmDataCellType)
    }

fun TvmState.generateSymbolicBuilder(): UConcreteHeapRef = generateSymbolicRef(TvmBuilderType)

fun TvmState.ensureSymbolicBuilderInitialized(ref: UHeapRef) = ensureSymbolicRefInitialized(ref, TvmBuilderType)

/**
 * @return `false` on UNSAT and UNKNOWN
 */
fun TvmStepScopeManager.assertIfSat(constraint: UBoolExpr): Boolean {
    val originalState = calcOnState { this }
    val (stateWithConstraint) = originalState.forkMulti(listOf(constraint))
    return stateWithConstraint != null
}

fun TvmContext.signedIntegerFitsBits(
    value: UExpr<TvmInt257Sort>,
    bits: UInt,
): UBoolExpr =
    when {
        bits == 0u -> {
            value eq zeroValue
        }

        bits >= INT_BITS -> {
            trueExpr
        }

        else -> {
            mkAnd(
                mkBvSignedLessOrEqualExpr(value, powerOfTwo(bits - 1u).minus(BigInteger.ONE).toBv257()),
                mkBvSignedGreaterOrEqualExpr(value, powerOfTwo(bits - 1u).negate().toBv257()),
            )
        }
    }

/**
 * Since TVM integers have a signed representation only, every non-negative integer fits in 256 bits
 */
fun TvmContext.unsignedIntegerFitsBits(
    value: UExpr<TvmInt257Sort>,
    bits: UInt,
): UBoolExpr =
    when {
        bits == 0u -> {
            value eq zeroValue
        }

        bits >= INT_BITS - 1u -> {
            mkBvSignedGreaterOrEqualExpr(value, zeroValue)
        }

        else -> {
            mkAnd(
                mkBvSignedLessOrEqualExpr(value, maxUnsignedValue(bits).toBv257()),
                mkBvSignedGreaterOrEqualExpr(value, zeroValue),
            )
        }
    }

/**
 * 0 <= [bits] <= 257
 */
fun TvmContext.signedIntegerFitsBits(
    value: UExpr<TvmInt257Sort>,
    bits: UExpr<TvmInt257Sort>,
): UBoolExpr =
    mkAnd(
        mkBvSignedLessOrEqualExpr(bvMinValueSignedExtended(bits), value),
        mkBvSignedLessOrEqualExpr(value, bvMaxValueSignedExtended(bits)),
    )

/**
 * 0 <= [bits] <= 256
 *
 * @see unsignedIntegerFitsBits
 */
fun TvmContext.unsignedIntegerFitsBits(
    value: UExpr<TvmInt257Sort>,
    bits: UExpr<TvmInt257Sort>,
): UBoolExpr =
    mkAnd(
        mkBvSignedLessOrEqualExpr(zeroValue, value),
        mkBvSignedLessOrEqualExpr(value, bvMaxValueUnsignedExtended(bits)),
    )

/**
 * 0 <= [sizeBits] <= 257
 */
fun <Sort : KBvSort> TvmContext.bvMinValueSignedExtended(sizeBits: UExpr<Sort>): UExpr<Sort> {
    val zero = mkBv(0, sizeBits.sort)
    val one = mkBv(1, sizeBits.sort)
    return mkIte(
        condition = sizeBits eq zero,
        trueBranch = {
            zero
        },
        falseBranch = {
            mkBvNegationExpr(mkBvShiftLeftExpr(one, mkBvSubExpr(sizeBits, one)))
        },
    )
}

/**
 * 0 <= [sizeBits] <= 257
 */
fun <Sort : KBvSort> TvmContext.bvMaxValueSignedExtended(sizeBits: UExpr<Sort>): UExpr<Sort> {
    val zero = mkBv(0, sizeBits.sort)
    val one = mkBv(1, sizeBits.sort)
    return mkIte(
        condition = sizeBits eq zero,
        trueBranch = {
            zero
        },
        falseBranch = {
            mkBvSubExpr(mkBvShiftLeftExpr(one, mkBvSubExpr(sizeBits, one)), one)
        },
    )
}

/**
 * 0 <= [sizeBits] <= 256
 *
 * @see unsignedIntegerFitsBits
 */
fun TvmContext.bvMaxValueUnsignedExtended(sizeBits: UExpr<TvmInt257Sort>): UExpr<TvmInt257Sort> =
    mkBvSubExpr(mkBvShiftLeftExpr(oneValue, sizeBits), oneValue)

fun TvmState.calcConsumedGas(): UExpr<TvmSizeSort> =
    gasUsageHistory.fold(ctx.zeroSizeExpr) { acc, value -> ctx.mkSizeAddExpr(acc, value.second) }

/**
 * @property eventBegin is the beginning time of the event (see docs of [TvmMessageDrivenContractExecutionEntry])
 * @property eventEnd is an exclusive end boundary of `gasUsageHistory`.
 * After execution of the control-changing instruction X, we have already appended the
 * gas that accounts for X instruction, and we write `gasUsageHistory.size` as the previous event end
 * and current event begin. Thus, the eventEnd index withing gasUsageHistory does not belong to the
 * corresponding phase and is an exclusive boundary.
 */
fun TvmState.calcPhaseConsumedGas(
    eventBegin: Int,
    eventEnd: Int,
): UExpr<TvmSizeSort> =
    gasUsageHistory.subList(eventBegin, eventEnd).fold(ctx.zeroSizeExpr) { acc, value ->
        ctx.mkSizeAddExpr(acc, value.second)
    }

private data class RefInfo(
    val type: TvmType,
    val ref: UConcreteHeapRef,
    val guard: UBoolExpr,
)

private fun TvmState.getRefLeaves(value: UHeapRef): List<RefInfo> {
    val refHandler = { acc: MutableList<RefInfo>, ref: GuardedExpr<UConcreteHeapRef> ->
        val cur = memory.types.getTypeStream(ref.expr)
        require(cur is USingleTypeStream)
        acc += RefInfo(cur.commonSuperType, ref.expr, ref.guard)
        acc
    }
    return foldHeapRef(
        ref = value,
        initial = mutableListOf(),
        initialGuard = ctx.trueExpr,
        collapseHeapRefs = false,
        staticIsConcrete = true,
        blockOnConcrete = refHandler,
        blockOnSymbolic = { _, ref -> error("Unexpected symbolic ref ${ref.expr}") },
    )
}

fun TvmState.assertType(
    value: UHeapRef,
    type: TvmType,
) {
    check(type !is TvmDictCellType && type !is TvmDataCellType) {
        "For asserting TvmDictCellType or TvmDataCellType, use special methods"
    }

    if (value is UConcreteHeapRef && value.address == NULL_ADDRESS) {
        require(type is TvmNullType)
        return
    }
    val refOldTypes = getRefLeaves(value)
    refOldTypes.forEach { (oldType, ref) ->
        if (typeSystem.isSupertype(oldType, type)) {
            memory.types.allocate(ref.address, type)
        } else if (!typeSystem.isSupertype(type, oldType)) {
            throw TypeCastException(oldType, type)
        }
    }
}

fun TvmState.extractFullCellIfItIsConcrete(ref: UConcreteHeapRef): Cell? =
    with(ctx) {
        // the data fields of other refs (e.g. allocated dictionaries) do not describe their content
        val type = getPossibleTypes(ref).singleOrNull()
        if (!ref.isAllocated || (type != TvmDataCellType && type != TvmBuilderType)) {
            return null
        }

        val data =
            fieldManagers.cellDataFieldManager.readCellDataForBuilderOrAllocatedCell(
                this@extractFullCellIfItIsConcrete,
                ref,
            )
        val dataLength =
            fieldManagers.cellDataLengthFieldManager.readCellDataLength(this@extractFullCellIfItIsConcrete, ref)
        val refsLength =
            fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this@extractFullCellIfItIsConcrete, ref)

        val isExotic = fieldManagers.cellExoticFieldManager.readCellIsExotic(this@extractFullCellIfItIsConcrete, ref)

        if (data !is KInterpretedValue ||
            dataLength !is KInterpretedValue ||
            refsLength !is KInterpretedValue ||
            isExotic !is KInterpretedValue
        ) {
            return null
        }

        val children =
            List(refsLength.intValue()) { i ->
                val child =
                    readCellRef(ref, i.toBv()) as? UConcreteHeapRef
                        ?: return@with null
                extractFullCellIfItIsConcrete(child)
                    ?: return@with null
            }

        val dataStr = (data as KBitVecValue).stringValue.take(dataLength.intValue()).map { it == '1' }

        return if (isExotic.isTrue) {
            buildCell {
                this.isExotic = true
                storeBits(dataStr)
                children.forEach { storeRef(it) }
            }
        } else {
            Cell(BitString.of(dataStr), *children.toTypedArray())
        }
    }

/**
 * Return true if transformed.
 * */
private fun TvmState.transformToConcreteDictIfPossible(
    ref: UConcreteHeapRef,
    keyLength: Int,
): Boolean =
    with(ctx) {
        val oldType = getRefLeaves(ref).single().type
        check(oldType is TvmDataCellType) {
            "Unexpected type in transformToConcreteDictIfPossible: $oldType"
        }

        val cell =
            extractFullCellIfItIsConcrete(ref)
                ?: return false

        val codec = HashMapE.tlbCodec(keyLength, HashMapESerializer)
        val parsedDict =
            kotlin
                .runCatching {
                    codec.loadTlb(Cell(BitString(true), cell))
                }.getOrElse {
                    return false
                }
//        During the HashmapE codec loading, the part of hashmap apart from the constructor is parsed lazily via CellRefImpl which stores codec and and cell and lazily applies the loading upon request to delegated property `CellRefImpl.value`.
//        As such, we can accept even malformed dictionary forms here.
//        For instance, when the `cell` is empty, the constructor in `codec.loadTlb` will be successfully parsed (as it is explicitly provided), however, the `content` will trigger the further loading and will cause an exception.
//        To work around it, we introduce this try-catch block.
        val content =
            try {
                parsedDict.map { (keyBitString, valueCell) ->
                    val cellRef = allocateCell(valueCell.toTvmCell())
                    val sliceValue = allocSliceFromCell(cellRef)
                    val key = mkBv(keyBitString.toBinary(), keyLength.toUInt())
                    key to sliceValue
                }
            } catch (_: UnknownTlbConstructorException) {
                return false
            }

        memory.types.allocate(ref.address, TvmDictCellType)
        memory.writeField(ref, dictKeyLengthField, sizeSort, mkSizeExpr(keyLength), guard = trueExpr)
        initializeConcreteDict(ref, DictId(keyLength), content, mkBvSort(keyLength.toUInt()))

        return true
    }

private fun TvmStepScopeManager.assertConcreteCellType(
    value: UHeapRef,
    newType: TvmType,
    badType: TvmFinalReferenceType,
    exit: TvmResult.TvmSoftFailureExit,
): Unit? {
    val refOldTypes = calcOnState { getRefLeaves(value) }
    val badCellTypeGuard =
        with(ctx) {
            refOldTypes.fold(falseExpr as UBoolExpr) { acc, info ->
                if (info.type != badType) {
                    acc
                } else {
                    acc or info.guard
                }
            }
        }
    fork(
        ctx.mkNot(badCellTypeGuard),
        falseStateIsExceptional = true,
        blockOnFalseState = {
            setExit(TvmResult.TvmSoftFailure(exit, calcOnState { phase }))
        },
    ) ?: return null

    doWithState {
        refOldTypes.forEach { (oldType, ref) ->
            if (oldType == badType) {
                // do nothing
            } else if (typeSystem.isSupertype(oldType, newType)) {
                memory.types.allocate(ref.address, newType)
            } else if (!typeSystem.isSupertype(newType, oldType)) {
                throw TypeCastException(oldType, newType)
            }
        }
    }

    return Unit
}

fun TvmStepScopeManager.assertDictType(
    value: UHeapRef,
    keyLength: Int,
): Unit? {
    val refs = calcOnState { getRefLeaves(value) }
    refs.forEach { info ->
        if (info.type == TvmDataCellType) {
            calcOnState { transformToConcreteDictIfPossible(info.ref, keyLength) }
        }
    }
    return assertConcreteCellType(
        value,
        newType = TvmDictCellType,
        badType = TvmDataCellType,
        TvmDictOperationOnDataCell,
    )
}

fun TvmStepScopeManager.assertDataCellType(value: UHeapRef): Unit? =
    assertConcreteCellType(
        value,
        newType = TvmDataCellType,
        badType = TvmDictCellType,
        TvmDataCellOperationOnDict,
    )

fun TvmStepScopeManager.assertBuilderType(value: UHeapRef): Unit? =
    assertConcreteCellType(
        value,
        newType = TvmBuilderType,
        badType = TvmDictCellType, // any non-builder type will do
        TvmDataCellOperationOnDict,
    )

fun TvmStepScopeManager.killCurrentState() =
    with(ctx) {
        assert(falseExpr).also {
            check(it == null) {
                "Unexpected not null [assert(falseExpr)] result"
            }
        }
    }

fun initializeContractExecutionMemory(
    contractsCode: List<TsaContractCode>,
    state: TvmState,
    contractId: ContractId,
    message: ReceivedMessage?,
    allowInputStackValues: Boolean,
): TvmContractExecutionMemory {
    val contractCode = contractsCode[contractId]
    val ctx = state.ctx
    val c4 =
        state.contractIdToC4Register[contractId]
            ?: error("c4 for contract $contractId is not found")

    val stack = TvmStack(ctx, allowInputValues = allowInputStackValues)

    val firstElementOfC7 =
        with(ctx) {
            val oldFirstElementOfC7 =
                state.contractIdToFirstElementOfC7[contractId]
                    ?: error("First element of c7 for contract $contractId not found")
            val newMsgValue = message?.getMsgValue() ?: state.ctx.zeroValue
            val oldBalance =
                oldFirstElementOfC7[BALANCE_PARAMETER_IDX, stack]
                    .cell(stack)
                    ?.tupleValue
                    ?.get(0, stack)
                    ?.cell(stack)
                    ?.intValue
                    ?: error("Cannot extract old balance from oldFirstElementOfC7")
            val newBalance = mkBvAddExpr(oldBalance, newMsgValue)
            val newEntries =
                oldFirstElementOfC7.entries.mapIndexed { index, entry ->
                    when (index) {
                        BALANCE_PARAMETER_IDX -> {
                            TvmStack.TvmConcreteStackEntry(makeBalanceEntry(ctx, newBalance))
                        }

                        INBOUND_MESSAGE_VALUE_PARAMETER_IDX -> {
                            TvmStack.TvmConcreteStackEntry(makeIncomingValueEntry(ctx, newMsgValue))
                        }

                        TIME_PARAMETER_IDX -> {
                            TvmStack.TvmConcreteStackEntry(TvmStackIntValue(state.time))
                        }

                        IN_MSG_PARAMS_IDX -> {
                            message?.buildMessageParams(state) ?: buildEmptyMessageParams(state)
                        }

                        else -> {
                            entry
                        }
                    }
                }
            val newFirstElementOfC7 = TvmStackTupleValueConcreteNew(ctx, newEntries.toPersistentList())
            state.contractIdToFirstElementOfC7 =
                state.contractIdToFirstElementOfC7.put(contractId, newFirstElementOfC7)
            newFirstElementOfC7
        }

    return TvmContractExecutionMemory(
        stack,
        TvmRegisters(
            ctx,
            C0Register(ctx.quit0Cont),
            C1Register(ctx.quit1Cont),
            C2Register(TvmExceptionContinuation),
            C3Register(TvmOrdContinuation(contractCode.mainMethod, contractCode.codeCell), contractCode),
            c4,
            C5Register(TvmCellValue(state.emptyRefValue.emptyCell)),
            C7Register(state.initC7(firstElementOfC7)),
        ),
    )
}

private fun ReceivedMessage.buildMessageParams(state: TvmState): TvmStack.TvmConcreteStackEntry =
    TvmStack.TvmConcreteStackEntry(
        TvmStackTupleValueConcreteNew(
            state.ctx,
            persistentListOf(
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(bounce())),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(bounced())),
                TvmStack.TvmConcreteStackEntry(
                    TvmStack.TvmStackSliceValue(
                        srcAddressSlice() ?: state.allocSliceFromCell(
                            TvmCell(TvmCellData("00"), refs = emptyList()),
                        ),
                    ),
                ),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(fwdFee() ?: state.ctx.zeroValue)),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(createdLt())),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(createdAt())),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(msgValue())), // orig_value
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(msgValue())),
                TvmStack.TvmConcreteStackEntry(TvmStack.TvmStackNullValue), // value_extra
                TvmStack.TvmConcreteStackEntry(
                    stateInit()?.let {
                        TvmStack.TvmStackCellValue(it)
                    } ?: TvmStack.TvmStackNullValue,
                ),
            ),
        ),
    )

private fun buildEmptyMessageParams(state: TvmState) =
    TvmStack.TvmConcreteStackEntry(
        TvmStackTupleValueConcreteNew(
            state.ctx,
            persistentListOf(
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(state.ctx.zeroValue)),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(state.ctx.zeroValue)),
                TvmStack.TvmConcreteStackEntry(
                    TvmStack.TvmStackSliceValue(
                        state.allocSliceFromCell(
                            TvmCell(TvmCellData("00"), refs = emptyList()),
                        ),
                    ),
                ),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(state.ctx.zeroValue)),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(state.ctx.zeroValue)),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(state.ctx.zeroValue)),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(state.ctx.zeroValue)),
                TvmStack.TvmConcreteStackEntry(TvmStackIntValue(state.ctx.zeroValue)),
                TvmStack.TvmConcreteStackEntry(TvmStack.TvmStackNullValue),
                TvmStack.TvmConcreteStackEntry(TvmStack.TvmStackNullValue),
            ),
        ),
    )

/**
 * Whether the current contract handles a received message, executed COMMIT and then
 * failed (or may fail) in the compute phase.
 *
 * In TON, such a compute phase is successful: the committed actions are processed in the action phase and
 * the committed data becomes the new contract state. So the execution changes the contract state,
 * and its failure must be kept even if failures are forbidden (see `tsa_forbid_failures`).
 *
 * Failures in the action phase are not covered: they roll back the contract state.
 */
fun TvmState.isFailureAfterCommitInComputePhase(contractsCode: List<TsaContractCode>): Boolean {
    if (receivedMessage == null || contractsCode[currentContract].isContractWithTSACheckerFunctions) {
        return false
    }
    val commitedState =
        lastCommitedStateOfContracts[currentContract]
            ?: return false
    if (!commitedState.byCommitInstruction) {
        return false
    }
    val computePhaseResult =
        when (val phase = phase) {
            is TvmComputePhase -> return true
            is TvmBouncePhase -> phase.computePhaseResult
            is TvmExitPhase -> phase.computePhaseResult
            else -> return false
        }
    return computePhaseResult is TvmResult.TvmFailure
}

fun TvmState.contractEpilogue(isChecker: Boolean) {
    contractIdToFirstElementOfC7 =
        contractIdToFirstElementOfC7.put(
            currentContract,
            registersOfCurrentContract.c7.value[0, stack].cell(stack) as TvmStackTupleValueConcreteNew,
        )
    if (isChecker) {
        checkerC7 = registersOfCurrentContract.c7
    }
    val commitedState =
        lastCommitedStateOfContracts[currentContract]
            ?: return

    contractIdToC4Register = contractIdToC4Register.put(currentContract, commitedState.c4)
    // last commited state is cleared, as [currentContract] can be visited multiple times
    lastCommitedStateOfContracts = lastCommitedStateOfContracts.remove(currentContract)
}

fun TvmState.switchToFirstMethodInContract(
    contractCode: TsaContractCode,
    methodId: MethodId,
) = with(ctx) {
    if (tvmOptions.useMainMethodForInitialMethodJump) {
        val methodIdAsInt = methodId.toBv257()
        stack.addInt(methodIdAsInt)
        newStmt(contractCode.mainMethod.instList.first())
    } else {
        val method =
            contractCode.methods[methodId]
                ?: error("Method $methodId not found")
        newStmt(method.instList.first())
    }
}

fun TvmState.switchDirectlyToMethodInContract(method: TvmMethod) = newStmt(method.instList.first())

/**
 * Generates a symbolic sender address for the `tsa_enable_auth_check` intrinsic.
 * @return (address, authCheckInfo)
 */
fun TvmState.generateSymbolicAuthCheckAddress(): Pair<ConcreteCellRef, TsaAccountIdSymbol> =
    with(ctx) {
        val workchain = mkBv(0, 8u)
        val code = generateSymbolicCell(mightBeExotic = true)
        val data = generateSymbolicCell(mightBeExotic = true)
        val stateInitBuilder = allocEmptyBuilder()
        /*
        _ split_depth:(Maybe (## 5)) special:(Maybe TickTock)
        code:(Maybe ^Cell) data:(Maybe ^Cell)
        library:(HashmapE 256 SimpleLib) = StateInit;
         */
        val stateInitBits = 0b00110
        builderSetDataUnsafe(stateInitBuilder, mkBv(stateInitBits, 5U))
        builderStoreNextRefNoOverflowCheck(stateInitBuilder, code)
        builderStoreNextRefNoOverflowCheck(stateInitBuilder, data)
        val stateInit = builderToCell(stateInitBuilder)
        val mockedHash = mockHash(stateInit)
        val boundStateInitHash =
            (mockedHash as? KBvZeroExtensionExpr)?.value as? TvmSymbolicHashSymbol
                ?: error("Unexpected symbol: $mockedHash")
        val symbolicAccountId = makeSymbolicPrimitive(mkBvSort(256u), TvmTrackedLiteral("symbolic_account_id"))
        val isStateInit = makeSymbolicPrimitive(boolSort, TvmTrackedLiteral("is_mock_account_id_stateinit"))
        val tsaAccountId = ctx.mkTsaAccountIdSymbol(isStateInit, boundStateInitHash, symbolicAccountId, data, code)
        val address =
            allocDataCellFromData(
                mkBvConcatExpr(
                    mkBvConcatExpr(
                        // addr_std$10 anycast:(Maybe Anycast)
                        mkBv("100", 3u),
                        // workchain_id:int8
                        workchain,
                    ),
                    // address:bits256
                    tsaAccountId,
                ),
            )
        return address.asCellRef() to tsaAccountId
    }

// second value is workchain
fun TvmState.generateSymbolicAddressCell(literal: TvmTrackedLiteral): Pair<UConcreteHeapRef, UExpr<UBvSort>> =
    with(ctx) {
        val workchain = mkBv(0, 8u) // TODO: consider other workchains?
        val address =
            allocDataCellFromData(
                mkBvConcatExpr(
                    mkBvConcatExpr(
                        // addr_std$10 anycast:(Maybe Anycast)
                        mkBv("100", 3u),
                        // workchain_id:int8
                        workchain,
                    ),
                    // address:bits256
                    makeSymbolicPrimitive(mkBvSort(ADDRESS_BITS.toUInt()), literal),
                ),
            )
        return address to workchain
    }

enum class CheckerCallResult {
    WAS_CALLED,
    WAS_NOT_CALLED,
    MSG_CONSTRUCTION_OVERFLOW,
}

/**
 * @return `null` if the method was not called
 */
fun TvmStepScopeManager.callCheckerMethodIfExists(
    methodId: MethodId,
    returnStmt: TvmInst,
    contractsCode: List<TsaContractCode>,
    pushArgumentsOnStack: TvmState.() -> Unit?,
): CheckerCallResult =
    calcOnState {
        val checkerContractIds =
            contractsCode.mapIndexedNotNull { index, code ->
                if (code.isContractWithTSACheckerFunctions) index to code else null
            }
        if (checkerContractIds.size >= 2) {
            error("Too many checker contracts (ids: ${checkerContractIds.map { it.first }})")
        }
        val (checkerContractId, checkerCode) =
            checkerContractIds.singleOrNull()
                ?: return@calcOnState CheckerCallResult.WAS_NOT_CALLED
        require(checkerContractId != currentContract) {
            "calCheckerMethod is expected to be called outside of checker"
        }
        val method = checkerCode.methods[methodId] ?: return@calcOnState CheckerCallResult.WAS_NOT_CALLED
        // after this point, we always return non-null

        val oldMemory = TvmContractExecutionMemory(stack, registersOfCurrentContract)
        contractStack =
            contractStack.add(
                TvmEventInformation(
                    currentContract,
                    returnStmt,
                    oldMemory,
                    0,
                    phaseBeginTime = currentPhaseBeginTime,
                    phaseEndTime = currentPhaseEndTime,
                    receivedMessage = receivedMessage,
                    computeFee = currentComputeFeeUsed,
                    isExceptional = isExceptional,
                    phase = phase,
                ),
            )
        val executionMemory =
            initializeContractExecutionMemory(
                contractsCode,
                this,
                checkerContractId,
                message = null,
                allowInputStackValues = false,
            )

        phase = TvmComputePhase
        currentPhaseBeginTime = pseudologicalTime
        currentPhaseEndTime = null
        receivedMessage = null
        currentComputeFeeUsed = null
        isExceptional = false
        currentContract = checkerContractId
        registersOfCurrentContract = executionMemory.registers
        val storedC7 = checkerC7
        if (storedC7 != null) {
            registersOfCurrentContract.c7 = storedC7
        }
        pushArgumentsOnStack() ?: return@calcOnState CheckerCallResult.MSG_CONSTRUCTION_OVERFLOW
        switchDirectlyToMethodInContract(method)
        return@calcOnState CheckerCallResult.WAS_CALLED
    }

private fun TvmState.mockValueForRef(
    ref: UHeapRef,
    mock: (UConcreteHeapRef) -> UExpr<TvmInt257Sort>,
): UExpr<TvmInt257Sort> =
    with(ctx) {
        val concreteRefs = flattenReferenceIte(ref, extractAllocated = true, extractStatic = true)
        val first = mock(concreteRefs.first().second)
        concreteRefs.drop(1).fold(first) { acc, (guard, curRef) ->
            mkIte(
                guard,
                trueBranch = mock(curRef),
                falseBranch = acc,
            )
        }
    }

fun TvmState.mockHash(ref: UHeapRef): UExpr<TvmInt257Sort> = mockValueForRef(ref) { mockHash(it) }

fun TvmState.mockCellDepth(ref: UHeapRef): UExpr<TvmInt257Sort> = mockValueForRef(ref) { mockCellDepth(it) }

fun TvmState.mockSha256(ref: UHeapRef): UExpr<TvmInt257Sort> = mockValueForRef(ref) { mockSha256(it) }

fun TvmState.mockHash(ref: UConcreteHeapRef): UExpr<TvmInt257Sort> =
    refToHash[ref.address]?.let {
        with(ctx) { it.zeroExtendToSort(int257sort) }
    } ?: mockNonNegativeInt(TvmHash(ref)) { nonNegativeIntMock ->
        val possibleTypes = getPossibleTypes(ref).toList()
        val isCell = possibleTypes.all { it is TvmDataCellType } && possibleTypes.isNotEmpty()
        val concreteCellValue = if (isCell) extractFullCellIfItIsConcrete(ref) else null
        if (concreteCellValue != null) {
            ctx.mkTvmConstantHash(ref, concreteCellValue).also { hash ->
                refToHash = refToHash.put(ref.address, hash)
            }
        } else {
            ctx.mkTvmHash(ref, nonNegativeIntMock).also { hash ->
                refToHash = refToHash.put(ref.address, hash)
            }
        }
    }

fun TvmState.mockCellDepth(ref: UConcreteHeapRef): UExpr<TvmInt257Sort> =
    refToDepth[ref.address] ?: mockNonNegativeInt(TvmDepth(ref)).also {
        refToDepth = refToDepth.put(ref.address, it)
    }

fun TvmState.mockSha256(ref: UConcreteHeapRef): UExpr<TvmInt257Sort> =
    refToSha256[ref.address] ?: mockNonNegativeInt(TvmSha256(ref)).also {
        refToSha256 = refToSha256.put(ref.address, it)
    }

private fun TvmState.mockNonNegativeInt(
    literal: TvmTrackedLiteral,
    onInnerPart: (UMockSymbol<UBvSort>) -> UExpr<UBvSort> = { it },
): UExpr<TvmInt257Sort> =
    with(ctx) {
        val unsignedPart =
            onInnerPart(
                makeSymbolicPrimitive(ctx.mkBvSort((INT_BITS.toInt() - 1).toUInt()), literal) as UMockSymbol<UBvSort>,
            )
        return unsignedPart.zeroExtendToSort(int257sort)
    }

fun TvmState.generateSymbolicTime(literal: TvmTime): UExpr<TvmInt257Sort> =
    with(ctx) {
        makeSymbolicPrimitive(mkBvSort(TvmContext.BITS_FOR_UNIX_TIME), literal).zeroExtendToSort(int257sort)
    }

fun TvmState.applySoftConstraints() {
    val softConstraints = pathConstraints.tvmSoftConstraints

    // Before running the solver, check the models for satisfying soft constraints
    val trueModels =
        models.filter { model ->
            softConstraints.all { model.eval(it).isTrue }
        }

    if (trueModels.isNotEmpty()) {
        models = trueModels
        return
    }

    // the models satisfy the path constraints, so only the slice related to the soft constraints is solved
    val solverResult =
        pathConstraints.checkSliced(
            ctx,
            tvmModels.firstOrNull(),
            newConstraints = emptyList(),
            seeds = softConstraints,
        ) { query, toQuery ->
            ctx.solver<TvmType>().checkWithSoftConstraints(query, softConstraints.map(toQuery))
        }
    when (solverResult) {
        is USatResult -> {
            models = listOf(solverResult.model)
        }

        is UUnsatResult -> {
            if (!ctx.tctx().tvmOptions.quietMode) {
                error("Unexpected $solverResult for the state $this supposed to be sat")
            }
        }

        is UUnknownResult -> {
            // This state is supposed to be sat without soft constraints, so we just keep old models
        }
    }
}
