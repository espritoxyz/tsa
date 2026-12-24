package org.usvm.machine.interpreter

import io.ksmt.sort.KBvSort
import org.usvm.UBoolExpr
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.api.readField
import org.usvm.isTrue
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmSizeSort
import org.usvm.machine.TvmStepScopeManager
import org.usvm.machine.bigIntValue
import org.usvm.machine.interpreter.inputdict.EqualToOneOf
import org.usvm.machine.interpreter.inputdict.InputDict
import org.usvm.machine.postprocess.FixationResult
import org.usvm.machine.postprocess.fixationOf
import org.usvm.machine.postprocess.fixationOfConstraint
import org.usvm.machine.state.DictId
import org.usvm.machine.state.allocatedDictContainsKey
import org.usvm.machine.state.builderToCell
import org.usvm.machine.state.dictGetValue
import org.usvm.machine.state.dictKeyEntries
import org.usvm.machine.state.hash.HashCollector
import org.usvm.machine.state.preloadDataBitsFromCellWithoutChecks
import org.usvm.machine.state.readCellRef
import org.usvm.machine.types.memory.readInModelFromTlbFields
import org.usvm.mkSizeAddExpr
import org.usvm.mkSizeExpr
import org.usvm.mkSizeSubExpr
import org.usvm.sizeSort
import org.usvm.test.resolver.TvmTestBuilderValue
import org.usvm.test.resolver.TvmTestDataCellValue
import org.usvm.test.resolver.TvmTestDictCellValue
import org.usvm.test.resolver.TvmTestIntegerValue
import org.usvm.test.resolver.TvmTestReferenceValue
import org.usvm.test.resolver.TvmTestSliceValue
import org.usvm.test.resolver.TvmTestStateResolver
import org.usvm.test.resolver.endCell
import org.usvm.test.resolver.truncateSliceCell
import java.math.BigInteger

class TvmValueFixator(
    private val resolver: TvmTestStateResolver,
    private val ctx: TvmContext,
    private val structuralConstraintsOnly: Boolean,
) {
    fun fixateConcreteValue(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        compareRecursively: Boolean = true,
    ): UBoolExpr? = fixation(scope, ref, compareRecursively)?.toConstraint(ctx)

    /**
     * Fixes the value of [ref] to its value in the model. The fixed free values are returned as fixations,
     * so that the caller can substitute them into the path constraints.
     */
    fun fixation(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        compareRecursively: Boolean = true,
    ): FixationResult? {
        val value = resolver.resolveRef(ref)
        return fixation(scope, ref, value, compareRecursively = compareRecursively)
    }

    private fun fixation(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        value: TvmTestReferenceValue,
        compareRecursively: Boolean = true,
    ): FixationResult? =
        when (value) {
            is TvmTestDataCellValue -> {
                fixationForDataCell(scope, ref, value, compareRecursively = compareRecursively)
            }

            is TvmTestSliceValue -> {
                fixationForSlice(scope, ref, value, compareRecursively)
            }

            is TvmTestDictCellValue -> {
                fixationForDictCell(scope, ref, value)
            }

            is TvmTestBuilderValue -> {
                fixationForBuilder(scope, ref, value)
            }
        }

    private fun fixationForBuilder(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        value: TvmTestBuilderValue,
    ): FixationResult? {
        require(ref is UConcreteHeapRef) {
            "Unexpected non-concrete builder ref $ref"
        }

        val cellRef = scope.builderToCell(ref)
        return fixationForDataCell(scope, cellRef, value.endCell())
    }

    private fun fixationForSlice(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        value: TvmTestSliceValue,
        compareRecursively: Boolean = true,
    ): FixationResult? =
        with(ctx) {
            val modelRef = resolver.eval(ref) as UConcreteHeapRef

            val dataPosSymbolic =
                scope.calcOnState {
                    fieldManagers.cellDataLengthFieldManager.readSliceDataPos(this, ref)
                }
            val refPosSymbolic =
                scope.calcOnState {
                    memory.readField(ref, TvmContext.sliceRefPosField, sizeSort)
                }
            val cellRef = scope.calcOnState { memory.readField(ref, TvmContext.sliceCellField, addressSort) }

            val tlbStack =
                scope.calcOnState {
                    dataCellInfoStorage.sliceMapper.getTlbStack(modelRef)
                }

            val truncatedCell = truncateSliceCell(value)

            if (tlbStack != null &&
                !tlbStack.lastFrameIsUnknownWithOffset() &&
                (truncatedCell.data.isNotEmpty() || truncatedCell.refs.isNotEmpty())
            ) {
                val cellLength =
                    scope.calcOnState {
                        fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, cellRef)
                    }
                val symbolicDataLength =
                    mkSizeSubExpr(
                        cellLength,
                        dataPosSymbolic,
                    )

                val modelReadResult = readInModelFromTlbFields(cellRef, resolver, tlbStack, symbolicDataLength)
                val hashFixation =
                    fixateHashesIfPresentInExpr(scope, modelReadResult.guard)
                        ?: return null
                val children =
                    modelReadResult.missedSlices.map { (ref, value) ->
                        fixation(scope, ref, value, compareRecursively = compareRecursively)
                            ?: return@with null
                    }

                if (modelReadResult.data != truncatedCell.data) {
                    error("Inconsistent data read from the model")
                }

                val refs = truncatedCell.refs

                val restFixation =
                    fixationForDataCell(
                        scope,
                        cellRef,
                        TvmTestDataCellValue(data = "", refs),
                        dataOffset = cellLength,
                        refPosSymbolic,
                        compareRecursively = compareRecursively,
                    ) ?: return null

                return children.fold(fixationOfConstraint(modelReadResult.guard)) { acc, child -> acc and child } and
                    restFixation and fixationOfConstraint(ref eq modelRef) and
                    fixationOfConstraint(resolver.eval(cellRef) eq cellRef) and hashFixation
            }

            val cellFixation =
                fixationForDataCell(
                    scope,
                    cellRef,
                    truncateSliceCell(value),
                    dataPosSymbolic,
                    refPosSymbolic,
                ) ?: return null

            fixationOfConstraint(ref eq modelRef) and cellFixation
        }

    private fun fixateHashesIfPresentInExpr(
        scope: TvmStepScopeManager,
        expr: UExpr<*>,
    ): FixationResult? {
        val hashCollector = HashCollector(ctx)
        hashCollector.apply(expr)
        val foundHashes = hashCollector.collectedHashes
        var result = FixationResult.EMPTY
        for (foundHash in foundHashes) {
            scope.calcOnState {
                if (foundHash !in this.fixatedHashes) {
                    this.fixatedHashes = this.fixatedHashes.add(foundHash)
                    val hashedRef =
                        ctx.mkConcreteHeapRef(
                            this.refToHash
                                .toList()
                                .single { it.second == foundHash }
                                .first,
                        )
                    result = result and (fixation(scope, hashedRef) ?: return@calcOnState null)
                }
            } ?: return null
        }
        return result
    }

    private fun fixationForDataCell(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        value: TvmTestDataCellValue,
        dataOffset: UExpr<TvmSizeSort> = ctx.zeroSizeExpr,
        refsOffset: UExpr<TvmSizeSort> = ctx.zeroSizeExpr,
        compareRecursively: Boolean = true,
    ): FixationResult? =
        with(ctx) {
            var result = FixationResult.EMPTY
            if (compareRecursively) {
                value.refs.forEachIndexed { index, child ->
                    val childRef =
                        scope.calcOnState { readCellRef(ref, mkSizeAddExpr(mkSizeExpr(index), refsOffset)) }
                    result = result and (fixation(scope, childRef, child) ?: return@with null)
                }

                val symbolicRefNumber =
                    scope.calcOnState {
                        mkSizeSubExpr(
                            fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, ref),
                            refsOffset,
                        )
                    }
                result = result and fixationOf(symbolicRefNumber, mkSizeExpr(value.refs.size))
            }

            if (!structuralConstraintsOnly) {
                val symbolicDataLength =
                    scope.calcOnState {
                        mkSizeSubExpr(
                            fieldManagers.cellDataLengthFieldManager.readCellDataLength(this, ref),
                            dataOffset,
                        )
                    }

                if (value.data.isNotEmpty()) {
                    val label = resolver.hasDataCellLabel(ref)
                    if (label != null && (dataOffset eq zeroSizeExpr).isTrue) {
                        val modelReadResult = readInModelFromTlbFields(ref, resolver, label.dataCellStructure)
                        val children =
                            modelReadResult.missedSlices.map { (ref, value) ->
                                fixation(scope, ref, value, compareRecursively = compareRecursively)
                                    ?: return@with null
                            }

                        val hashFixation =
                            fixateHashesIfPresentInExpr(scope, modelReadResult.guard)
                                ?: return@with null
                        result =
                            children.fold(result and hashFixation and fixationOfConstraint(modelReadResult.guard)) {
                                acc,
                                child,
                                ->
                                acc and child
                            }
                    } else {
                        val symbolicData =
                            scope.preloadDataBitsFromCellWithoutChecks(ref, dataOffset, value.data.length)
                                ?: return@with null

                        val hashFixation =
                            fixateHashesIfPresentInExpr(scope, symbolicData)
                                ?: return@with null
                        val concreteData = mkBv(BigInteger(value.data, 2), value.data.length.toUInt())
                        result = result and fixationOf(symbolicData, concreteData) and hashFixation
                    }
                }

                result = result and fixationOf(symbolicDataLength, mkSizeExpr(value.data.length))
            }

            val isExotic = scope.calcOnState { fieldManagers.cellExoticFieldManager.readCellIsExotic(this, ref) }
            result and fixationOf(isExotic, mkBool(value.isExotic))
        }

    private fun fixationForDictCell(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        value: TvmTestDictCellValue,
    ): FixationResult? =
        with(ctx) {
            val keyLength =
                scope.calcOnState {
                    memory.readField(ref, TvmContext.dictKeyLengthField, sizeSort)
                }
            var result = fixationOf(keyLength, mkSizeExpr(value.keyLength))

            val model = resolver.model
            val modelRef = model.eval(ref) as UConcreteHeapRef

            result = result and fixationOfConstraint(ref eq modelRef)

            val dictId = DictId(value.keyLength)
            val keySort = mkBvSort(value.keyLength.toUInt())

            val isInput = scope.calcOnState { inputDictionaryStorage.hasInputDictEntryAtRef(modelRef) }
            val entries =
                if (!isInput) {
                    fixateAllocatedDictEntries(scope, modelRef, dictId, keySort, ref, value)
                } else {
                    val inputDict =
                        scope.calcOnState {
                            val inputDict =
                                inputDictionaryStorage.memory[modelRef]
                                    ?: error("Input dict not found")
                            inputDict
                        }
                    fixateInputDictEntries(scope, inputDict, modelRef, dictId, value)
                }
            result and (entries ?: return@with null)
        }

    private fun TvmContext.fixateInputDictEntries(
        scope: TvmStepScopeManager,
        inputDict: InputDict,
        ref: UHeapRef,
        dictId: DictId,
        value: TvmTestDictCellValue,
    ): FixationResult? {
        val model = resolver.model
        val beforeFixRootInfo =
            scope.calcOnState { inputDictionaryStorage.getRootInfoByIdOrThrow(inputDict.rootInputDictId) }
        val keyEntries = inputDict.getCurrentlyDiscoveredKeys(ctx, beforeFixRootInfo)
        // `cs` (first arg) is discarded as the conditions are trivially true
        val (_, quantifiers) =
            beforeFixRootInfo.addLazyUniversalConstraint(
                ctx,
                EqualToOneOf(keyEntries, inputDict.modifications),
            )
        val afterFixRootInfo = beforeFixRootInfo.copy(lazyUniversalQuantifierConstraints = quantifiers)
        scope.calcOnState {
            inputDictionaryStorage.updateRootInputDictionary(
                inputDict.rootInputDictId,
                afterFixRootInfo,
            )
        }
        var result = FixationResult.EMPTY
        for ((key, condition) in keyEntries) {
            val entryValue =
                scope.calcOnState {
                    dictGetValue(ref, dictId, key.expr)
                }

            val concreteKey = TvmTestIntegerValue(model.eval(key.expr).bigIntValue())

            result = result and fixationOf(key.expr, model.eval(key.expr))

            val concreteValue = value.entries[concreteKey]
            result =
                if (concreteValue == null) {
                    result and condition.not()
                } else {
                    val valueFixation =
                        fixation(scope, entryValue, concreteValue)
                            ?: return null
                    result and condition and valueFixation
                }
        }
        return result
    }

    private fun TvmContext.fixateAllocatedDictEntries(
        scope: TvmStepScopeManager,
        modelRef: UConcreteHeapRef,
        dictId: DictId,
        keySort: KBvSort,
        ref: UHeapRef,
        value: TvmTestDictCellValue,
    ): FixationResult? {
        val model = resolver.model
        var result = FixationResult.EMPTY
        val entries =
            scope.calcOnState {
                dictKeyEntries(model, memory, modelRef, dictId, keySort)
            }

        entries.forEach { entry ->
            val key = entry.setElement
            val keyContains =
                scope.calcOnState {
                    allocatedDictContainsKey(ref, dictId, key)
                }
            val entryValue =
                scope.calcOnState {
                    dictGetValue(ref, dictId, key)
                }

            val concreteKey = TvmTestIntegerValue(model.eval(key).bigIntValue())

            result = result and fixationOf(key, model.eval(key))

            val concreteValue = value.entries[concreteKey]
            result =
                if (concreteValue == null) {
                    result and keyContains.not()
                } else {
                    val valueFixation =
                        fixation(scope, entryValue, concreteValue)
                            ?: return null
                    result and keyContains and valueFixation
                }
        }
        return result
    }
}
