package org.usvm.machine.types

import io.ksmt.expr.KBitVecValue
import io.ksmt.expr.KInterpretedValue
import io.ksmt.sort.KBvSort
import io.ksmt.utils.uncheckedCast
import kotlinx.collections.immutable.persistentListOf
import org.ton.Endian
import org.ton.TlbAddressByRef
import org.ton.TlbBitArrayByRef
import org.ton.TlbCoinsLabel
import org.ton.TlbCompositeLabel
import org.ton.TlbIntegerLabel
import org.ton.TlbIntegerLabelOfConcreteSize
import org.ton.TlbIntegerLabelOfSymbolicSize
import org.ton.TlbLabel
import org.ton.TlbStructure
import org.ton.TvmParameterInfo
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.readField
import org.usvm.api.writeField
import org.usvm.isAllocated
import org.usvm.isTrue
import org.usvm.logger
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmContext.Companion.sliceCellField
import org.usvm.machine.TvmContext.TvmCellDataSort
import org.usvm.machine.TvmSizeSort
import org.usvm.machine.TvmStepScopeManager
import org.usvm.machine.TvmStepScopeManager.ActionOnCondition
import org.usvm.machine.intValue
import org.usvm.machine.splitHeadTail
import org.usvm.machine.state.MemoryAccessInformation
import org.usvm.machine.state.TvmState
import org.usvm.machine.state.TvmStructuralError
import org.usvm.machine.state.allocSliceFromData
import org.usvm.machine.state.lastStmt
import org.usvm.machine.state.setExit
import org.usvm.machine.state.slicePreloadIntWithoutChecks
import org.usvm.machine.types.memory.ConcreteSizeBlockField
import org.usvm.machine.types.memory.SliceRefField
import org.usvm.machine.types.memory.SymbolicSizeBlockField
import org.usvm.machine.types.memory.stack.BadSizeContext
import org.usvm.machine.types.memory.stack.ConstTlbStackFrame
import org.usvm.machine.types.memory.stack.LimitedLoadData
import org.usvm.machine.types.memory.stack.TlbStack
import org.usvm.mkSizeAddExpr
import org.usvm.mkSizeSubExpr
import org.usvm.sizeSort
import org.usvm.utils.flattenReferenceIte

sealed interface MakeSliceTypeLoadOutcome {
    val doWhenForked: (TvmState) -> Unit
}

private data class NewTlbStack(
    val stack: TlbStack,
    override val doWhenForked: (TvmState) -> Unit,
) : MakeSliceTypeLoadOutcome

private data class Error(
    val error: TvmStructuralError,
    override val doWhenForked: (TvmState) -> Unit,
) : MakeSliceTypeLoadOutcome

private data class NoTlbStack(
    override val doWhenForked: (TvmState) -> Unit,
) : MakeSliceTypeLoadOutcome

private fun <T> MutableMap<T, UBoolExpr>.addGuardedOutcome(
    key: T,
    guard: UBoolExpr,
) = with(guard.ctx) {
    val oldGuard = this@addGuardedOutcome[key] ?: falseExpr
    this@addGuardedOutcome[key] = mkOr(oldGuard, guard, flat = false)
}

private fun <ReadResult> MutableMap<
    MakeSliceTypeLoadOutcome,
    MutableMap<ReadResult?, UBoolExpr>,
>.addGuardedTypeloadOutcome(
    typeLoadOutcome: MakeSliceTypeLoadOutcome,
    readValue: ReadResult?,
    guard: UBoolExpr,
) {
    val innerMap = getOrPut(typeLoadOutcome) { hashMapOf() }
    innerMap.addGuardedOutcome(readValue, guard)
}

private fun TlbStack.Error.ignore(
    ctx: TvmContext,
    cellRef: UConcreteHeapRef,
): Boolean =
    !ctx.tvmOptions.turnOnTLBParsingChecks ||
        fromMutableTlb ||
        (cellRef.isAllocated && !ctx.tvmOptions.tlbOptions.performTlbChecksOnAllocatedCells)

/**
 * @param newSlice contains the data left after the loading of [type] from [oldSlice]
 */
fun <ReadResult> TvmStepScopeManager.makeSliceTypeLoad(
    oldSlice: UHeapRef,
    type: TvmCellDataTypeRead<ReadResult>,
    newSlice: UConcreteHeapRef,
    badCellSizeIsExceptional: Boolean,
    noRegister: Boolean = false,
    onBadCellSize: (TvmState, BadSizeContext) -> Unit,
    restActions: TvmStepScopeManager.(ReadResult?) -> Unit,
) = with(ctx) {
    val conditionsForFork = mutableListOf<Triple<UBoolExpr, MakeSliceTypeLoadOutcome, ReadResult?>>()

    val outcomes = hashMapOf<MakeSliceTypeLoadOutcome, MutableMap<ReadResult?, UBoolExpr>>()
    val offset =
        calcOnState {
            fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, oldSlice)
        }
    val loadList =
        calcOnState {
            dataCellLoadedTypeInfo.loadData(this, offset, type, oldSlice, noRegister)
        }

    var died = false

    loadList.forEach { load ->
        val tlbStack =
            calcOnState {
                dataCellInfoStorage.sliceMapper.getTlbStack(load.sliceRef)
            } ?: run {
                outcomes.addGuardedTypeloadOutcome(NoTlbStack(doWhenForked = {}), null, load.guard)
                return@forEach
            }

        val stepResult: List<TlbStack.GuardedResult<ReadResult>> =
            tlbStack.step(
                this@makeSliceTypeLoad,
                LimitedLoadData.fromLoadData(load),
                badCellSizeIsExceptional,
                onBadCellSize,
            )
                ?: run {
                    died = true
                    return@forEach
                }

        stepResult
            .flatMap { (guard, stepResult, oldValue, doWhenForked) ->
                if (load.type is TvmCellDataIntegerRead &&
                    stepResult is TlbStack.Error &&
                    stepResult.ignore(ctx, load.cellRef)
                ) {
                    retryWithBitvectorRead(
                        load.type,
                        load,
                        tlbStack,
                        stepResult,
                        this@makeSliceTypeLoad,
                        badCellSizeIsExceptional,
                        onBadCellSize,
                    ) ?: run {
                        died = true
                        return@forEach
                    }
                } else {
                    listOf(TlbStack.GuardedResult(guard, stepResult, oldValue, doWhenForked))
                }
            }.forEach { (guard, stepResult, value, doWhenForked) ->
                when (stepResult) {
                    is TlbStack.Error -> {
                        val outcome =
                            if (!stepResult.ignore(ctx, load.cellRef)) {
                                Error(stepResult.error, doWhenForked)
                            } else {
                                NoTlbStack(doWhenForked)
                            }
                        outcomes.addGuardedTypeloadOutcome(outcome, value, guard and load.guard)
                    }

                    is TlbStack.NewStack -> {
                        val outcome = NewTlbStack(stepResult.stack, doWhenForked)
                        outcomes.addGuardedTypeloadOutcome(outcome, value, guard and load.guard)
                    }
                }
            }
    }

    if (died) {
        return@with
    }

    outcomes.entries.forEach { (outcome, readValueToGuardMap) ->
        val outcomeAndNoValueGuard = readValueToGuardMap[null] ?: falseExpr
        conditionsForFork.add(Triple(outcomeAndNoValueGuard, outcome, null))

        readValueToGuardMap.remove(null)
        if (readValueToGuardMap.isEmpty()) {
            return@forEach
        }

        val readValueToGuardList = readValueToGuardMap.entries.toList()
        val result =
            readValueToGuardList
                .subList(1, readValueToGuardList.size)
                .fold(readValueToGuardList.first().key!!) { acc, (value, guard) ->
                    mkIte(
                        ctx,
                        guard,
                        trueBranch = value!!,
                        falseBranch = acc,
                    )
                }

        val guard = readValueToGuardList.fold(falseExpr as UBoolExpr) { acc, (_, guard) -> acc or guard }

        conditionsForFork.add(Triple(guard, outcome, result))
    }

    doWithConditions(
        givenConditionsWithActions =
            conditionsForFork.map { (guard, outcome, value) ->
                val action = processMakeSliceTypeLoadOutcome(newSlice, outcome)
                ActionOnCondition(
                    action = action,
                    condition = guard,
                    caseIsExceptional = outcome is Error,
                    paramForDoForAllBlock = value,
                )
            },
        doForAllBlock = { param ->
            if (ctx.tvmOptions.collectTlbMemoryStats) {
                calcOnState {
                    val memoryAccessInformation =
                        MemoryAccessInformation(
                            lastStmt,
                            pseudologicalTime,
                            type,
                        )
                    if (param == null) {
                        debugInfo.tlbMemoryMisses = debugInfo.tlbMemoryMisses.add(memoryAccessInformation)
                    } else {
                        debugInfo.tlbMemoryHits = debugInfo.tlbMemoryHits.add(memoryAccessInformation)
                    }
                }
            }
            // we execute [restActions] only on states that haven't terminated yet
            restActions(param)
        },
    )
}

private fun <ReadResult> retryWithBitvectorRead(
    type: TvmCellDataIntegerRead,
    load: TvmDataCellLoadedTypeInfo.LoadData<ReadResult>,
    tlbStack: TlbStack,
    stepResult: TlbStack.Error,
    scope: TvmStepScopeManager,
    badCellSizeIsExceptional: Boolean,
    onBadCellSize: (TvmState, BadSizeContext) -> Unit,
): List<TlbStack.GuardedResult<ReadResult>>? {
    val bitArrayReadType = TvmCellDataBitArrayRead(type.sizeBits)
    val updatedLoad =
        TvmDataCellLoadedTypeInfo.LoadData(
            load.guard,
            load.cellRef,
            bitArrayReadType,
            load.offset,
            load.sliceRef,
        )
    val updatedLimitLoadData = LimitedLoadData.fromLoadData(updatedLoad)
    val newResult =
        tlbStack.step(scope, updatedLimitLoadData, badCellSizeIsExceptional, onBadCellSize)
            ?: return null
    return newResult
        .map {
            val (guard, newStepResult, value, doWhenForked) = it
            val stepResultOrOldError =
                if (newStepResult is TlbStack.Error) {
                    stepResult
                } else {
                    newStepResult
                }
            val expr =
                value?.expr ?: return@map TlbStack.GuardedResult(guard, stepResultOrOldError, null, doWhenForked)
            val result =
                scope.slicePreloadIntWithoutChecks(
                    expr,
                    type.sizeBits,
                    type.isSigned,
                ) ?: return null
            // the `uncheckedCast` solution is fragile and will cause errors as more types will be used
            // todo add runtime checks (additional fields must be added)
            TlbStack.GuardedResult(
                guard,
                newStepResult,
                UExprReadResult(result).uncheckedCast<Any, ReadResult>(),
                doWhenForked,
            )
        }
}

private fun processMakeSliceTypeLoadOutcome(
    newSlice: UConcreteHeapRef,
    outcome: MakeSliceTypeLoadOutcome,
): TvmState.() -> Unit =
    when (outcome) {
        is NoTlbStack -> {
            { outcome.doWhenForked(this) }
        }

        is Error -> {
            {
                outcome.doWhenForked(this)
                setExit(outcome.error)
            }
        }

        is NewTlbStack -> {
            {
                outcome.doWhenForked(this)
                dataCellInfoStorage.sliceMapper.mapSliceToTlbStack(newSlice, outcome.stack)
            }
        }
    }

fun TvmStepScopeManager.assertEndOfCell(slice: UHeapRef): Unit? {
    val turnOnTLBParsingChecks = ctx.tvmOptions.turnOnTLBParsingChecks
    if (!turnOnTLBParsingChecks) {
        return Unit
    }
    return calcOnState {
        with(ctx) {
            val cellAddress = memory.readField(slice, TvmContext.sliceCellField, addressSort)
            val offset = fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this@calcOnState, slice)
            val refNumber = memory.readField(slice, TvmContext.sliceRefPosField, sizeSort)
            val actions = dataCellLoadedTypeInfo.makeEndOfCell(cellAddress, offset, refNumber)
            actions.forEach {
                val noConflictCond =
                    if (it.cellRef.isAllocated) {
                        trueExpr
                    } else {
                        dataCellInfoStorage.getNoUnexpectedEndOfReadingCondition(this@calcOnState, it)
                    }
                fork(
                    noConflictCond,
                    falseStateIsExceptional = true,
                    blockOnFalseState = {
                        setExit(TvmStructuralError(TvmUnexpectedEndOfReading, phase))
                    },
                ) ?: return@calcOnState null
            }
        }
    }
}

fun TvmStepScopeManager.makeSliceRefLoad(
    oldSlice: UHeapRef,
    newSlice: UConcreteHeapRef,
    restActions: TvmStepScopeManager.() -> Unit,
) {
    val turnOnTLBParsingChecks = ctx.tvmOptions.turnOnTLBParsingChecks
    if (turnOnTLBParsingChecks) {
        calcOnState {
            with(ctx) {
                val cellAddress = memory.readField(oldSlice, TvmContext.sliceCellField, addressSort)
                val refNumber =
                    mkSizeAddExpr(memory.readField(oldSlice, TvmContext.sliceRefPosField, sizeSort), oneSizeExpr)
                val loadList = dataCellLoadedTypeInfo.loadRef(cellAddress, refNumber)
                loadList.forEach { load ->
                    val noConflictCond =
                        if (load.cellRef.isAllocated) {
                            trueExpr
                        } else {
                            dataCellInfoStorage.getNoUnexpectedLoadRefCondition(this@calcOnState, load)
                        }
                    fork(
                        noConflictCond,
                        falseStateIsExceptional = true,
                        blockOnFalseState = {
                            setExit(TvmStructuralError(TvmUnexpectedRefReading, phase))
                        },
                    ) ?: return@calcOnState null
                }
            }
        } ?: return
    }

    // One cell on a concrete address might both have and not have TL-B scheme for different constraints.
    // This is why absence of TL-B stack is a separate situation on which we have to fork.
    // This is why type of the key is [TlbStack?]
    val possibleTlbStacks = mutableMapOf<TlbStack?, UBoolExpr>()

    calcOnState {
        with(ctx) {
            val concreteSlices = flattenReferenceIte(oldSlice, extractAllocated = true)
            concreteSlices.forEach { (guard, slice) ->
                val stack = dataCellInfoStorage.sliceMapper.getTlbStack(slice)
                possibleTlbStacks.addGuardedOutcome(stack, guard)
            }
        }
    }

    doWithConditions(
        possibleTlbStacks.map { (stack, guard) ->
            ActionOnCondition(
                action = { stack?.let { dataCellInfoStorage.sliceMapper.mapSliceToTlbStack(newSlice, it) } },
                condition = guard,
                caseIsExceptional = false,
                paramForDoForAllBlock = Unit,
            )
        },
        doForAllBlock = {
            restActions()
        },
    )
}

private fun joinGuardMaps(
    lhs: Map<UConcreteHeapRef, UBoolExpr>,
    rhs: Map<UConcreteHeapRef, UBoolExpr>,
): Map<UConcreteHeapRef, UBoolExpr> {
    val result = mutableMapOf<UConcreteHeapRef, UBoolExpr>()
    for ((key, value) in lhs) {
        result.addGuardedOutcome(key, value)
    }
    for ((key, value) in rhs) {
        result.addGuardedOutcome(key, value)
    }
    return result
}

fun TvmContext.mkIteFromList(values: List<Pair<UConcreteHeapRef, UBoolExpr>>): UHeapRef {
    val single = values.singleOrNull()
    if (single != null) {
        return single.first
    }
    val (head, tail) =
        values.splitHeadTail()
            ?: error("Empty values parameter")
    val rightIte = mkIteFromList(tail)
    return mkIte(head.second, head.first, rightIte)
}

fun TvmStepScopeManager.makeCellToSlice(
    cellAddress: UHeapRef,
    sliceAddress: UConcreteHeapRef,
    restActions: TvmStepScopeManager.() -> Unit,
) {
    // One cell on a concrete address might both have and not have TL-B scheme for different constraints.
    // This is why absence of TL-B stack is a separate situation on which we have to fork.
    // This is why type of the key is [TlbStack?].
    // What's more, within each fork, we have to manually exclude the cells with incompatible TLb structure,
    // as it can cause a symbolic read, which would be in an ITE with an unsatisfiable conditiion, but still
    // breaks the invariants (such as that there are no input expressions of Address sort.
    val possibleLabels = mutableMapOf<TlbCompositeLabel?, Map<UConcreteHeapRef, UBoolExpr>>()

    calcOnState {
        val infoVariants = dataCellInfoStorage.getLabelForFreshSlice(cellAddress)
        infoVariants.forEach { (cellInfo, cellsToGuards) ->
            val label = (cellInfo as? TvmParameterInfo.DataCellInfo)?.dataCellStructure
            val oldValue = possibleLabels[label] ?: mapOf()
            possibleLabels[label] = joinGuardMaps(oldValue, cellsToGuards)
        }
    }

    doWithConditions(
        possibleLabels.map { (label, cellGuards) ->
            val ite = with(ctx) { mkIteFromList(cellGuards.toList()) }
            val condition = ctx.mkOr(cellGuards.values.toList())
            ActionOnCondition(
                action = {
                    label?.let {
                        dataCellInfoStorage.sliceMapper.allocateInitialSlice(
                            ctx,
                            sliceAddress,
                            label,
                        )
                    }

                    memory.writeField(sliceAddress, sliceCellField, ctx.addressSort, ite, ctx.trueExpr)
                },
                condition = condition,
                caseIsExceptional = false,
                paramForDoForAllBlock = Unit,
            )
        },
        doForAllBlock = {
            restActions()
        },
    )
}

fun TvmState.copyTlbToNewBuilder(
    oldBuilder: UConcreteHeapRef,
    newBuilder: UConcreteHeapRef,
) {
    val tlbBuilder =
        dataCellInfoStorage.mapper.getTlbBuilder(oldBuilder)
            ?: return
    dataCellInfoStorage.mapper.addTlbBuilder(newBuilder, tlbBuilder)
}

private fun TvmState.addTlbLabelToBuilder(
    oldBuilder: UConcreteHeapRef,
    newBuilder: UConcreteHeapRef,
    label: TlbLabel,
    initializeTlbField: (TvmState, UConcreteHeapRef, Int) -> Unit,
) {
    val oldTlbBuilder =
        dataCellInfoStorage.mapper.getTlbBuilder(oldBuilder)
            ?: return
    val newTlbBuilder = oldTlbBuilder.addTlbLabel(label, initializeTlbField)
    dataCellInfoStorage.mapper.addTlbBuilder(newBuilder, newTlbBuilder)
}

private fun TvmState.addTlbConstantToBuilder(
    oldBuilder: UConcreteHeapRef,
    newBuilder: UConcreteHeapRef,
    constant: String,
) {
    val oldTlbBuilder =
        dataCellInfoStorage.mapper.getTlbBuilder(oldBuilder)
            ?: return
    val newTlbBuilder = oldTlbBuilder.addConstant(constant)
    dataCellInfoStorage.mapper.addTlbBuilder(newBuilder, newTlbBuilder)
}

fun TvmState.storeIntTlbLabelToBuilder(
    oldBuilder: UConcreteHeapRef,
    newBuilder: UConcreteHeapRef,
    sizeBits: UExpr<TvmSizeSort>,
    value: UExpr<TvmContext.TvmInt257Sort>,
    isSigned: Boolean,
    endian: Endian,
) = with(ctx) {
    // special case for storing constants
    if (value is KBitVecValue && sizeBits is KInterpretedValue) {
        val constValue = (value as KBitVecValue<*>).stringValue.takeLast(sizeBits.intValue())
        addTlbConstantToBuilder(oldBuilder, newBuilder, constValue)
        return
    }

    if (sizeBits is KInterpretedValue) {
        val bitSizeConcrete = sizeBits.intValue()
        if (bitSizeConcrete == 0) {
            // nothing to store
            return
        }
        val valueShrinked = value.extractToSort(mkBvSort(bitSizeConcrete.toUInt()))

        val label = TlbIntegerLabelOfConcreteSize(bitSizeConcrete, isSigned = isSigned, endian = endian)

        addTlbLabelToBuilder(oldBuilder, newBuilder, label) { state, ref, structId ->
            val field = ConcreteSizeBlockField(bitSizeConcrete, structId, persistentListOf())
            state.memory.writeField(ref, field, field.getSort(this), valueShrinked, guard = trueExpr)
        }
    } else {
        val label =
            TlbIntegerLabelOfSymbolicSize(
                isSigned,
                endian,
                arity = 0,
            ) { _, _ -> TlbIntegerLabel.SizeExprBits(sizeBits) }
        val valueShrinked = value.extractToSort(mkBvSort(label.lengthUpperBound.toUInt()))

        addTlbLabelToBuilder(oldBuilder, newBuilder, label) { state, ref, structId ->
            val field = SymbolicSizeBlockField(label.lengthUpperBound, structId, persistentListOf())
            state.memory.writeField(ref, field, field.getSort(this), valueShrinked, guard = trueExpr)
        }
    }
}

fun TvmState.storeCoinTlbLabelToBuilder(
    oldBuilder: UConcreteHeapRef,
    newBuilder: UConcreteHeapRef,
    length: UExpr<KBvSort>,
    value: UExpr<TvmContext.TvmInt257Sort>,
) = with(ctx) {
    addTlbLabelToBuilder(oldBuilder, newBuilder, TlbCoinsLabel) { state, ref, structId ->
        val lengthStructure = TlbCoinsLabel.internalStructure as TlbStructure.KnownTypePrefix
        check(lengthStructure.typeLabel is TlbIntegerLabelOfConcreteSize)

        val valueStructure = lengthStructure.rest as TlbStructure.KnownTypePrefix
        check(valueStructure.typeLabel is TlbIntegerLabelOfSymbolicSize)

        val lengthField =
            ConcreteSizeBlockField(
                lengthStructure.typeLabel.concreteSize,
                lengthStructure.id,
                persistentListOf(structId),
            )
        val lengthSort = lengthField.getSort(this)
        check(lengthSort.sizeBits == length.sort.sizeBits)

        val valueField =
            SymbolicSizeBlockField(
                valueStructure.typeLabel.lengthUpperBound,
                valueStructure.id,
                persistentListOf(structId),
            )
        val valueSort = valueField.getSort(this)

        val valueShrinked = mkBvExtractExpr(high = valueSort.sizeBits.toInt() - 1, low = 0, value)

        state.memory.writeField(ref, lengthField, lengthSort, length, guard = trueExpr)
        state.memory.writeField(ref, valueField, valueSort, valueShrinked, guard = trueExpr)
    }
}

fun TvmStepScopeManager.storeSliceTlbLabelInBuilder(
    oldBuilder: UConcreteHeapRef,
    newBuilder: UConcreteHeapRef,
    slice: UHeapRef,
): Unit =
    with(ctx) {
        val cellRef = calcOnState { memory.readField(slice, TvmContext.sliceCellField, addressSort) }
        val dataPos = calcOnState { fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, slice) }
        val cellLength =
            calcOnState {
                fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, cellRef)
            }
        val sliceLength = mkSizeSubExpr(cellLength, dataPos)

        val isAddress = sliceIsAddress(slice, sliceLength, cellRef)

        if (!isAddress) {
            // Fully concrete slice (e.g. from STSLICECONST/PUSHSLICE): store it as a TL-B constant,
            // so that its fields can later be read with arbitrary loads instead of falling back to raw cell data.
            val constantBits =
                calcOnState {
                    val constantTail =
                        if (slice is UConcreteHeapRef && sliceLength is KBitVecValue) {
                            val frame =
                                dataCellInfoStorage.sliceMapper
                                    .getTlbStack(slice)
                                    ?.frames
                                    ?.singleOrNull()
                            val tail = (frame as? ConstTlbStackFrame)?.constantTailOrNull()
                            tail?.takeIf { it.length == sliceLength.intValue() }
                        } else {
                            null
                        }
                    constantTail ?: extractConstantSliceBits(cellRef, dataPos, cellLength)
                }
            if (constantBits != null) {
                calcOnState {
                    if (constantBits.isEmpty()) {
                        copyTlbToNewBuilder(oldBuilder, newBuilder)
                    } else {
                        addTlbConstantToBuilder(oldBuilder, newBuilder, constantBits)
                    }
                }
                return@with
            }
        }

        val (label, resultSliceRef) =
            if (isAddress) {
                // store TL-B address
                TlbAddressByRef(sliceLength) to slice
            } else {
                val newSlice = calcOnState { memory.allocConcrete(TvmSliceType) }
                doWithState {
                    memory.writeField(newSlice, TvmContext.sliceCellField, addressSort, cellRef, guard = trueExpr)
                    val refsInCell = fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, cellRef)
                    memory.writeField(newSlice, TvmContext.sliceRefPosField, sizeSort, refsInCell, guard = trueExpr)
                    fieldManagers.cellDataLengthFieldManager.writeSliceDataPos(memory, newSlice, dataPos)
                }

                TlbBitArrayByRef(sliceLength) to newSlice
            }

        calcOnState {
            addTlbLabelToBuilder(oldBuilder, newBuilder, label) { state, resultCellRef, structId ->
                val field = SliceRefField(structId, persistentListOf())
                state.memory.writeField(resultCellRef, field, field.getSort(ctx), resultSliceRef, guard = trueExpr)
            }
        }
    }

/**
 * @return the bits of an allocated cell in range [[dataPos], [cellLength]) if all of them are concrete, `null` otherwise.
 */
private fun TvmState.extractConstantSliceBits(
    cellRef: UHeapRef,
    dataPos: UExpr<TvmSizeSort>,
    cellLength: UExpr<TvmSizeSort>,
): String? {
    if (cellRef !is UConcreteHeapRef || !cellRef.isAllocated) {
        return null
    }
    if (dataPos !is KBitVecValue || cellLength !is KBitVecValue) {
        return null
    }
    val start = dataPos.intValue()
    val end = cellLength.intValue()
    if (start < 0 || end < start || end > TvmContext.MAX_DATA_LENGTH) {
        return null
    }
    val cellData =
        fieldManagers.cellDataFieldManager.readCellDataForBuilderOrAllocatedCell(this, cellRef) as? KBitVecValue
            ?: return null
    // cell data is stored left-aligned: the first data bit is the most significant one
    val bits = (cellData as KBitVecValue<*>).stringValue
    if (bits.length != TvmContext.CELL_DATA_BITS.toInt()) {
        return null
    }
    return bits.substring(start, end)
}

private fun TvmStepScopeManager.sliceIsAddress(
    slice: UHeapRef,
    length: UExpr<TvmSizeSort>,
    cell: UHeapRef,
): Boolean =
    with(ctx) {
        val leafRefs = flattenReferenceIte(slice, extractAllocated = true, extractStatic = true)

        if (leafRefs.all { calcOnState { dataCellInfoStorage.mapper.sliceIsAddress(it.second) } }) {
            return true
        }

        if (slice !is UConcreteHeapRef || cell !is UConcreteHeapRef) {
            return false
        }

        if (length !is KBitVecValue || length.intValue() != TvmContext.stdMsgAddrSize) {
            return false
        }

        val stack =
            calcOnState { dataCellInfoStorage.sliceMapper.getTlbStack(slice) }
                ?: return false

        val results =
            stack.step(
                scope = this@sliceIsAddress,
                loadData =
                    LimitedLoadData(
                        cell,
                        guard = trueExpr,
                        type =
                            TvmCellDataIntegerRead(
                                sizeBits = threeSizeExpr,
                                isSigned = false,
                                endian = Endian.BigEndian,
                            ),
                    ),
                badCellSizeIsExceptional = true,
                onBadCellSize = { _, _ -> error("Should not be reachable") },
            ) ?: error("Unexpected null in TlbStack.step")

        if (results.size != 1) {
            return false
        }

        val result = results.single()

        if (!result.guard.isTrue) {
            return false
        }

        calcOnState {
            result.doWhenForked(this)
        }

        // check that start is "100"
        return result.value?.expr?.let { (it eq fourSizeExpr.unsignedExtendToInteger()).isTrue } == true
    }

fun TvmStepScopeManager.storeCellDataTlbLabelInBuilder(
    oldBuilder: UConcreteHeapRef,
    newBuilder: UConcreteHeapRef,
    value: UExpr<TvmCellDataSort>,
    sizeBits: UExpr<TvmSizeSort>,
) {
    if (value is KBitVecValue && sizeBits is KInterpretedValue) {
        val constValue = (value as KBitVecValue<*>).stringValue.takeLast(sizeBits.intValue())
        calcOnState {
            addTlbConstantToBuilder(oldBuilder, newBuilder, constValue)
        }
    } else {
        val newSlice = allocSliceFromData(value, sizeBits)
        storeSliceTlbLabelInBuilder(oldBuilder, newBuilder, newSlice)
    }
}

fun TvmState.appendTlbBuilder(
    oldBuilder: UConcreteHeapRef,
    appendedBuilder: UConcreteHeapRef,
    newBuilder: UConcreteHeapRef,
) {
    val oldTlbBuilder =
        dataCellInfoStorage.mapper.getTlbBuilder(oldBuilder)
            ?: return
    val appendedTlbBuilder =
        dataCellInfoStorage.mapper.getTlbBuilder(appendedBuilder)
            ?: return logger.debug {
                "No TL-B structure for appended builder $appendedBuilder: TL-B of builder $newBuilder is lost"
            }
    dataCellInfoStorage.mapper.addTlbBuilder(newBuilder, oldTlbBuilder.append(appendedTlbBuilder))
}
