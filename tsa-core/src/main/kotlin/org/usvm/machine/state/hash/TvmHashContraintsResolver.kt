package org.usvm.machine.state.hash

import io.ksmt.expr.KBitVecValue
import io.ksmt.expr.KBvAndExpr
import io.ksmt.expr.KBvOrExpr
import io.ksmt.expr.KBvZeroExtensionExpr
import io.ksmt.expr.KEqExpr
import io.ksmt.expr.KExpr
import io.ksmt.expr.transformer.KNonRecursiveTransformerBase
import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KBvSort
import io.ksmt.utils.uncheckedCast
import mu.KLogging
import org.usvm.UAddressSort
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UIteExpr
import org.usvm.USort
import org.usvm.api.readField
import org.usvm.collection.set.primitive.setEntries
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.forkblacklists.UForkBlackList
import org.usvm.isAllocated
import org.usvm.isFalse
import org.usvm.machine.SizeExpr
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmContext.Companion.tctx
import org.usvm.machine.TvmStepScopeManager
import org.usvm.machine.intblast.TvmMultiplication
import org.usvm.machine.intblast.TvmSignedDivision
import org.usvm.machine.intblast.TvmSignedModulo
import org.usvm.machine.intblast.TvmTransformer
import org.usvm.machine.state.DictId
import org.usvm.machine.state.DictKeyInfo
import org.usvm.machine.state.TsaAccountIdSymbol
import org.usvm.machine.state.TvmPathConstraints
import org.usvm.machine.state.TvmState
import org.usvm.machine.state.allocatedDictContainsKey
import org.usvm.machine.state.assertBuilderType
import org.usvm.machine.state.assertDataCellType
import org.usvm.machine.state.dictGetValue
import org.usvm.machine.state.extractFullCellIfItIsConcrete
import org.usvm.machine.state.getSliceRemainingBitsCount
import org.usvm.machine.state.getSliceRemainingRefsCount
import org.usvm.machine.state.killCurrentState
import org.usvm.machine.state.makeCellToSliceTlbNoFork
import org.usvm.machine.state.mockCellDepth
import org.usvm.machine.state.mockHash
import org.usvm.machine.state.preloadDataBitsFromCellWithoutChecks
import org.usvm.machine.state.readCellDataLength
import org.usvm.machine.state.readCellRef
import org.usvm.machine.state.readCellRefsCount
import org.usvm.machine.state.readSliceCell
import org.usvm.machine.state.readSliceDataPos
import org.usvm.machine.state.readSliceRefPos
import org.usvm.machine.state.sliceLoadRefNoForkNoUnderflowCHeck
import org.usvm.machine.state.slicesDataBitsAreEqual
import org.usvm.machine.types.TvmBuilderType
import org.usvm.machine.types.TvmDataCellType
import org.usvm.machine.types.TvmDictCellType
import org.usvm.machine.types.TvmSliceType
import org.usvm.machine.types.TvmType
import org.usvm.machine.types.asCellRef
import org.usvm.machine.types.getPossibleTypes
import org.usvm.mkSizeAddExpr
import org.usvm.mkSizeExpr
import org.usvm.sizeSort
import org.usvm.solver.UUnsatResult
import org.usvm.test.resolver.TvmTestBuilderValue
import org.usvm.test.resolver.TvmTestDataCellValue
import org.usvm.test.resolver.TvmTestDictCellValue
import org.usvm.test.resolver.TvmTestReferenceValue
import org.usvm.test.resolver.TvmTestSliceValue
import org.usvm.test.resolver.TvmTestStateResolver
import org.usvm.utils.groupIntoParts
import org.usvm.utils.intValueOrNull

class TvmHashConstraintsResolver(
    val scope: TvmStepScopeManager,
) {
    companion object {
        private val logger = object : KLogging() {}.logger
    }

    fun generateNewPathConstraints(): TvmPathConstraints? {
        val state = scope.calcOnState { this }
        val transformer = HashEqualityTransformer(scope.ctx, scope, state)

        var changed = false
        val transformedConstraints =
            state.pathConstraints.tvmConstraintsSequence().toList().map { expr ->
                transformer.apply(expr).also {
                    if (transformer.stateWasKilled) {
                        scope.killCurrentState()
                        return null
                    }
                    if (it != expr) {
                        changed = true
                    }
                }
            }

        if (!changed) {
            return state.pathConstraints
        }

        val pathConstraints =
            TvmPathConstraints(
                scope.ctx,
                MutabilityOwnership(),
                tvmSoftConstraints = state.pathConstraints.tvmSoftConstraints,
                typeConstraints = state.pathConstraints.typeConstraints,
            )
        transformedConstraints.forEach {
            pathConstraints += it
        }

        return pathConstraints
    }

    class HashEqualityTransformer(
        override val ctx: TvmContext,
        val scope: TvmStepScopeManager,
        val state: TvmState,
    ) : DefaultUExprTransformer(ctx),
        TvmTransformer {
        var stateWasKilled: Boolean = false

        override fun <Sort : KBvSort> transform(expr: KBvOrExpr<Sort>): UExpr<Sort> =
            transformExprAfterTransformed(expr, expr.arg0, expr.arg1) { l, r ->
                with(ctx.tctx()) {
                    val groups = groupIntoParts(l.uncheckedCast(), r.uncheckedCast())
                    if (groups != null && groups.size > 1) {
                        val propagated = groups.map { mkBvOrExpr(it.first, it.second) }
                        return propagated.reduce { acc, expr -> mkBvConcatExpr(acc, expr) }.uncheckedCast()
                    }
                    mkBvOrExpr(l, r)
                }
            }

        override fun <Sort : KBvSort> transform(expr: KBvAndExpr<Sort>): UExpr<Sort> =
            transformExprAfterTransformed(expr, expr.arg0, expr.arg1) { l, r ->
                with(ctx.tctx()) {
                    val groups = groupIntoParts(l.uncheckedCast(), r.uncheckedCast())
                    if (groups != null && groups.size > 1) {
                        val propagated = groups.map { mkBvAndExpr(it.first, it.second) }
                        return propagated.reduce { acc, expr -> mkBvConcatExpr(acc, expr) }.uncheckedCast()
                    }
                    mkBvAndExpr(l, r)
                }
            }

        private fun isDict(ref: UConcreteHeapRef): Boolean =
            state.getPossibleTypes(ref).singleOrNull() == TvmDictCellType

        private fun compareAllocatedDicts(
            lhs: UConcreteHeapRef,
            rhs: UConcreteHeapRef,
        ): UBoolExpr? =
            with(ctx) {
                if (!isDict(lhs) || !isDict(rhs)) return null
                if (lhs == rhs) return trueExpr
                if (!lhs.isAllocated ||
                    !rhs.isAllocated ||
                    state.inputDictionaryStorage.hasInputDictEntryAtRef(lhs) ||
                    state.inputDictionaryStorage.hasInputDictEntryAtRef(rhs)
                ) {
                    return null
                }

                val lhsWidth = state.memory.readField(lhs, TvmContext.dictKeyLengthField, sizeSort).intValueOrNull
                val rhsWidth = state.memory.readField(rhs, TvmContext.dictKeyLengthField, sizeSort).intValueOrNull
                if (lhsWidth == null || lhsWidth != rhsWidth || lhsWidth !in 1..TvmContext.MAX_DATA_LENGTH) return null

                val dictId = DictId(lhsWidth)
                val keySort = mkBvSort(lhsWidth.toUInt())
                val lhsEntries = state.memory.setEntries(lhs, dictId, keySort, DictKeyInfo)
                val rhsEntries = state.memory.setEntries(rhs, dictId, keySort, DictKeyInfo)
                if (lhsEntries.isInput || rhsEntries.isInput) return null

                val keys = (lhsEntries.entries + rhsEntries.entries).map { it.setElement }.distinct()
                val conditions = mutableListOf<UBoolExpr>()
                for (key in keys) {
                    val lhsContains = state.allocatedDictContainsKey(lhs, dictId, key)
                    val rhsContains = state.allocatedDictContainsKey(rhs, dictId, key)
                    conditions += mkEq(lhsContains, rhsContains)
                    val presentOnBoth = mkAnd(lhsContains, rhsContains)
                    if (!presentOnBoth.isFalse) {
                        val lhsValue = state.dictGetValue(lhs, dictId, key)
                        val rhsValue = state.dictGetValue(rhs, dictId, key)
                        conditions += compareDictValuesWhenPresent(lhsValue, rhsValue, presentOnBoth) ?: return null
                    }
                }
                mkAnd(conditions)
            }

        private fun compareDictValuesWhenPresent(
            lhs: UHeapRef,
            rhs: UHeapRef,
            bothPresent: UBoolExpr,
        ): UBoolExpr? =
            with(ctx) {
                val conditions = mutableListOf<UBoolExpr>()
                val unsupported = mutableListOf<UBoolExpr>()

                fun compare(
                    left: UHeapRef,
                    right: UHeapRef,
                    guard: UBoolExpr,
                ) {
                    if (guard.isFalse || left == right || stateWasKilled) return
                    when {
                        left is UIteExpr<UAddressSort> -> {
                            compare(left.trueBranch, right, mkAnd(guard, left.condition))
                            compare(left.falseBranch, right, mkAnd(guard, mkNot(left.condition)))
                        }
                        right is UIteExpr<UAddressSort> -> {
                            compare(left, right.trueBranch, mkAnd(guard, right.condition))
                            compare(left, right.falseBranch, mkAnd(guard, mkNot(right.condition)))
                        }
                        else -> {
                            val equal = compareDictValues(left, right)
                            if (equal == null) unsupported += guard else conditions += mkImplies(guard, equal)
                        }
                    }
                }

                compare(lhs, rhs, bothPresent)
                if (stateWasKilled) return null
                if (unsupported.isNotEmpty()) {
                    // A dictionary read may include a default value for keys that are absent.
                    val constraints = state.pathConstraints.clone()
                    constraints += mkOr(unsupported)
                    if (solver<TvmType>().check(constraints) !is UUnsatResult) return null
                }
                mkAnd(conditions)
            }

        private fun compareDictValues(
            lhs: UHeapRef,
            rhs: UHeapRef,
        ): UBoolExpr? =
            with(ctx) {
                val lhsCell = state.readSliceCell(lhs) as? UConcreteHeapRef ?: return null
                val rhsCell = state.readSliceCell(rhs) as? UConcreteHeapRef ?: return null
                if (isDict(lhsCell) || isDict(rhsCell)) return null
                val lhsRefs = state.getSliceRemainingRefsCount(lhs).intValueOrNull ?: return null
                val rhsRefs = state.getSliceRemainingRefsCount(rhs).intValueOrNull ?: return null
                if (lhsRefs != rhsRefs) return falseExpr
                val bitsEqual =
                    scope.slicesDataBitsAreEqual(lhs, rhs) ?: run {
                        stateWasKilled = true
                        return null
                    }
                if (bitsEqual.isFalse || lhsRefs == 0) return bitsEqual

                val conditions = mutableListOf(bitsEqual)
                for (idx in 0..<lhsRefs) {
                    val left = state.readCellRef(lhsCell, mkSizeAddExpr(state.readSliceRefPos(lhs), mkSizeExpr(idx)))
                    val right = state.readCellRef(rhsCell, mkSizeAddExpr(state.readSliceRefPos(rhs), mkSizeExpr(idx)))
                    if (left == right) continue
                    if (left !is UConcreteHeapRef ||
                        right !is UConcreteHeapRef ||
                        !left.isAllocated ||
                        !right.isAllocated
                    ) {
                        return null
                    }
                    conditions += compareChildCells(left, right) ?: return null
                }
                mkAnd(conditions)
            }

        private fun compareChildCells(
            lhs: UConcreteHeapRef,
            rhs: UConcreteHeapRef,
        ): UBoolExpr? {
            if (lhs == rhs) return ctx.trueExpr
            if (isDict(lhs) || isDict(rhs)) return compareAllocatedDicts(lhs, rhs)
            val lhsRefs = state.readCellRefsCount(lhs.asCellRef()).intValueOrNull
            val rhsRefs = state.readCellRefsCount(rhs.asCellRef()).intValueOrNull
            return when {
                lhsRefs != null -> transformToCellEquality(lhs, rhs)
                rhsRefs != null -> transformToCellEquality(rhs, lhs)
                else -> null
            }
        }

        private fun transformToCellEquality(
            fullyConcreteRef: UConcreteHeapRef,
            refToFixate: UConcreteHeapRef,
        ): UBoolExpr? {
            if (fullyConcreteRef == refToFixate) {
                return ctx.trueExpr
            }

            if (isDict(fullyConcreteRef) ||
                isDict(refToFixate)
            ) {
                return compareAllocatedDicts(fullyConcreteRef, refToFixate)
            }

            val possibleLhsTypes = state.getPossibleTypes(fullyConcreteRef).toList()
            val possibleRhsTypes = state.getPossibleTypes(refToFixate).toList()

            // TODO: consider the case where a either ref could be a slice
            val okTypes =
                (TvmDataCellType in possibleLhsTypes || TvmBuilderType in possibleLhsTypes) &&
                    (TvmDataCellType in possibleRhsTypes || TvmBuilderType in possibleRhsTypes)
            if (!okTypes) {
                return null
            }

            val resolver = TvmTestStateResolver(ctx, state.tvmModels.first(), state)
            val value =
                resolver
                    .resolveRef(fullyConcreteRef)
                    .convertToCellValuePreservingHash()
                    ?: error("Unexpected resolver value")

            assertTypeCellOrBuilderType(fullyConcreteRef)
            assertTypeCellOrBuilderType(refToFixate)

            var slice1 = makeCellToSliceTlbNoFork(scope, fullyConcreteRef)
            var slice2 = makeCellToSliceTlbNoFork(scope, refToFixate)

            var result =
                scope.slicesDataBitsAreEqual(slice1, slice2)
                    ?: run {
                        stateWasKilled = true
                        return null
                    }

            result = ctx.mkAnd(result, exoticFieldsAreEqual(fullyConcreteRef, refToFixate))

            val refs =
                scope.calcOnState {
                    fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, refToFixate)
                }

            result = ctx.mkAnd(result, ctx.mkEq(refs, ctx.mkSizeExpr(value.refs.size)))

            for (idx in 0..<value.refs.size) {
                val (newSlice1, ref1) =
                    sliceLoadRefNoForkNoUnderflowCHeck(scope, slice1)
                        ?: run {
                            stateWasKilled = true
                            return null
                        }
                val (newSlice2, ref2) =
                    sliceLoadRefNoForkNoUnderflowCHeck(scope, slice2)
                        ?: run {
                            stateWasKilled = true
                            return null
                        }

                if (ref1.value !is UConcreteHeapRef || ref2.value !is UConcreteHeapRef) {
                    return null
                }

                if (newSlice1 !is UConcreteHeapRef || newSlice2 !is UConcreteHeapRef) {
                    return null
                }

                val childCond =
                    transformToCellEquality(ref1.value, ref2.value)
                        ?: return null

                result = ctx.mkAnd(result, childCond)

                slice1 = newSlice1
                slice2 = newSlice2
            }

            return result
        }

        private fun TvmTestReferenceValue.convertToCellValuePreservingHash(): TvmTestDataCellValue? {
            return when (this) {
                is TvmTestBuilderValue -> {
                    TvmTestDataCellValue(
                        data = this.data,
                        refs = this.refs.map { it.convertToCellValuePreservingHash() ?: return null },
                    )
                }

                is TvmTestDataCellValue -> {
                    this
                }

                is TvmTestDictCellValue -> {
                    null
                }

                is TvmTestSliceValue -> {
                    null
                }
            }
        }

        private fun exoticFieldsAreEqual(
            ref1: UConcreteHeapRef,
            ref2: UConcreteHeapRef,
        ): UBoolExpr =
            with(ctx) {
                val exotic1 = state.fieldManagers.cellExoticFieldManager.readCellIsExotic(state, ref1)
                val exotic2 = state.fieldManagers.cellExoticFieldManager.readCellIsExotic(state, ref2)
                mkEq(exotic1, exotic2)
            }

        private fun assertTypeCellOrBuilderType(fullyConcreteRef: UConcreteHeapRef) {
            if (TvmDataCellType in state.getPossibleTypes(fullyConcreteRef)) {
                scope.assertDataCellType(fullyConcreteRef)
                    ?: error("Unexpected unsat")
            } else if (TvmBuilderType in state.getPossibleTypes(fullyConcreteRef)) {
                scope.assertBuilderType(fullyConcreteRef)
                    ?: error("Unexpected unsat")
            }
        }

        private fun transformToCellEqualityWhenOneRefsLengthIsConcrete(
            withConcreteRefsLength: UConcreteHeapRef,
            rhsCell: UConcreteHeapRef,
        ): UBoolExpr? {
            if (withConcreteRefsLength == rhsCell) {
                return ctx.trueExpr
            }

            val possibleLhsTypes = state.getPossibleTypes(withConcreteRefsLength).toList()
            val possibleRhsTypes = state.getPossibleTypes(rhsCell).toList()

            val okTypes =
                (TvmDataCellType in possibleRhsTypes || TvmBuilderType in possibleRhsTypes) &&
                    (TvmDataCellType in possibleLhsTypes || TvmBuilderType in possibleLhsTypes)
            if (!okTypes) {
                return null
            }
            val lhsRefsCount =
                state.readCellRefsCount(withConcreteRefsLength.asCellRef()).intValueOrNull
                    ?: return null

            assertTypeCellOrBuilderType(withConcreteRefsLength)
            assertTypeCellOrBuilderType(rhsCell)

            var slice1 = makeCellToSliceTlbNoFork(scope, withConcreteRefsLength)
            var slice2 = makeCellToSliceTlbNoFork(scope, rhsCell)

            val result = mutableListOf<UBoolExpr>()
            result.add(
                scope.slicesDataBitsAreEqual(slice1, slice2)
                    ?: run {
                        stateWasKilled = true
                        return null
                    },
            )
            result.add(exoticFieldsAreEqual(withConcreteRefsLength, rhsCell))

            val rhsRefsCount =
                scope.calcOnState {
                    fieldManagers.cellRefsLengthFieldManager.readCellRefLength(this, rhsCell)
                }

            result.add(ctx.mkEq(rhsRefsCount, ctx.mkSizeExpr(lhsRefsCount)))

            for (idx in 0..<lhsRefsCount) {
                val (newSlice1, ref1) =
                    sliceLoadRefNoForkNoUnderflowCHeck(scope, slice1)
                        ?: run {
                            stateWasKilled = true
                            return null
                        }
                val (newSlice2, ref2) =
                    sliceLoadRefNoForkNoUnderflowCHeck(scope, slice2)
                        ?: run {
                            stateWasKilled = true
                            return null
                        }

                if (ref1.value !is UConcreteHeapRef || ref2.value !is UConcreteHeapRef) {
                    return null
                }

                if (newSlice1 !is UConcreteHeapRef || newSlice2 !is UConcreteHeapRef) {
                    return null
                }
                result.add(compareChildCells(ref1.value, ref2.value) ?: return null)

                slice1 = newSlice1
                slice2 = newSlice2
            }

            return ctx.mkAnd(result)
        }

        /**
         * - `TsaAccountId == hash -> isStateInit && (boundStateInitHash == hash)`
         * - `TsaAccountId == constValue -> !isStateInit && (symbolicAccountId == constValue)`.
         * - otherwise -> leave as is (will be rewritten in the translator)
         */
        private fun tryRewriteEqualityWithTsaAccountId(
            l: UExpr<*>,
            r: UExpr<*>,
        ): UBoolExpr? {
            val (accountId, other) =
                if (l is TsaAccountIdSymbol) {
                    l to r
                } else if (r is TsaAccountIdSymbol) {
                    r to l
                } else {
                    return null
                }
            // not null iff other is hash
            val rewrittenHashEquality =
                tryRewriteSha256HashEquality(accountId.boundStateInitHash, other)
                    ?: tryRewriteHashEquality(accountId.boundStateInitHash, other)
            return with(ctx) {
                if (rewrittenHashEquality != null) {
                    accountId.isStateInit and rewrittenHashEquality
                } else if (other is KBitVecValue<*>) {
                    mkNot(accountId.isStateInit) and mkEq(accountId.symbolicAccountId, other.uncheckedCast())
                } else {
                    null
                }
            }
        }

        private val sha256SymbolToAddress by lazy {
            state.refToSha256.entries.associate { (address, sha256) ->
                require(sha256 is KBvZeroExtensionExpr)
                sha256.value to address
            }
        }

        private fun findSha256Ref(expr: UExpr<*>): UConcreteHeapRef? =
            sha256SymbolToAddress[expr]?.let { ctx.mkConcreteHeapRef(it) }

        /**
         * See https://docs.ton.org/foundations/serialization/cells#standard-cell-representation-and-its-hash
         */
        private fun buildLevelZeroCellRepresentation(cell: UConcreteHeapRef): UExpr<KBvSort>? =
            with(ctx) {
                if (TvmDataCellType !in state.getPossibleTypes(cell)) {
                    return null
                }
                // if we cannot assert, just skip
                val safeScope =
                    TvmStepScopeManager(
                        scope.calcOnState { this },
                        UForkBlackList.createDefault(),
                        false,
                    )

                // if we are here, the hash-to-sha256 comparison was created, which we can assume is authorization
                // and thus is not related to dictionaries, so we can assert the data cell type
                safeScope.assertDataCellType(cell)
                    ?: return null
                val dataBits =
                    state.readCellDataLength(cell).intValueOrNull
                        ?: return null
                val refsCount =
                    state.readCellRefsCount(cell.asCellRef()).intValueOrNull
                        ?: return null
                val data =
                    if (dataBits == 0) {
                        null
                    } else {
                        scope.preloadDataBitsFromCellWithoutChecks(cell, mkSizeExpr(0), dataBits)
                            ?: run {
                                stateWasKilled = true
                                return null
                            }
                    }
                val frontPaddedData =
                    if (dataBits % 8 == 0) {
                        data
                    } else {
                        requireNotNull(data)
                        val paddingBits = 8 - dataBits % 8
                        mkBvConcatExpr(data, mkBv(1 shl (paddingBits - 1), paddingBits.toUInt()))
                    }
                val parts = mutableListOf<UExpr<KBvSort>>()
                parts += mkBv(refsCount, 8u) // from documentation: r + 8 * s + 32 * l = r by our non-exotic assumptions
                parts += mkBv(dataBits / 8 + (dataBits + 7) / 8, 8u)
                frontPaddedData?.let { parts += it }

                val children = mutableListOf<UHeapRef>()
                repeat(refsCount) { idx ->
                    val child = state.readCellRef(cell, mkSizeExpr(idx))
                    children += child
                    parts += mkBvExtractExpr(high = 15, low = 0, value = state.mockCellDepth(child))
                }
                children.forEach { child ->
                    parts += mkBvExtractExpr(high = 255, low = 0, value = state.mockHash(child))
                }
                parts.reduce(::mkBvConcatExpr)
            }

        /**
         * @return string and its length
         */
        private fun readSha256InputString(
            sha256Ref: UConcreteHeapRef,
            expectedBits: Int,
        ): Pair<UExpr<UBvSort>, SizeExpr>? {
            val possibleTypes = state.getPossibleTypes(sha256Ref).toSet()
            val (cell, offset, remainingBits) =
                if (TvmSliceType in possibleTypes) {
                    Triple(
                        state.readSliceCell(sha256Ref),
                        state.readSliceDataPos(sha256Ref),
                        state.getSliceRemainingBitsCount(sha256Ref),
                    )
                } else if (TvmBuilderType in possibleTypes) {
                    Triple(sha256Ref, ctx.mkSizeExpr(0), state.readCellDataLength(sha256Ref))
                } else {
                    return null
                }
            val input =
                scope.preloadDataBitsFromCellWithoutChecks(cell, offset, expectedBits)
                    ?: run {
                        stateWasKilled = true
                        return null
                    }
            return input to remainingBits
        }

        private fun tryRewriteSha256HashEquality(
            l: UExpr<*>,
            r: UExpr<*>,
        ): UBoolExpr? {
            val (sha256Ref, hash) =
                findSha256Ref(l)?.let { it to (r as? TvmHashSymbol) }
                    ?: findSha256Ref(r)?.let { it to (l as? TvmHashSymbol) }
                    ?: return null
            hash ?: return null
            val representation =
                buildLevelZeroCellRepresentation(hash.ref)
                    ?: return null
            val representationBits = representation.sort.sizeBits.toInt()
            // a single slice or builder cannot hold the representation, so sha256 of it cannot be this hash
            if (representationBits > TvmContext.MAX_DATA_LENGTH) {
                return ctx.falseExpr
            }
            val (input, inputLength) =
                readSha256InputString(sha256Ref, representationBits)
                    ?: return null
            return with(ctx) {
                val isOrdinaryCell = mkNot(state.fieldManagers.cellExoticFieldManager.readCellIsExotic(state, hash.ref))
                val lengthCondition = inputLength eq mkSizeExpr(representationBits)
                mkAnd(isOrdinaryCell, lengthCondition, mkEq(input, representation))
            }
        }

        private fun tryRewriteHashEquality(
            l: UExpr<*>,
            r: UExpr<*>,
        ): UBoolExpr? {
            if (l is TvmHashSymbol && r is TvmHashSymbol) {
                logger.debug("Hash equality in path constraints")
                if (isDict(l.ref) || isDict(r.ref)) return compareAllocatedDicts(l.ref, r.ref)
                val possibleLhsTypes = state.getPossibleTypes(l.ref).toList()
                val possibleRhsTypes = state.getPossibleTypes(r.ref).toList()
                if ((TvmDataCellType in possibleLhsTypes || TvmBuilderType in possibleLhsTypes) &&
                    (TvmDataCellType in possibleRhsTypes || TvmBuilderType in possibleRhsTypes)
                ) {
                    val lhsValue = state.extractFullCellIfItIsConcrete(l.ref)
                    val rhsValue = state.extractFullCellIfItIsConcrete(r.ref)
                    if (lhsValue != null) {
                        return transformToCellEquality(l.ref, r.ref)?.also {
                            logger.debug("Transformed to cell equality")
                        }
                    }
                    if (rhsValue != null) {
                        return transformToCellEquality(r.ref, l.ref)?.also {
                            logger.debug("Transformed to cell equality")
                        }
                    }
                    val lhsRefs = state.readCellRefsCount(l.ref.asCellRef()).intValueOrNull
                    val rhsRefs = state.readCellRefsCount(r.ref.asCellRef()).intValueOrNull
                    if (lhsRefs != null) {
                        return transformToCellEqualityWhenOneRefsLengthIsConcrete(l.ref, r.ref)
                    } else if (rhsRefs != null) {
                        return transformToCellEqualityWhenOneRefsLengthIsConcrete(r.ref, l.ref)
                    }
                }
            }
            return null
        }

        override fun <T : USort> transform(expr: KEqExpr<T>): KExpr<KBoolSort> =
            transformExprAfterTransformed(expr, expr.lhs, expr.rhs) { l, r ->
                if (l.sort is KBvSort && r.sort is KBvSort) {
                    val groups = groupIntoParts(l.uncheckedCast(), r.uncheckedCast())
                    if (groups != null && groups.size > 1) {
                        val propagated =
                            groups.map {
                                tryRewriteEqualityWithTsaAccountId(it.first, it.second)
                                    ?: tryRewriteSha256HashEquality(it.first, it.second)
                                    ?: tryRewriteHashEquality(it.first, it.second)
                                    ?: ctx.mkEq(it.first, it.second)
                            }
                        return propagated
                            .reduce { acc, expr ->
                                ctx.mkAnd(acc, expr)
                            }.uncheckedCast()
                    }
                }

                tryRewriteEqualityWithTsaAccountId(l, r)
                    ?: tryRewriteSha256HashEquality(l, r)
                    ?: tryRewriteHashEquality(l, r)
                    ?: ctx.mkEq(l, r)
            }

        override fun <Sort : KBvSort> transform(expr: TvmSignedDivision<Sort>): UExpr<Sort> = transformDefault(expr)

        override fun <Sort : KBvSort> transform(expr: TvmMultiplication<Sort>): UExpr<Sort> = transformDefault(expr)

        override fun <Sort : KBvSort> transform(expr: TvmSignedModulo<Sort>): UExpr<Sort> = transformDefault(expr)

        override fun transform(expr: TvmSymbolicHashSymbol): UExpr<UBvSort> = expr

        override fun transform(expr: TvmConstantHashSymbol): UExpr<UBvSort> = expr

        override fun transform(expr: TsaAccountIdSymbol): UExpr<UBvSort> = expr
    }
}

fun <Sort : KBvSort> KNonRecursiveTransformerBase.transformDefault(expr: TvmSignedDivision<Sort>): KExpr<Sort> =
    transformExprAfterTransformed(expr, expr.lhs, expr.rhs) { newLhs, newRhs ->
        ctx.tctx().mkTvmSignedDiv(newLhs, newRhs, expr.rounding)
    }

fun <Sort : KBvSort> KNonRecursiveTransformerBase.transformDefault(expr: TvmMultiplication<Sort>): KExpr<Sort> =
    transformExprAfterTransformed(expr, expr.lhs, expr.rhs) { newLhs, newRhs ->
        ctx.tctx().mkTvmMul(newLhs, newRhs)
    }

fun <Sort : KBvSort> KNonRecursiveTransformerBase.transformDefault(expr: TvmSignedModulo<Sort>): KExpr<Sort> =
    transformExprAfterTransformed(expr, expr.lhs, expr.rhs) { newLhs, newRhs ->
        ctx.tctx().mkTvmSignedMod(newLhs, newRhs)
    }
