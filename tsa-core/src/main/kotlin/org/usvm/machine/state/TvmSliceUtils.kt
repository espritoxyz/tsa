package org.usvm.machine.state

import io.ksmt.expr.KBitVecCustomValue
import io.ksmt.expr.KBitVecValue
import io.ksmt.expr.KExpr
import io.ksmt.expr.KInterpretedValue
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KBvSort
import io.ksmt.utils.uncheckedCast
import org.ton.Endian
import org.ton.bytecode.TvmCell
import org.ton.bytecode.toCell
import org.ton.cell.Cell
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.USort
import org.usvm.api.makeSymbolicPrimitive
import org.usvm.api.readField
import org.usvm.api.writeField
import org.usvm.isAllocated
import org.usvm.isFalse
import org.usvm.isStatic
import org.usvm.logger
import org.usvm.machine.SizeExpr
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmContext.Companion.ADDRESS_BITS
import org.usvm.machine.TvmContext.Companion.ADDRESS_TAG_BITS
import org.usvm.machine.TvmContext.Companion.ADDRESS_TAG_LENGTH
import org.usvm.machine.TvmContext.Companion.CELL_DATA_BITS
import org.usvm.machine.TvmContext.Companion.EXTERN_ADDRESS_TAG
import org.usvm.machine.TvmContext.Companion.GRAMS_LENGTH_BITS
import org.usvm.machine.TvmContext.Companion.MAX_DATA_LENGTH
import org.usvm.machine.TvmContext.Companion.NONE_ADDRESS_TAG
import org.usvm.machine.TvmContext.Companion.STD_ADDRESS_TAG
import org.usvm.machine.TvmContext.Companion.STD_WORKCHAIN_BITS
import org.usvm.machine.TvmContext.Companion.VAR_ADDRESS_TAG
import org.usvm.machine.TvmContext.Companion.sliceCellField
import org.usvm.machine.TvmContext.Companion.sliceRefPosField
import org.usvm.machine.TvmContext.TvmCellDataSort
import org.usvm.machine.TvmContext.TvmInt257Sort
import org.usvm.machine.TvmSizeSort
import org.usvm.machine.TvmStepScopeManager
import org.usvm.machine.intValue
import org.usvm.machine.types.CellRef
import org.usvm.machine.types.SliceRef
import org.usvm.machine.types.TlbStructureBuilder
import org.usvm.machine.types.TvmBuilderType
import org.usvm.machine.types.TvmCellDataBitArrayRead
import org.usvm.machine.types.TvmCellDataCoinsRead
import org.usvm.machine.types.TvmCellDataIntegerRead
import org.usvm.machine.types.TvmCellDataMsgAddrRead
import org.usvm.machine.types.TvmDataCellType
import org.usvm.machine.types.TvmSliceType
import org.usvm.machine.types.TvmType
import org.usvm.machine.types.asCellRef
import org.usvm.machine.types.asSliceRef
import org.usvm.machine.types.makeSliceRefLoad
import org.usvm.machine.types.makeSliceTypeLoad
import org.usvm.machine.types.memory.stack.StackFrameOfUnknown
import org.usvm.machine.types.storeCellDataTlbLabelInBuilder
import org.usvm.machine.types.storeCoinTlbLabelToBuilder
import org.usvm.machine.types.storeIntTlbLabelToBuilder
import org.usvm.machine.types.storeSliceTlbLabelInBuilder
import org.usvm.memory.GuardedExpr
import org.usvm.memory.UWritableMemory
import org.usvm.mkSizeAddExpr
import org.usvm.mkSizeExpr
import org.usvm.mkSizeGeExpr
import org.usvm.mkSizeLeExpr
import org.usvm.mkSizeSubExpr
import org.usvm.model.UModelBase
import org.usvm.sizeSort
import org.usvm.utils.flattenReferenceIteSpecialized
import org.usvm.utils.intValueOrNull

private fun TvmContext.mkIteFromVariants(variants: List<Pair<UBoolExpr, UConcreteHeapRef>>): GuardedExpr<UHeapRef?> {
    if (variants.isEmpty()) {
        return GuardedExpr(null, falseExpr)
    }

    val guard =
        variants.fold(falseExpr as UBoolExpr) { acc, (guard, _) ->
            acc or guard
        }

    val value =
        variants.drop(1).fold(variants.first().second as UHeapRef) { acc, (guard, ref) ->
            mkIte(
                guard,
                trueBranch = ref,
                falseBranch = acc,
            )
        }

    return GuardedExpr(value, guard)
}

/**
 * This is function is used to set cellUnderflow error and to set its type
 * (StructuralError, SymbolicStructuralError, RealError or Unknown).
 */
private fun TvmContext.processCellUnderflowCheck(
    cellRef: UHeapRef,
    getSize: (UHeapRef) -> UExpr<TvmSizeSort>,
    scope: TvmStepScopeManager,
    minSize: UExpr<TvmSizeSort>? = null,
    maxSize: UExpr<TvmSizeSort>? = null,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? {
    // don't bother with concrete and symbolic cases if so
    if (!scope.allowFailuresOnCurrentStep || quietBlock != null) {
        val size = getSize(cellRef)

        val noUnderflowExpr =
            scope.calcOnState {
                val min = minSize?.let { mkSizeGeExpr(size, minSize) } ?: trueExpr
                val max = maxSize?.let { mkSizeLeExpr(size, maxSize) } ?: trueExpr
                min and max
            }

        return scope.fork(
            noUnderflowExpr,
            falseStateIsExceptional = quietBlock == null,
            blockOnFalseState = {
                quietBlock?.invoke(this)
                    ?: throwUnknownCellUnderflowError(this)
            },
        )
    }

    val refs = flattenReferenceIteSpecialized(cellRef, extractAllocated = true, extractStatic = true)
    val allocated = mkIteFromVariants(refs.filter { it.second.isAllocated })
    val static = mkIteFromVariants(refs.filter { it.second.isStatic })

    // cases for input and allocated cells are different

    // case of allocated
    if (allocated.expr != null) {
        val allocatedNoOverflow =
            scope.calcOnState {
                val size = getSize(allocated.expr!!)
                val min = minSize?.let { mkSizeGeExpr(size, minSize) } ?: trueExpr
                val max = maxSize?.let { mkSizeLeExpr(size, maxSize) } ?: trueExpr
                min and max
            }

        // Case of allocated cell: cellUnderflow is always a real error.
        scope.fork(
            allocated.guard implies allocatedNoOverflow,
            falseStateIsExceptional = true,
            blockOnFalseState = {
                throwRealCellUnderflowError(this)
            },
        ) ?: return null
    }

    // case of input
    if (static.expr != null) {
        val staticNoOverflow =
            scope.calcOnState {
                val size = getSize(static.expr!!)
                val min = minSize?.let { mkSizeGeExpr(size, minSize) } ?: trueExpr
                val max = maxSize?.let { mkSizeLeExpr(size, maxSize) } ?: trueExpr
                min and max
            }

        var symbolicThrow = throwStructuralCellUnderflowError

        // Here cellUnderflow can be either structural, real or unknown.
        // It is structural error if state without cellUnderflow is possible.
        // It is real error if state without cellUnderflow is UNSAT.
        // If solver returned UNKNOWN, the type of cellUnderflow is unknown.

        return scope.forkWithCheckerStatusKnowledge(
            static.guard implies staticNoOverflow,
            blockOnUnknownTrueState = { symbolicThrow = throwUnknownCellUnderflowError },
            blockOnUnsatTrueState = { symbolicThrow = throwRealCellUnderflowError },
            blockOnFalseState = {
                symbolicThrow(this)
            },
        )
    }

    return Unit
}

fun TvmContext.checkCellDataUnderflow(
    scope: TvmStepScopeManager,
    cellRef: UHeapRef,
    minSize: UExpr<TvmSizeSort>? = null,
    maxSize: UExpr<TvmSizeSort>? = null,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? {
    val getCellSize = { ref: UHeapRef ->
        scope.calcOnState {
            fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, ref)
        }
    }
    return processCellUnderflowCheck(cellRef, getCellSize, scope, minSize, maxSize, quietBlock)
}

fun TvmContext.checkCellRefsUnderflow(
    scope: TvmStepScopeManager,
    cellRef: UHeapRef,
    minSize: UExpr<TvmSizeSort>? = null,
    maxSize: UExpr<TvmSizeSort>? = null,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? {
    val getCellSize = { ref: UHeapRef ->
        scope.calcOnState {
            fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, ref)
        }
    }
    return processCellUnderflowCheck(cellRef, getCellSize, scope, minSize, maxSize, quietBlock)
}

fun checkCellOverflow(
    noOverflowExpr: UBoolExpr,
    scope: TvmStepScopeManager,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? =
    scope.fork(
        noOverflowExpr,
        falseStateIsExceptional = (quietBlock == null),
        blockOnFalseState = {
            quietBlock?.invoke(this)
                ?: ctx.throwCellOverflowError(this)
        },
    )

fun checkCellUnderflow(
    noOverflowExpr: UBoolExpr,
    scope: TvmStepScopeManager,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? =
    scope.fork(
        noOverflowExpr,
        falseStateIsExceptional = (quietBlock == null),
        blockOnFalseState = {
            quietBlock?.invoke(this)
                ?: ctx.throwRealCellUnderflowError(this)
        },
    )

fun setBuilderLengthOrThrowCellOverflow(
    scope: TvmStepScopeManager,
    oldBuilder: UHeapRef,
    newBuilder: UConcreteHeapRef,
    writeSizeBits: UExpr<TvmSizeSort>,
    writeSizeBitsUpperBound: Int?,
    doNotUpdateLength: Boolean = false,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? =
    with(scope.ctx) {
        val oldBuilderUpperBound =
            scope.calcOnState {
                fieldManagers.cellDataLengthFieldManager.getUpperBound(this@with, oldBuilder)
            }

        val newUpperBound =
            if (oldBuilderUpperBound != null && writeSizeBitsUpperBound != null) {
                (oldBuilderUpperBound + writeSizeBitsUpperBound).takeIf { it <= MAX_DATA_LENGTH }
            } else {
                null
            }

        val newLength =
            scope.calcOnState {
                mkBvAddExpr(
                    fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, oldBuilder),
                    writeSizeBits,
                )
            }

        if (newUpperBound == null) {
            checkCellOverflow(
                mkBvSignedLessOrEqualExpr(newLength, mkSizeExpr(MAX_DATA_LENGTH)),
                scope,
                quietBlock,
            ) ?: return@with null
        }

        if (!doNotUpdateLength) {
            scope.calcOnState {
                fieldManagers.cellDataLengthFieldManager.writeCellDataLength(this, newBuilder, newLength, newUpperBound)
            }
        }

        return Unit
    }

fun TvmStepScopeManager.preloadDataBitsFromCellWithoutChecks(
    cell: UHeapRef,
    offset: UExpr<TvmSizeSort>,
    sizeBits: UExpr<TvmSizeSort>,
    givenCellData: UExpr<TvmCellDataSort>? = null,
): UExpr<TvmCellDataSort>? {
    val cellDataFieldManager =
        calcOnState {
            fieldManagers.cellDataFieldManager
        }
    val cellData =
        givenCellData ?: let {
            cellDataFieldManager.readCellData(this@preloadDataBitsFromCellWithoutChecks, cell)
                ?: return null
        }

    return calcOnState {
        with(ctx) {
            val endOffset = mkSizeAddExpr(offset, sizeBits)
            val offsetDataPos = mkSizeSubExpr(maxDataLengthSizeExpr, endOffset)
            mkBvLogicalShiftRightExpr(cellData, offsetDataPos.zeroExtendToSort(cellDataSort))
        }
    }
}

fun TvmStepScopeManager.preloadDataBitsFromCellWithoutChecks(
    cell: UHeapRef,
    offset: UExpr<TvmSizeSort>,
    sizeBits: Int,
): UExpr<KBvSort>? =
    with(ctx) {
        val shiftedData =
            preloadDataBitsFromCellWithoutChecks(cell, offset, mkSizeExpr(sizeBits))
                ?: return@with null
        return@with mkBvExtractExpr(high = sizeBits - 1, low = 0, shiftedData)
    }

fun TvmStepScopeManager.slicePreloadDataBitsWithoutChecks(
    slice: UHeapRef,
    sizeBits: Int,
): UExpr<KBvSort>? {
    val cell =
        calcOnState {
            with(ctx) {
                memory.readField(slice, sliceCellField, addressSort)
            }
        }
    val dataPosition =
        calcOnState {
            fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, slice)
        }
    return preloadDataBitsFromCellWithoutChecks(cell, dataPosition, sizeBits)
}

fun TvmStepScopeManager.slicePreloadDataBitsWithoutChecks(
    slice: UHeapRef,
    sizeBits: UExpr<TvmSizeSort>,
): UExpr<TvmCellDataSort>? {
    val cell =
        calcOnState {
            with(ctx) {
                memory.readField(slice, sliceCellField, addressSort)
            }
        }
    val dataPosition =
        calcOnState {
            fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, slice)
        }
    return preloadDataBitsFromCellWithoutChecks(cell, dataPosition, sizeBits)
}

private fun TvmState.tryLoadTlbTail(slice: UHeapRef): UExpr<TvmCellDataSort>? =
    with(ctx) {
        if (slice !is UConcreteHeapRef) {
            return null
        }
        val stack =
            dataCellInfoStorage.sliceMapper.getTlbStack(slice)
                ?: return null

        if (stack.frames.size != 1) {
            return null
        }

        val lastFrame = stack.frames.single()
        if (lastFrame !is StackFrameOfUnknown) {
            return null
        }

        val cell =
            memory.readField(slice, sliceCellField, addressSort) as? UConcreteHeapRef
                ?: return null

        return lastFrame.loadAndFixate(this@tryLoadTlbTail, cell)
    }

/**
 * @return bv 1023 with undefined high-order bits
 */
fun TvmStepScopeManager.slicePreloadDataBits(
    slice: UHeapRef,
    sizeBits: UExpr<TvmSizeSort>,
    quietBlock: (TvmState.() -> Unit)? = null,
): UExpr<TvmCellDataSort>? =
    calcOnState {
        val state = this
        with(ctx) {
            val cell = memory.readField(slice, sliceCellField, addressSort)

            val dataPosition = fieldManagers.cellDataLengthFieldManager.readSliceDataPos(state, slice)
            val readingEnd = mkBvAddExpr(dataPosition, sizeBits)

            checkCellDataUnderflow(this@slicePreloadDataBits, cell, minSize = readingEnd, quietBlock = quietBlock)
                ?: return@calcOnState null

            val tlbData =
                calcOnState {
                    tryLoadTlbTail(slice)
                }

            if (tlbData != null) {
                preloadDataBitsFromCellWithoutChecks(cell, offset = zeroSizeExpr, sizeBits, givenCellData = tlbData)
            } else {
                preloadDataBitsFromCellWithoutChecks(cell, dataPosition, sizeBits)
            }
        }
    }

fun TvmStepScopeManager.slicePreloadDataBits(
    slice: UHeapRef,
    bits: Int,
    quietBlock: (TvmState.() -> Unit)? = null,
): UExpr<UBvSort>? =
    with(ctx) {
        val data =
            slicePreloadDataBits(slice, mkSizeExpr(bits), quietBlock)
                ?: return@with null

        mkBvExtractExpr(high = bits - 1, low = 0, data)
    }

fun TvmContext.extractIntFromShiftedData(
    shiftedData: UExpr<TvmCellDataSort>,
    sizeBits: UExpr<TvmSizeSort>,
    isSigned: Boolean,
): UExpr<TvmInt257Sort> {
    val extractedBits = shiftedData.extractToInt257Sort()
    val trashBits = mkBvSubExpr(intBitsSizeExpr, sizeBits).zeroExtendToSort(int257sort)
    val shiftedBits = mkBvShiftLeftExpr(extractedBits, trashBits)

    return if (!isSigned) {
        mkBvLogicalShiftRightExpr(shiftedBits, trashBits)
    } else {
        mkBvArithShiftRightExpr(shiftedBits, trashBits)
    }
}

/**
 * 0 <= bits <= 257
 */
fun TvmStepScopeManager.slicePreloadInt(
    slice: UHeapRef,
    sizeBits: UExpr<TvmSizeSort>,
    isSigned: Boolean,
    quietBlock: (TvmState.() -> Unit)? = null,
): UExpr<TvmInt257Sort>? {
    val shiftedData =
        calcOnState { with(ctx) { slicePreloadDataBits(slice, sizeBits.extractToSizeSort(), quietBlock) } }
            ?: return null

    return calcOnState {
        with(ctx) {
            extractIntFromShiftedData(shiftedData, sizeBits, isSigned)
        }
    }
}

/**
 * 0 <= bits <= 257
 */
fun TvmStepScopeManager.slicePreloadIntWithoutChecks(
    slice: UHeapRef,
    sizeBits: UExpr<TvmSizeSort>,
    isSigned: Boolean,
): UExpr<TvmInt257Sort>? {
    val shiftedData =
        calcOnState { with(ctx) { slicePreloadDataBitsWithoutChecks(slice, sizeBits.extractToSizeSort()) } }
            ?: return null

    return calcOnState {
        with(ctx) {
            extractIntFromShiftedData(shiftedData, sizeBits, isSigned)
        }
    }
}

private fun TvmStepScopeManager.slicePreloadInternalAddrLengthConstraint(
    slice: UHeapRef,
): Pair<UBoolExpr, UExpr<TvmSizeSort>>? =
    with(ctx) {
        // addr_var$11 anycast:(Maybe Anycast) addr_len:(## 9) workchain_id:int32
        // addr_std$10 anycast:(Maybe Anycast) workchain_id:int8 ...
        val prefixLen = 44
        val data =
            slicePreloadDataBitsWithoutChecks(slice, sizeBits = prefixLen)
                ?: return@with null

        // addr_std$10
        // addr_var$11
        val tag = mkBvExtractExpr(high = prefixLen - 1, low = prefixLen - 2, data)

        // anycast:(Maybe Anycast)
        // since TVM 10, must be 0. We set TvmUsageOfAnycastAddress if it is 1
        val anycastBit = mkBvExtractExpr(high = prefixLen - 3, low = prefixLen - 3, data)
        val noAnycastConstraint = anycastBit eq zeroBit

        // addr_std$10
        val stdConstraint = tag eq mkBv(STD_ADDRESS_TAG, ADDRESS_TAG_BITS)
        // workchain_id:int8
        val stdWorkchain = mkBvExtractExpr(high = prefixLen - 4, low = prefixLen - 11, data).signedExtendToInteger()
        val stdWorkchainConstraint = stdWorkchain eq baseChain
        val stdLength = mkSizeExpr(ADDRESS_TAG_LENGTH + 1 + STD_WORKCHAIN_BITS + ADDRESS_BITS)

        // addr_var$11
        // since TVM 10, forbidden. We set TvmUsageOfVarAddress if it is used
        val varConstraint = tag eq mkBv(VAR_ADDRESS_TAG, ADDRESS_TAG_BITS)

        val noAnycastIfInternal = stdConstraint implies noAnycastConstraint

        val constraintAndFailureList =
            listOf(
                noAnycastIfInternal to TvmUsageOfAnycastAddress,
                varConstraint.not() to TvmUsageOfVarAddress,
            )

        for ((assumeConstraint, failure) in constraintAndFailureList) {
            if (calcOnState { models.all { it.eval(assumeConstraint).isFalse } }) {
                var falseState: TvmState? = null
                fork(
                    assumeConstraint,
                    falseStateIsExceptional = true,
                    blockOnFalseState = {
                        falseState = this
                        setExit(TvmResult.TvmSoftFailure(failure, phase))
                    },
                ) ?: return@with null

                // if reached this, then we found state with [assumeConstraint], and we can get rid of [falseState]
                // TODO: maybe keep false state only if true state is unsat?
                falseState?.let { killForkedState(it) }
            } else {
                assert(
                    assumeConstraint,
                    unsatBlock = {
                        error("Must not be reachable")
                    },
                    unknownBlock = {
                        error("Must not be reachable")
                    },
                ) ?: return@with null
            }
        }

        assert(
            mkAnd(
                stdConstraint implies stdWorkchainConstraint,
            ),
        ) ?: return@with null

        stdConstraint to stdLength
    }

private fun TvmStepScopeManager.slicePreloadExternalAddrLengthConstraint(
    slice: UHeapRef,
    mustProcessAllAddressFormats: Boolean,
): Pair<UBoolExpr, UExpr<TvmSizeSort>>? =
    with(ctx) {
        if (!tvmOptions.enableExternalAddress && !mustProcessAllAddressFormats) {
            return@with falseExpr to zeroSizeExpr
        }
        // addr_extern$01 len:(## 9)
        // addr_none$00 ...
        val prefixLen = 11
        val data =
            slicePreloadDataBitsWithoutChecks(slice, sizeBits = prefixLen)
                ?: return@with null

        val tag = mkBvExtractExpr(high = prefixLen - 1, low = prefixLen - 2, data)

        // addr_none$00
        val noneConstraint = tag eq mkBv(NONE_ADDRESS_TAG, ADDRESS_TAG_BITS)
        val noneLength = mkSizeExpr(ADDRESS_TAG_LENGTH)

        // addr_extern$01
        val externConstraint = tag eq mkBv(EXTERN_ADDRESS_TAG, ADDRESS_TAG_BITS)
        // len:(## 9)
        val externAddrLength =
            mkBvExtractExpr(
                high = prefixLen - 3,
                low = 0,
                data,
            ).zeroExtendToSort(sizeSort)
        val externLength = mkSizeAddExpr(mkSizeExpr(ADDRESS_TAG_LENGTH + 9), externAddrLength)

        val addrLength =
            mkIte(
                noneConstraint,
                noneLength,
                externLength,
            )

        (noneConstraint or externConstraint) to addrLength
    }

fun TvmStepScopeManager.slicePreloadAddrLengthWithoutSetException(
    slice: UHeapRef,
    mustProcessAllAddressFormats: Boolean = false,
): UExpr<TvmSizeSort>? =
    calcOnState {
        with(ctx) {
            val (intConstraint, intLength) =
                slicePreloadInternalAddrLengthConstraint(slice)
                    ?: return@calcOnState null
            val (extConstraint, extLength) =
                slicePreloadExternalAddrLengthConstraint(slice, mustProcessAllAddressFormats)
                    ?: return@calcOnState null

            assert(intConstraint or extConstraint)
                ?: return@calcOnState null

            val length =
                mkIte(
                    extConstraint,
                    extLength,
                    intLength,
                )

            length
        }
    }

/**
 * Logs a load that TL-B memory could not serve and that was read as raw cell bits.
 * Concrete values are not logged: raw reads of constant data are harmless.
 */
fun logRawFallback(
    readKind: String,
    value: UExpr<*>,
) {
    if (value !is KInterpretedValue) {
        logger.debug { "Fallback to raw $readKind" }
    }
}

fun sliceLoadGramsTlb(
    scope: TvmStepScopeManager,
    oldSlice: UHeapRef,
    newSlice: UConcreteHeapRef,
    quietBlock: (TvmState.() -> Unit)? = null,
    doWithGrams: TvmStepScopeManager.(UExpr<TvmInt257Sort>) -> Unit,
) = with(scope.ctx) {
    val ctx = scope.calcOnState { ctx }

    val read = TvmCellDataCoinsRead(ctx)
    scope.makeSliceTypeLoad(
        oldSlice,
        read,
        newSlice,
        badCellSizeIsExceptional = quietBlock == null,
        onBadCellSize = if (quietBlock == null) throwCellUnderflowErrorBasedOnContext else { x, _ -> x.quietBlock() },
    ) { valueFromTlb ->

        val (length, grams) =
            valueFromTlb?.let {
                doWithState {
                    debugInfo.extractedTlbGrams = debugInfo.extractedTlbGrams.add(valueFromTlb.second)
                }

                doWithState {
                    sliceMoveDataPtr(newSlice, bits = 4)
                }

                val length = valueFromTlb.first.zeroExtendToSort(sizeSort)

                val grams = valueFromTlb.second

                length to grams
            } ?: run {
                val length =
                    slicePreloadDataBits(newSlice, bits = 4, quietBlock)?.zeroExtendToSort(sizeSort)
                        ?: return@makeSliceTypeLoad

                doWithState {
                    sliceMoveDataPtr(newSlice, bits = 4)
                }

                val grams =
                    slicePreloadCoinsValue(newSlice, length, quietBlock)
                        ?: return@makeSliceTypeLoad

                logRawFallback("coins read", grams)

                length to grams
            }

        val extendedLength = mkBvShiftLeftExpr(length, shift = threeSizeExpr)

        doWithState {
            sliceMoveDataPtr(newSlice, extendedLength)
        }

        doWithGrams(grams)
    }
}

private const val MAX_COINS_LENGTH_BYTES = 15

/**
 * Reads the value of a `Coins` field (`VarUInteger 16`) whose byte length [lengthBytes] (0..15)
 * has already been read from [slice] (the data pointer must point to the value).
 *
 * The data is not read with the symbolic size `lengthBytes * 8`, as this would give shifts by symbolic amounts,
 * which make the constraints hard and are not int-blastable.
 * Instead, the result is an ITE over all possible lengths, so that every shift has a concrete amount.
 */
fun TvmStepScopeManager.slicePreloadCoinsValue(
    slice: UHeapRef,
    lengthBytes: UExpr<TvmSizeSort>,
    quietBlock: (TvmState.() -> Unit)? = null,
): UExpr<TvmInt257Sort>? {
    val cell = calcOnState { memory.readField(slice, sliceCellField, ctx.addressSort) }
    val dataPosition = calcOnState { fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, slice) }

    val readingEnd =
        with(ctx) {
            mkBvAddExpr(dataPosition, mkBvShiftLeftExpr(lengthBytes, shift = threeSizeExpr))
        }
    calcOnState {
        ctx.checkCellDataUnderflow(this@slicePreloadCoinsValue, cell, minSize = readingEnd, quietBlock = quietBlock)
    } ?: return null

    // the same logic as in [slicePreloadDataBits]
    val tlbData = calcOnState { tryLoadTlbTail(slice) }
    val (offset, cellData) =
        if (tlbData != null) {
            ctx.zeroSizeExpr to tlbData
        } else {
            val cellDataFieldManager = calcOnState { fieldManagers.cellDataFieldManager }
            val data =
                cellDataFieldManager.readCellData(this, cell)
                    ?: return null
            dataPosition to data
        }

    val valueIte =
        with(ctx) {
            (MAX_COINS_LENGTH_BYTES downTo 1).fold(zeroValue as UExpr<TvmInt257Sort>) { acc, bytes ->
                val sizeBits = mkSizeExpr(bytes * 8)
                val shiftedData =
                    preloadDataBitsFromCellWithoutChecks(cell, offset, sizeBits, givenCellData = cellData)
                        ?: return null
                val value = extractIntFromShiftedData(shiftedData, sizeBits, isSigned = false)

                mkIte(lengthBytes eq mkSizeExpr(bytes), value, acc)
            }
        }
    if (valueIte is KInterpretedValue) {
        return valueIte
    }

    // Keep the variable-length decoding decision tree in one constraint. Reusing valueIte directly
    // in every arithmetic operation duplicates the 15 alternatives in each downstream term.
    // A fresh value is equivalent because the equality below is asserted on the current path.
    val value: UExpr<TvmInt257Sort> = calcOnState { makeSymbolicPrimitive(ctx.int257sort) }
    this.assert(with(ctx) { value eq valueIte }) ?: return null
    return value
}

fun TvmStepScopeManager.slicePreloadRef(
    slice: UHeapRef,
    idx: UExpr<TvmSizeSort>,
    quietBlock: (TvmState.() -> Unit)? = null,
): UHeapRef? =
    calcOnState {
        with(ctx) {
            val cell = memory.readField(slice, sliceCellField, addressSort)

            val sliceRefPos = memory.readField(slice, sliceRefPosField, sizeSort)
            val refIdx = mkSizeAddExpr(sliceRefPos, idx)

            val minSize = mkBvAddExpr(refIdx, mkBv(1))
            checkCellRefsUnderflow(this@slicePreloadRef, cell, minSize = minSize, quietBlock = quietBlock)
                ?: return@calcOnState null

            readCellRef(cell, refIdx)
        }
    }

fun TvmStepScopeManager.slicePreloadRefNoChecks(
    slice: UHeapRef,
    idx: UExpr<TvmSizeSort>,
): UHeapRef =
    calcOnState {
        with(ctx) {
            val cell = memory.readField(slice, sliceCellField, addressSort)

            val sliceRefPos = memory.readField(slice, sliceRefPosField, sizeSort)
            val refIdx = mkSizeAddExpr(sliceRefPos, idx)

            val minSize = mkBvAddExpr(refIdx, mkBv(1))

            readCellRef(cell, refIdx)
        }
    }

fun TvmStepScopeManager.slicePreloadNextRef(
    slice: UHeapRef,
    quietBlock: (TvmState.() -> Unit)? = null,
): UHeapRef? = calcOnState { with(ctx) { slicePreloadRef(slice, zeroSizeExpr, quietBlock) } }

fun TvmState.sliceCopy(
    original: UHeapRef,
    result: UHeapRef,
) = with(ctx) {
    memory.copyField(original, result, sliceCellField, addressSort)
    fieldManagers.cellDataLengthFieldManager.writeSliceDataPos(
        memory,
        result,
        fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this@sliceCopy, original),
    )
    memory.copyField(original, result, sliceRefPosField, sizeSort)
}

fun TvmStepScopeManager.sliceDeepCopy(
    original: UHeapRef,
    result: UHeapRef,
): Unit? =
    with(ctx) {
        val cell =
            calcOnState {
                memory.readField(original, sliceCellField, addressSort)
            }
        val cellCopy =
            calcOnState {
                memory.allocConcrete(TvmDataCellType)
            }.also {
                builderCopy(cell, it)
                    ?: return@with null
            }

        doWithState {
            memory.writeField(result, sliceCellField, addressSort, cellCopy, guard = trueExpr)
            fieldManagers.cellDataLengthFieldManager.writeSliceDataPos(
                memory,
                result,
                fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, original),
            )
            memory.copyField(original, result, sliceRefPosField, sizeSort)
        }
    }

fun TvmState.sliceMoveDataPtr(
    slice: UHeapRef,
    bits: UExpr<TvmSizeSort>,
) = with(ctx) {
    val dataPosition = fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this@sliceMoveDataPtr, slice)
    val updatedDataPosition = mkSizeAddExpr(dataPosition, bits)
    fieldManagers.cellDataLengthFieldManager.writeSliceDataPos(this@sliceMoveDataPtr, slice, updatedDataPosition)
}

fun TvmState.sliceMoveDataPtr(
    slice: UHeapRef,
    bits: Int,
) = with(ctx) {
    sliceMoveDataPtr(slice, mkSizeExpr(bits))
}

fun TvmState.sliceMoveRefPtr(
    slice: UHeapRef,
    shift: UExpr<TvmSizeSort> = ctx.mkSizeExpr(1),
) = with(ctx) {
    val refPosition = memory.readField(slice, sliceRefPosField, sizeSort)
    val updatedRefPosition = mkSizeAddExpr(refPosition, shift)
    memory.writeField(slice, sliceRefPosField, sizeSort, updatedRefPosition, guard = trueExpr)
}

fun TvmState.allocEmptyBuilder(): UConcreteHeapRef =
    memory.allocConcrete(TvmBuilderType).also {
        builderCopyFromBuilder(emptyRefValue.emptyBuilder, it)
    }

fun TvmState.allocEmptyBuilderWithTlb(): UConcreteHeapRef =
    allocEmptyBuilder().also {
        dataCellInfoStorage.mapper.addTlbBuilder(it, TlbStructureBuilder.empty)
    }

fun TvmState.builderCopyFromBuilder(
    original: UConcreteHeapRef,
    result: UConcreteHeapRef,
) {
    val cellData =
        fieldManagers.cellDataFieldManager.readCellDataForBuilderOrAllocatedCell(this@builderCopyFromBuilder, original)
    fieldManagers.cellDataFieldManager.writeCellData(this@builderCopyFromBuilder, result, cellData)
    fieldManagers.cellDataLengthFieldManager.copyLength(this@builderCopyFromBuilder, original, result)
    fieldManagers.cellRefsLengthFieldManager.writeCellRefsLength(
        this@builderCopyFromBuilder,
        result,
        fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this@builderCopyFromBuilder, original),
    )
    copyCellRefs(original, result)
}

fun TvmStepScopeManager.builderCopy(
    original: UHeapRef,
    result: UConcreteHeapRef,
): Unit? =
    with(ctx) {
        val cellDataFieldManager = calcOnState { fieldManagers.cellDataFieldManager }
        val cellData =
            cellDataFieldManager.readCellData(this@builderCopy, original)
                ?: return@with null
        doWithState {
            cellDataFieldManager.writeCellData(this, result, cellData)
            fieldManagers.cellDataLengthFieldManager.copyLength(this, from = original, to = result)
            fieldManagers.cellRefsLengthFieldManager.writeCellRefsLength(
                this,
                result,
                fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, original),
            )
            copyCellRefs(original, result)
        }
    }

private fun TvmState.builderStoreDataBitsNoOverflowCheck(
    builder: UConcreteHeapRef,
    bits: UExpr<UBvSort>,
) = with(ctx) {
    val builderData =
        fieldManagers.cellDataFieldManager.readCellDataForBuilderOrAllocatedCell(
            this@builderStoreDataBitsNoOverflowCheck,
            builder,
        )
    val builderDataLength =
        fieldManagers.cellDataLengthFieldManager.readCellDataLength(this@builderStoreDataBitsNoOverflowCheck, builder)

    val updatedLength = mkSizeAddExpr(builderDataLength, mkSizeExpr(bits.sort.sizeBits.toInt()))
    val updatedLengthUpperBound =
        fieldManagers.cellDataLengthFieldManager.getUpperBound(this, builder)?.let {
            it + bits.sort.sizeBits.toInt()
        }

    val updatedData: UExpr<TvmCellDataSort> =
        if (builderDataLength is KBitVecValue) {
            val size = builderDataLength.intValue()
            val updatedData =
                if (size > 0) {
                    val oldData = mkBvExtractExpr(high = MAX_DATA_LENGTH - 1, low = MAX_DATA_LENGTH - size, builderData)
                    mkBvConcatExpr(oldData, bits)
                } else {
                    bits
                }

            val updatedDataSizeBits = updatedData.sort.sizeBits

            if (updatedDataSizeBits < CELL_DATA_BITS) {
                mkBvConcatExpr(
                    updatedData,
                    mkBv(0, CELL_DATA_BITS - updatedDataSizeBits),
                )
            } else {
                updatedData
            }.uncheckedCast()
        } else {
            updateBuilderData(builderData, bits.zeroExtendToSort(builderData.sort), updatedLength)
        }

    fieldManagers.cellDataFieldManager.writeCellData(this@builderStoreDataBitsNoOverflowCheck, builder, updatedData)
    fieldManagers.cellDataLengthFieldManager.writeCellDataLength(
        this@builderStoreDataBitsNoOverflowCheck,
        builder,
        value = updatedLength,
        upperBound = updatedLengthUpperBound,
    )
}

fun TvmStepScopeManager.builderStoreDataBits(
    builder: UConcreteHeapRef,
    bits: UExpr<UBvSort>,
): Unit? =
    with(ctx) {
        val sizeBits = bits.sort.sizeBits.toInt()

        setBuilderLengthOrThrowCellOverflow(
            this@builderStoreDataBits,
            oldBuilder = builder,
            newBuilder = builder,
            writeSizeBits = mkSizeExpr(sizeBits),
            writeSizeBitsUpperBound = sizeBits,
            doNotUpdateLength = true,
        ) ?: return null

        calcOnState {
            builderStoreDataBitsNoOverflowCheck(builder, bits)
        }
    }

fun <S : UBvSort> TvmStepScopeManager.builderStoreDataBits(
    oldBuilder: UHeapRef,
    builder: UConcreteHeapRef,
    bits: UExpr<S>,
    sizeBits: UExpr<TvmSizeSort>,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? =
    with(ctx) {
        val oldBuilderDataLength =
            calcOnState {
                fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, oldBuilder)
            }
        val newDataLength = mkSizeAddExpr(oldBuilderDataLength, sizeBits)
        val extendedBits = bits.zeroExtendToSort(cellDataSort)

        val writeSizeBitsUpperBound = if (sizeBits is KInterpretedValue) sizeBits.intValue() else null

        setBuilderLengthOrThrowCellOverflow(
            this@builderStoreDataBits,
            oldBuilder = oldBuilder,
            newBuilder = builder,
            writeSizeBits = sizeBits,
            writeSizeBitsUpperBound = writeSizeBitsUpperBound,
            quietBlock = quietBlock,
        ) ?: return null

        val trashBits = mkSizeSubExpr(mkSizeExpr(MAX_DATA_LENGTH), sizeBits).zeroExtendToSort(cellDataSort)
        val normalizedBits = mkBvLogicalShiftRightExpr(mkBvShiftLeftExpr(extendedBits, trashBits), trashBits)

        val builderData =
            calcOnState {
                fieldManagers.cellDataFieldManager.readCellDataForBuilderOrAllocatedCell(this, builder)
            }
        val updatedData = updateBuilderData(builderData, normalizedBits, newDataLength)

        return doWithState {
            fieldManagers.cellDataFieldManager.writeCellData(this, builder, updatedData)
        }
    }

fun TvmStepScopeManager.builderStoreInt(
    oldBuilder: UHeapRef,
    builder: UConcreteHeapRef,
    value: UExpr<TvmInt257Sort>,
    sizeBits: UExpr<TvmSizeSort>,
    isSigned: Boolean,
    sizeBitsUpperBound: Int? = null,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? =
    with(ctx) {
        val builderData =
            calcOnState {
                fieldManagers.cellDataFieldManager.readCellDataForBuilderOrAllocatedCell(this, builder)
            }

        setBuilderLengthOrThrowCellOverflow(
            scope = this@builderStoreInt,
            oldBuilder = oldBuilder,
            newBuilder = builder,
            writeSizeBits = sizeBits,
            writeSizeBitsUpperBound = sizeBitsUpperBound ?: sizeBits.intValueOrNull,
            quietBlock = quietBlock,
        ) ?: return null

        val updatedLength = calcOnState { fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, builder) }

        val normalizedValue =
            if (isSigned) {
                val trashBits = mkBvSubExpr(intBitsValue, sizeBits.unsignedExtendToInteger())
                mkBvLogicalShiftRightExpr(mkBvShiftLeftExpr(value, trashBits), trashBits)
            } else {
                value
            }

        val updatedData =
            updateBuilderData(builderData, normalizedValue.zeroExtendToSort(builderData.sort), updatedLength)

        return doWithState {
            fieldManagers.cellDataFieldManager.writeCellData(this, builder, updatedData)
        }
    }

/**
 *  Bitwise `and` of the lines:
 *  ```
 *   <- updBuilderLen ->
 *  |---------------bits0000000000|
 *  |builderData------------------|
 *  ```
 */
private fun TvmContext.updateBuilderData(
    builderData: UExpr<TvmCellDataSort>,
    bits: UExpr<TvmCellDataSort>,
    updatedBuilderDataLength: UExpr<TvmSizeSort>,
): UExpr<TvmCellDataSort> {
    val shiftedBits: UExpr<TvmCellDataSort> =
        mkBvShiftLeftExpr(
            bits,
            mkBvSubExpr(maxDataLengthSizeExpr, updatedBuilderDataLength).zeroExtendToSort(builderData.sort),
        )

    return mkBvOrExpr(builderData, shiftedBits)
}

private fun TvmContext.coinPrefix(value: UExpr<TvmInt257Sort>): UExpr<UBvSort> {
    val sort = mkBvSort(GRAMS_LENGTH_BITS)
    return (1..<16).fold(mkBv(0, sort) as UExpr<UBvSort>) { acc, cur ->
        val curBv = mkBv(cur, sort)
        val curBvExtended = curBv.unsignedExtendToInteger()

        // ((len - 1) * 8)
        val prevValueBits = mkBvShiftLeftExpr(mkBvSubExpr(curBvExtended, oneValue), threeValue)

        mkIte(
            mkBvSignedGreaterExpr(value, bvMaxValueUnsignedExtended(prevValueBits)),
            trueBranch = curBv,
            falseBranch = acc,
        )
    }
}

/**
 * Return coin prefix (value from 0 to 15 that specifies coin length) as 4-bit bitvector.
 * */
fun TvmStepScopeManager.builderStoreGrams(
    oldBuilder: UHeapRef,
    builder: UConcreteHeapRef,
    value: UExpr<TvmInt257Sort>,
    quietBlock: (TvmState.() -> Unit)? = null,
): UExpr<KBvSort>? =
    with(ctx) {
        // var_uint$_ {n:#} len:(#< 16) value:(uint (len * 8))
        val lenSizeBits = GRAMS_LENGTH_BITS.toInt()
        val maxValue = 8 * ((1 shl lenSizeBits) - 1)

        val notOutOfRangeValue = unsignedIntegerFitsBits(value, maxValue.toUInt())
        checkOutOfRange(notOutOfRangeValue, this@builderStoreGrams)
            ?: return null

        val coinPrefix = coinPrefix(value)
        val coinPrefixExtended = coinPrefix.zeroExtendToSort(sizeSort)

        builderStoreInt(
            oldBuilder,
            builder,
            coinPrefix.unsignedExtendToInteger(),
            mkSizeExpr(lenSizeBits),
            isSigned = false,
            quietBlock = quietBlock,
        ) ?: return null

        // (len * 8)
        val valueBits = mkBvShiftLeftExpr(coinPrefixExtended, threeSizeExpr)

        val sizeBitsUpperBound = valueBits.intValueOrNull ?: TvmContext.MAX_GRAMS_BITS.toInt()

        builderStoreInt(
            builder,
            builder,
            value,
            valueBits,
            isSigned = false,
            sizeBitsUpperBound = sizeBitsUpperBound,
            quietBlock,
        ) ?: return null

        return coinPrefix
    }

fun TvmState.builderStoreNextRefNoOverflowCheck(
    builder: UConcreteHeapRef,
    ref: UHeapRef,
) = with(ctx) {
    val builderRefsLength =
        fieldManagers.cellRefsLengthFieldManager.readCellRefLength(
            this@builderStoreNextRefNoOverflowCheck,
            builder,
        )
    writeCellRef(builder, builderRefsLength, ref)
    val updatedLength = mkSizeAddExpr(builderRefsLength, mkSizeExpr(1))
    fieldManagers.cellRefsLengthFieldManager.writeCellRefsLength(memory, builder, updatedLength)
}

fun TvmState.builderSetDataUnsafe(
    builder: UConcreteHeapRef,
    value: UExpr<UBvSort>,
) {
    val leftBits = 1023 - value.sort.sizeBits.toInt()
    val extendedValue = with(ctx) { mkBvConcatExpr(value, mkBv(0, mkBvSort(leftBits.toUInt()))) }
    fieldManagers.cellDataFieldManager.writeCellData(
        this,
        builder,
        with(ctx) { extendedValue.zeroExtendToSort(cellDataSort) },
    )
    val length = with(ctx) { mkSizeExpr(value.sort.sizeBits.toInt()) }
    fieldManagers.cellDataLengthFieldManager.writeCellDataLength(
        this,
        builder,
        length,
        upperBound = length.intValue(),
    )
}

/**
 * Return stored value
 * */
fun TvmStepScopeManager.builderStoreSlice(
    oldBuilder: UHeapRef,
    builder: UConcreteHeapRef,
    slice: UHeapRef,
    quietBlock: (TvmState.() -> Unit)? = null,
): UExpr<TvmCellDataSort>? =
    with(ctx) {
        val cell = calcOnState { memory.readField(slice, sliceCellField, addressSort) }
        val cellDataLength = calcOnState { fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, cell) }

        val dataPosition = calcOnState { fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, slice) }

        val bitsToWriteLength = mkSizeSubExpr(cellDataLength, dataPosition)
        val cellData =
            slicePreloadDataBits(slice, bitsToWriteLength, quietBlock)
                ?: return null

        val cellRefsSize = calcOnState { fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, cell) }
        val refsPosition = calcOnState { memory.readField(slice, sliceRefPosField, sizeSort) }
        val oldBuilderRefsSize =
            calcOnState {
                fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, oldBuilder)
            }

        val refsToWriteSize = mkBvSubExpr(cellRefsSize, refsPosition)
        val resultingRefsSize = mkBvAddExpr(oldBuilderRefsSize, refsToWriteSize)
        val canWriteRefsConstraint = mkSizeLeExpr(resultingRefsSize, maxRefsLengthSizeExpr)

        checkCellOverflow(canWriteRefsConstraint, this@builderStoreSlice, quietBlock)
            ?: return null

        builderStoreDataBits(oldBuilder, builder, cellData, bitsToWriteLength, quietBlock)
            ?: return null

        doWithState {
            for (i in 0 until TvmContext.MAX_REFS_NUMBER) {
                val sliceRef = readCellRef(cell, mkSizeAddExpr(refsPosition, mkSizeExpr(i)))
                writeCellRef(builder, mkSizeAddExpr(oldBuilderRefsSize, mkSizeExpr(i)), sliceRef)
            }

            fieldManagers.cellRefsLengthFieldManager.writeCellRefsLength(memory, builder, resultingRefsSize)
        }

        return cellData
    }

/**
 * Used to handle the case where we want to fork on a state where overflow has occurred.
 * @param restActions is called on `Unit` when the [slice] was successfully stored to [builder], on null if overflow
 * occurred and not called otherwise (for instance, when the solver return UNKNOWN on any query)
 */
fun TvmStepScopeManager.builderStoreSliceWithForkOnOverflow(
    oldBuilder: UConcreteHeapRef,
    builder: UConcreteHeapRef,
    slice: SliceRef,
    restActions: TvmStepScopeManager.(Unit?) -> Unit,
): Unit =
    with(ctx) {
        val cell = calcOnState { readSliceCell(slice) }
        val cellDataLength = calcOnState { readCellDataLength(cell) }
        val dataPosition = calcOnState { readSliceDataPos(slice) }

        val bitsLeftInSlice = mkSizeSubExpr(cellDataLength, dataPosition)

        val cellRefsSize = calcOnState { readCellRefsCount(cell) }
        val refsPosition = calcOnState { readSliceRefPos(slice) }
        val oldBuilderRefsSize =
            calcOnState {
                fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, oldBuilder)
            }

        val refsToWriteSize = cellRefsSize bvSub refsPosition
        val resultingRefsSize = oldBuilderRefsSize bvAdd refsToWriteSize
        val canWriteRefsConstraint = resultingRefsSize bvUle maxRefsLengthSizeExpr

        val oldBuilderDataLength =
            calcOnState {
                fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, oldBuilder)
            }
        val newBuilderLength = mkSizeAddExpr(oldBuilderDataLength, bitsLeftInSlice)
        val canWriteBitsConstraint = mkSizeLeExpr(newBuilderLength, MAX_DATA_LENGTH.toSizeSort())

        val noOverflowCs = canWriteRefsConstraint and canWriteBitsConstraint
        val actions =
            listOf(
                TvmStepScopeManager.ActionOnCondition(
                    action = {},
                    caseIsExceptional = false,
                    condition = noOverflowCs,
                    paramForDoForAllBlock = Unit,
                ),
                TvmStepScopeManager.ActionOnCondition(
                    action = {},
                    caseIsExceptional = false,
                    condition = noOverflowCs.not(),
                    paramForDoForAllBlock = null,
                ),
            )
        return@builderStoreSliceWithForkOnOverflow doWithConditions(
            actions,
        ) { successfulCheck ->
            if (successfulCheck != null) {
                // conventionally, quietBlock is only called on false states (and not called on UNKNOWN solver result)
                // so, since we read the clearly available number of bits, we should never call a quiet block
                val unreachableQuietBlock: TvmState.() -> Unit = { error("unreachable") }
                builderStoreSliceTlb(this, oldBuilder, builder, slice.value, unreachableQuietBlock)
                    ?: return@doWithConditions

                doWithState {
                    for (i in 0..<TvmContext.MAX_REFS_NUMBER) {
                        val sliceRef = readCellRef(cell.value, mkSizeAddExpr(refsPosition, mkSizeExpr(i)))
                        writeCellRef(builder, mkSizeAddExpr(oldBuilderRefsSize, mkSizeExpr(i)), sliceRef)
                    }

                    fieldManagers.cellRefsLengthFieldManager.writeCellRefsLength(memory, builder, resultingRefsSize)
                }
                restActions(successfulCheck)
            } else {
                restActions(successfulCheck)
            }
        }
    }

fun TvmState.allocDataCellFromData(data: UExpr<UBvSort>): UConcreteHeapRef {
    check(data.sort.sizeBits <= CELL_DATA_BITS) { "Unexpected data: $data" }

    val cell = allocEmptyCell()

    memory.types.allocate(cell.address, TvmDataCellType)
    builderStoreDataBitsNoOverflowCheck(cell, data)

    return cell
}

fun TvmStepScopeManager.allocCellFromData(
    data: UExpr<TvmCellDataSort>,
    sizeBits: UExpr<TvmSizeSort>,
): UHeapRef =
    with(ctx) {
        val cell = calcOnState { allocEmptyCell() }
        val shiftValue =
            mkBvSubExpr(
                maxDataLengthSizeExpr.zeroExtendToSort(cellDataSort),
                sizeBits.zeroExtendToSort(cellDataSort),
            )
        val shiftedData = mkBvShiftLeftExpr(data, shiftValue)

        doWithState {
            fieldManagers.cellDataFieldManager.writeCellData(this, cell, shiftedData)
            fieldManagers.cellDataLengthFieldManager.writeCellDataLength(this, cell, sizeBits, sizeBits.intValueOrNull)
        }

        cell
    }

fun TvmState.allocSliceFromCell(data: TvmCell): UConcreteHeapRef {
    val sliceCell = allocateCell(data)

    return allocSliceFromCell(sliceCell)
}

fun TvmState.allocSliceFromData(data: UExpr<UBvSort>): UConcreteHeapRef {
    val sliceCell = allocDataCellFromData(data)

    return allocSliceFromCell(sliceCell)
}

fun TvmStepScopeManager.allocSliceFromData(
    data: UExpr<TvmCellDataSort>,
    sizeBits: UExpr<TvmSizeSort>,
): UHeapRef {
    val sliceCell = allocCellFromData(data, sizeBits)

    return calcOnState { allocSliceFromCell(sliceCell) }
}

fun TvmState.allocateCell(cellValue: TvmCell): UConcreteHeapRef = allocateCell(cellValue.toCell())

// also handles exotic cells
fun TvmState.allocateCell(cellValue: Cell): UConcreteHeapRef =
    with(ctx) {
        val bits = cellValue.bits.toBinary()
        val refsSizeCondition = cellValue.refs.size <= TvmContext.MAX_REFS_NUMBER
        val cellDataSizeCondition = bits.length <= MAX_DATA_LENGTH
        check(refsSizeCondition && cellDataSizeCondition) { "Unexpected cellValue: $cellValue" }

        val cell = allocEmptyCell()

        if (cellValue.type.isExotic) {
            fieldManagers.cellExoticFieldManager.writeIsExotic(this@allocateCell, cell, trueExpr)
        } else {
            fieldManagers.cellExoticFieldManager.writeIsExotic(this@allocateCell, cell, falseExpr)
        }

        if (bits.isNotEmpty()) {
            val data = mkBv(bits, bits.length.toUInt())
            builderStoreDataBitsNoOverflowCheck(cell, data)
        }

        cellValue.refs.forEach { refValue ->
            val ref = allocateCell(refValue)

            builderStoreNextRefNoOverflowCheck(cell, ref)
        }

        cell
    }

fun TvmState.allocEmptyCell() =
    with(ctx) {
        memory.allocConcrete(TvmDataCellType).also { cell ->
            fieldManagers.cellExoticFieldManager.writeIsExotic(memory, cell, falseExpr)
            fieldManagers.cellDataFieldManager.writeCellData(memory, cell, mkBv(0, cellDataSort))
            fieldManagers.cellDataLengthFieldManager.writeCellDataLength(
                this@allocEmptyCell,
                cellRef = cell,
                value = zeroSizeExpr,
                upperBound = 0,
            )
            fieldManagers.cellRefsLengthFieldManager.writeCellRefsLength(memory, cell, zeroSizeExpr)
        }
    }

fun TvmState.allocSliceFromCell(cell: UHeapRef) =
    with(ctx) {
        memory.allocConcrete(TvmSliceType).also { slice ->
            memory.writeField(slice, sliceCellField, addressSort, cell, trueExpr)
            fieldManagers.cellDataLengthFieldManager.writeSliceDataPos(memory, slice, zeroSizeExpr)
            memory.writeField(slice, sliceRefPosField, sizeSort, zeroSizeExpr, trueExpr)
        }
    }

fun TvmState.getSliceRemainingRefsCount(slice: UHeapRef): UExpr<TvmSizeSort> =
    with(ctx) {
        val cell = memory.readField(slice, sliceCellField, addressSort)
        val refsLength =
            fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this@getSliceRemainingRefsCount, cell)
        val refsPos = memory.readField(slice, sliceRefPosField, sizeSort)

        mkBvSubExpr(refsLength, refsPos)
    }

fun TvmState.getSliceRemainingBitsCount(slice: UHeapRef): UExpr<TvmSizeSort> =
    with(ctx) {
        val cell = memory.readField(slice, sliceCellField, addressSort)
        val dataLength =
            fieldManagers.cellDataLengthFieldManager.readCellDataLength(
                this@getSliceRemainingBitsCount,
                cell,
            )
        val dataPos = fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this@getSliceRemainingBitsCount, slice)

        mkBvSubExpr(dataLength, dataPos)
    }

private fun <Field, Sort : USort> UWritableMemory<*>.copyField(
    from: UHeapRef,
    to: UHeapRef,
    field: Field,
    sort: Sort,
) {
    writeField(to, field, sort, readField(from, field, sort), guard = from.ctx.trueExpr)
}

private fun TvmStepScopeManager.tryCompareWithTlbFields(
    slice1: UHeapRef,
    slice2: UHeapRef,
): Pair<UBoolExpr?, Unit?> {
    if (slice1 !is UConcreteHeapRef || slice2 !is UConcreteHeapRef) {
        return null to Unit
    }

    val stack1 =
        calcOnState {
            dataCellInfoStorage.sliceMapper.getTlbStack(slice1)
        } ?: return null to Unit
    val stack2 =
        calcOnState {
            dataCellInfoStorage.sliceMapper.getTlbStack(slice2)
        } ?: return null to Unit

    val cell1 =
        calcOnState {
            with(ctx) { memory.readField(slice1, sliceCellField, addressSort) as? UConcreteHeapRef }
        } ?: return null to Unit
    val cell2 =
        calcOnState {
            with(ctx) { memory.readField(slice2, sliceCellField, addressSort) as? UConcreteHeapRef }
        } ?: return null to Unit

    return stack1.compareWithOtherStack(this, cell1, stack2, cell2)
}

fun TvmStepScopeManager.slicesDataBitsAreEqual(
    slice1: UHeapRef,
    slice2: UHeapRef,
): UBoolExpr? =
    with(ctx) {
        val (conditionFromTlb, status) =
            calcOnState {
                tryCompareWithTlbFields(slice1, slice2)
            }

        status ?: return null

        if (conditionFromTlb != null) {
            doWithState {
                debugInfo.numberOfDataEqualityConstraintsFromTlb += 1
            }
            return conditionFromTlb
        }

        val dataLeft1 =
            calcOnState {
                getSliceRemainingBitsCount(slice1)
            }
        val dataLeft2 =
            calcOnState {
                getSliceRemainingBitsCount(slice2)
            }

        val sameLength = dataLeft1 eq dataLeft2
        if (sameLength.isFalse) return falseExpr

        // Under the length guard, either concrete length is valid for both reads.
        val fixedLength = dataLeft1.intValueOrNull ?: dataLeft2.intValueOrNull
        if (fixedLength == 0) return sameLength
        if (fixedLength != null && fixedLength in 1..MAX_DATA_LENGTH) {
            val data1 = slicePreloadDataBitsWithoutChecks(slice1, fixedLength) ?: return null
            val data2 = slicePreloadDataBitsWithoutChecks(slice2, fixedLength) ?: return null
            return mkAnd(sameLength, data1 eq data2)
        }

        val data1 = slicePreloadDataBitsWithoutChecks(slice1, dataLeft1) ?: return null
        val data2 = slicePreloadDataBitsWithoutChecks(slice2, dataLeft2) ?: return null
        val shift = mkBvSubExpr(mkSizeExpr(MAX_DATA_LENGTH), dataLeft1).zeroExtendToSort(cellDataSort)
        val shiftedData1 = mkBvShiftLeftExpr(data1, shift)
        val shiftedData2 = mkBvShiftLeftExpr(data2, shift)

        return mkAnd(sameLength, shiftedData1 eq shiftedData2)
    }

fun TvmStepScopeManager.builderToCell(builder: UConcreteHeapRef): UConcreteHeapRef =
    calcOnState {
        builderToCell(builder)
    }

fun TvmState.builderToCell(builder: UConcreteHeapRef): UConcreteHeapRef =
    memory.allocConcrete(TvmDataCellType).also {
        builderCopyFromBuilder(builder, it)
        dataCellInfoStorage.mapper.setCellInfoFromBuilder(builder, it, this)
    }

fun TvmState.allocCellFromBuilder(builder: UConcreteHeapRef): UConcreteHeapRef = builderToCell(builder)

fun sliceLoadIntTlb(
    scope: TvmStepScopeManager,
    slice: UHeapRef,
    updatedSlice: UConcreteHeapRef,
    sizeBits: Int,
    isSigned: Boolean,
    noRegister: Boolean = false,
    quietBlock: (TvmState.() -> Unit)? = null,
    action: TvmStepScopeManager.(UExpr<TvmInt257Sort>) -> Unit,
) = with(scope.ctx) {
    scope.makeSliceTypeLoad(
        slice,
        TvmCellDataIntegerRead(mkBv(sizeBits), isSigned, Endian.BigEndian),
        updatedSlice,
        noRegister = noRegister,
        badCellSizeIsExceptional = quietBlock == null,
        onBadCellSize = if (quietBlock == null) throwCellUnderflowErrorBasedOnContext else { x, _ -> x.quietBlock() },
    ) { tlbValue ->
        val result =
            tlbValue?.expr ?: let {
                val value =
                    slicePreloadDataBits(slice, sizeBits, quietBlock = quietBlock)
                        ?: return@makeSliceTypeLoad

                logRawFallback("int load", value)

                if (isSigned) {
                    value.signedExtendToInteger()
                } else {
                    value.unsignedExtendToInteger()
                }
            }

        doWithState {
            sliceMoveDataPtr(updatedSlice, sizeBits)
        }

        action(result)
    }
}

data class BitArrayReadResult(
    val readBits: SliceRef,
    val sliceLeftAreRead: SliceRef,
)

fun TvmStepScopeManager.sliceLoadBitArrayTlb(
    slice: UHeapRef,
    sizeBits: SizeExpr,
    restActions: TvmStepScopeManager.(BitArrayReadResult) -> Unit,
) {
    val sliceCopy = calcOnState { memory.allocConcrete(TvmSliceType).also { sliceCopy(slice, it) } }
    makeSliceTypeLoad(
        slice,
        TvmCellDataBitArrayRead(sizeBits),
        sliceCopy,
        badCellSizeIsExceptional = true, // TODO: quiet version
        onBadCellSize = ctx.throwCellUnderflowErrorBasedOnContext,
    ) { valueFromTlb ->
        val readValue =
            valueFromTlb?.expr ?: let {
                val bits = slicePreloadDataBits(slice, sizeBits) ?: return@makeSliceTypeLoad
                logRawFallback("bit array load", bits)
                val cell = calcOnState { allocEmptyCell() }

                builderStoreDataBits(cell, cell, bits, sizeBits)
                    ?: return@makeSliceTypeLoad

                calcOnState { allocSliceFromCell(cell) }
            }
        calcOnState {
            sliceMoveDataPtr(sliceCopy, sizeBits)
        }

        restActions(BitArrayReadResult(readValue.asSliceRef(), sliceCopy.asSliceRef()))
    }
}

fun sliceLoadAddrTlb(
    scope: TvmStepScopeManager,
    slice: UHeapRef,
    updatedSlice: UConcreteHeapRef,
    forkOnAddrNone: Boolean = true,
    quietBlock: (TvmState.() -> Unit)? = null,
    action: TvmStepScopeManager.(UHeapRef) -> Unit,
) {
    val ctx = scope.calcOnState { ctx }
    scope.makeSliceTypeLoad(
        slice,
        TvmCellDataMsgAddrRead(ctx, forkOnAddrNone),
        updatedSlice,
        badCellSizeIsExceptional = quietBlock == null,
        onBadCellSize =
            if (quietBlock ==
                null
            ) {
                ctx.throwCellUnderflowErrorBasedOnContext
            } else {
                { x, _ -> x.quietBlock() }
            },
    ) { tlbValue ->
        calcOnState {
            val state = this
            with(ctx) {
                val addrSlice =
                    if (tlbValue != null) {
                        val addrLength = tlbValue.first
                        sliceMoveDataPtr(updatedSlice, addrLength)

                        tlbValue.second
                    } else {
                        val originalCell = memory.readField(slice, sliceCellField, addressSort)
                        val dataPos = fieldManagers.cellDataLengthFieldManager.readSliceDataPos(state, slice)

                        // TODO: fork instead of using ITE?
                        val addrLength =
                            slicePreloadAddrLengthWithoutSetException(
                                slice,
                                mustProcessAllAddressFormats = forkOnAddrNone,
                            ) ?: return@calcOnState
                        logRawFallback("address load", addrLength)
                        sliceMoveDataPtr(updatedSlice, addrLength)

                        val addrSlice =
                            calcOnState {
                                memory.allocConcrete(TvmSliceType)
                            }.also { sliceDeepCopy(slice, it) }

                        val addrRefPos = memory.readField(addrSlice, sliceRefPosField, sizeSort)
                        val addrCell =
                            memory.readField(addrSlice, sliceCellField, addressSort).let {
                                it as? UConcreteHeapRef
                                    ?: error("Unexpected cell in new slice: $it")
                            }

                        // new data length to ensure that the remaining slice bits count is equal to [addrLength]
                        val addrDataLength = mkBvAddExpr(dataPos, addrLength)

                        checkCellDataUnderflow(
                            this@makeSliceTypeLoad,
                            originalCell,
                            addrDataLength,
                            quietBlock = quietBlock,
                        )
                            ?: return@calcOnState

                        fieldManagers.cellDataLengthFieldManager.writeCellDataLength(
                            state,
                            addrCell,
                            addrDataLength,
                            upperBound = addrDataLength.intValueOrNull,
                        )
                        // new refs length to ensure that the remaining slice refs count is equal to 0
                        fieldManagers.cellRefsLengthFieldManager.writeCellRefsLength(memory, addrCell, addrRefPos)

                        calcOnState {
                            dataCellInfoStorage.mapper.addAddressSlice(addrSlice)
                        }

                        addrSlice
                    }

                action(addrSlice)
            }
        }
    }
}

fun sliceLoadRefTlb(
    scope: TvmStepScopeManager,
    slice: UHeapRef,
    updatedSlice: UConcreteHeapRef,
    quietBlock: (TvmState.() -> Unit)? = null,
    action: TvmStepScopeManager.(UHeapRef) -> Unit,
) {
    scope.makeSliceRefLoad(slice, updatedSlice) {
        val ref =
            slicePreloadNextRef(slice, quietBlock)
                ?: return@makeSliceRefLoad

        doWithState { sliceMoveRefPtr(updatedSlice) }

        action(ref)
    }
}

fun sliceLoadRefTlbNoUnderflowCheck(
    scope: TvmStepScopeManager,
    slice: UHeapRef,
    updatedSlice: UConcreteHeapRef,
    action: TvmStepScopeManager.(UHeapRef) -> Unit,
) {
    scope.makeSliceRefLoad(slice, updatedSlice) {
        val ref =
            calcOnState {
                with(ctx) {
                    val cell = memory.readField(slice, sliceCellField, addressSort)

                    val sliceRefPos = memory.readField(slice, sliceRefPosField, sizeSort)

                    readCellRef(cell, sliceRefPos)
                }
            }

        doWithState { sliceMoveRefPtr(updatedSlice) }

        action(ref)
    }
}

fun builderStoreIntTlb(
    scope: TvmStepScopeManager,
    builder: UConcreteHeapRef,
    updatedBuilder: UConcreteHeapRef,
    value: UExpr<TvmInt257Sort>,
    sizeBits: UExpr<TvmSizeSort>,
    isSigned: Boolean = false,
    endian: Endian = Endian.BigEndian,
): Unit? =
    with(scope.ctx) {
        scope.doWithState {
            storeIntTlbLabelToBuilder(builder, updatedBuilder, sizeBits, value, isSigned, endian)
        }

        scope.builderStoreInt(builder, updatedBuilder, value, sizeBits, isSigned)
    }

fun builderStoreValueTlb(
    scope: TvmStepScopeManager,
    builder: UConcreteHeapRef,
    updatedBuilder: UConcreteHeapRef,
    value: UExpr<TvmCellDataSort>,
    sizeBits: UExpr<TvmSizeSort>,
): Unit? =
    with(scope.ctx) {
        scope.doWithState {
            scope.storeCellDataTlbLabelInBuilder(builder, updatedBuilder, value, sizeBits)
        }
        scope.builderStoreDataBits(builder, updatedBuilder, value, sizeBits)
    }

fun builderStoreGramsTlb(
    scope: TvmStepScopeManager,
    builder: UConcreteHeapRef,
    updatedBuilder: UConcreteHeapRef,
    grams: UExpr<TvmInt257Sort>,
): Unit? =
    with(scope.ctx) {
        val length =
            scope.builderStoreGrams(builder, updatedBuilder, grams)
                ?: return@with null

        scope.doWithState {
            storeCoinTlbLabelToBuilder(builder, updatedBuilder, length, grams)
        }
    }

fun builderStoreSliceTlb(
    scope: TvmStepScopeManager,
    builder: UConcreteHeapRef,
    updatedBuilder: UConcreteHeapRef,
    slice: UHeapRef,
    quietBlock: (TvmState.() -> Unit)? = null,
): Unit? =
    with(scope.ctx) {
        scope.builderStoreSlice(builder, updatedBuilder, slice, quietBlock)
            ?: return@with null

        scope.storeSliceTlbLabelInBuilder(builder, updatedBuilder, slice)
    }

fun TvmState.readSliceDataPos(slice: UHeapRef): SizeExpr = readSliceDataPos(slice.asSliceRef())

fun TvmState.readSliceDataPos(slice: SliceRef): SizeExpr =
    fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, slice.value)

fun TvmState.readSliceCell(slice: UHeapRef): UHeapRef = memory.readField(slice, sliceCellField, ctx.addressSort)

fun TvmState.readSliceCell(slice: SliceRef): CellRef = readSliceCell(slice.value).asCellRef()

fun TvmState.readSliceLeftLength(slice: UHeapRef): KExpr<TvmSizeSort> {
    val cell = readSliceCell(slice)
    val cellLength =
        fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, cell)
    val slicePos = readSliceDataPos(slice)
    val length = with(ctx) { mkBvSubExpr(cellLength, slicePos) }
    return length
}

fun TvmState.readSliceLeftRefs(slice: UHeapRef): KExpr<TvmSizeSort> {
    val cell = readSliceCell(slice)
    val refs =
        fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, cell)
    val refsPos = readSliceRefPos(slice)
    val length = with(ctx) { mkBvSubExpr(refs, refsPos) }
    return length
}

@Suppress("Unused")
fun TvmStepScopeManager.readCellData(cell: UHeapRef): UExpr<TvmCellDataSort>? =
    calcOnState { fieldManagers.cellDataFieldManager.readCellData(this@readCellData, cell) }

fun TvmState.readCellDataLength(cell: CellRef): SizeExpr =
    fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, cell.value)

fun TvmState.readCellDataLength(cell: UHeapRef): SizeExpr = readCellDataLength(cell.asCellRef())

fun TvmState.readCellRefsCount(cell: CellRef): SizeExpr =
    fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, cell.value)

fun TvmState.readSliceRefPos(slice: SliceRef): SizeExpr = memory.readField(slice.value, sliceRefPosField, ctx.sizeSort)

fun TvmState.writeSliceRefPos(
    slice: SliceRef,
    newRefPos: SizeExpr,
) = memory.writeField(slice.value, sliceRefPosField, ctx.sizeSort, newRefPos, ctx.trueExpr)

fun TvmState.writeSliceCell(
    slice: SliceRef,
    newRefPos: UHeapRef,
) = memory.writeField(slice.value, sliceCellField, ctx.addressSort, newRefPos, ctx.trueExpr)

fun TvmState.writeSliceDataPos(
    slice: SliceRef,
    newDataPos: SizeExpr,
) {
    fieldManagers.cellDataLengthFieldManager.writeSliceDataPos(this, slice.value, newDataPos)
}

fun TvmState.readSliceRefPos(slice: UHeapRef): SizeExpr = readSliceRefPos(slice.asSliceRef())

data class SliceReadData(
    val dataPos: SizeExpr,
    val cellData: UExpr<TvmCellDataSort>?,
    val cellDataLength: SizeExpr,
    val cellRef: UHeapRef,
    val refs: List<UHeapRef>?,
    val refPos: SizeExpr,
) {
    @Suppress("unused")
    fun withModel(model: UModelBase<TvmType>): SliceReadData =
        SliceReadData(
            model.eval(dataPos),
            cellData?.let { model.eval(it) },
            model.eval(cellDataLength),
            cellRef,
            refs,
            model.eval(refPos),
        )

    @Suppress("unused")
    fun toBitString(): String =
        if (dataPos is KBitVecValue<*> && cellData is KBitVecCustomValue && cellDataLength is KBitVecValue<*>) {
            cellData.stringValue.substring(dataPos.intValue(), cellDataLength.intValue())
        } else {
            "non-concrete"
        }
}

// for debugging
@Suppress("unused")
fun TvmStepScopeManager.readSliceFull(slice: UHeapRef): SliceReadData {
    val dataPos = calcOnState { readSliceDataPos(slice) }
    val cell = calcOnState { readSliceCell(slice) }
    val cellData = calcOnState { fieldManagers.cellDataFieldManager.readCellData(this@readSliceFull, cell) }
    val cellLength = calcOnState { fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, cell) }
    val refs =
        calcOnState {
            fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, cell)
        }.intValueOrNull?.let { refsLength ->
            (0..<refsLength).map {
                this.calcOnState { readCellRef(cell, with(ctx) { it.toSizeSort() }) }
            }
        }
    val refPos = calcOnState { readSliceRefPos(slice) }
    return SliceReadData(
        dataPos,
        cellData,
        cellLength,
        cell,
        refs,
        refPos,
    )
}

fun TvmState.createSliceIsEmptyConstraint(slice: UHeapRef): KExpr<KBoolSort> =
    with(ctx) {
        val state = this@createSliceIsEmptyConstraint
        val cell = memory.readField(slice, sliceCellField, addressSort)
        val dataPos =
            fieldManagers.cellDataLengthFieldManager.readSliceDataPos(
                state,
                slice,
            )
        val refsPos = memory.readField(slice, sliceRefPosField, sizeSort)
        val dataLength =
            fieldManagers.cellDataLengthFieldManager.readCellDataLength(
                state,
                cell,
            )
        val refsLength =
            fieldManagers.cellRefsLengthFieldManager.readCellRefLength(state, cell)

        val isRemainingDataEmptyConstraint = mkSizeGeExpr(dataPos, dataLength)
        val areRemainingRefsEmpty = mkSizeGeExpr(refsPos, refsLength)
        val result = mkAnd(isRemainingDataEmptyConstraint, areRemainingRefsEmpty)
        return result
    }

@Suppress("unused")
fun TvmStepScopeManager.readCellFull(cell: UHeapRef): SliceReadData {
    val slice = calcOnState { allocSliceFromCell(cell) }
    return readSliceFull(slice)
}
