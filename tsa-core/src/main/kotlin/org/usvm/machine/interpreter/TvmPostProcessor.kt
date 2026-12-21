package org.usvm.machine.interpreter

import io.ksmt.expr.KBitVecValue
import io.ksmt.utils.BvUtils.toBigIntegerUnsigned
import io.ksmt.utils.uncheckedCast
import mu.KLogging
import org.ton.api.pk.PrivateKeyEd25519
import org.ton.bitstring.BitString
import org.ton.bitstring.toBitString
import org.ton.cell.Cell
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.forkblacklists.UForkBlackList
import org.usvm.isTrue
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmContext.TvmInt257Sort
import org.usvm.machine.TvmStepScopeManager
import org.usvm.machine.intblast.TvmBvTransformer
import org.usvm.machine.postprocess.FixationResult
import org.usvm.machine.postprocess.TvmFixationAsserter
import org.usvm.machine.postprocess.combine
import org.usvm.machine.postprocess.fixationOf
import org.usvm.machine.slicing.checkSliced
import org.usvm.machine.state.DataSizeInfo
import org.usvm.machine.state.TsaAccountIdSymbol
import org.usvm.machine.state.TvmSignatureCheck
import org.usvm.machine.state.TvmState
import org.usvm.machine.state.allocSliceFromCell
import org.usvm.machine.state.hash.DefaultUExprTransformer
import org.usvm.machine.state.hash.TvmConstantHashSymbol
import org.usvm.machine.state.hash.TvmHashConstraintsResolver
import org.usvm.machine.state.hash.TvmSymbolicHashSymbol
import org.usvm.machine.state.hash.calculateConcreteHash
import org.usvm.machine.state.messages.FwdFeeInfo
import org.usvm.machine.state.messages.calculateConcreteForwardFee
import org.usvm.machine.state.messages.calculateNumberOfBitsInUniqueCells
import org.usvm.machine.state.messages.calculateNumberOfCellRefsInUniqueCells
import org.usvm.machine.state.messages.calculateNumberOfUniqueCells
import org.usvm.machine.state.readCellRef
import org.usvm.machine.state.slicesDataBitsAreEqual
import org.usvm.machine.types.TvmType
import org.usvm.mkSizeExpr
import org.usvm.solver.USatResult
import org.usvm.test.resolver.TvmTestAuthValue
import org.usvm.test.resolver.TvmTestBuilderValue
import org.usvm.test.resolver.TvmTestCellValue
import org.usvm.test.resolver.TvmTestDataCellValue
import org.usvm.test.resolver.TvmTestIntegerValue
import org.usvm.test.resolver.TvmTestReferenceValue
import org.usvm.test.resolver.TvmTestSliceValue
import org.usvm.test.resolver.TvmTestStateResolver
import org.usvm.test.resolver.endCell
import org.usvm.test.resolver.toTvmCell
import org.usvm.test.resolver.transformTestCellIntoCell
import org.usvm.test.resolver.truncateSliceCell
import java.math.BigInteger
import java.security.MessageDigest
import kotlin.random.Random

class TvmPostProcessor(
    val ctx: TvmContext,
    private val random: Random = Random(0),
) {
    private val signatureKeySize = 32
    private val privateKey by lazy {
        PrivateKeyEd25519(Random(0).nextBytes(signatureKeySize))
    }
    private val publicKey by lazy { privateKey.publicKey() }
    private val publicKeyHex by lazy { publicKey.key.encodeHex() }

    companion object {
        private val logger = object : KLogging() {}.logger
    }

    fun postProcessState(state: TvmState): TvmState? =
        with(ctx) {
            // hack
            val oldIsExceptional = state.isExceptional
            state.isExceptional = false

            val scope =
                TvmStepScopeManager(
                    state,
                    UForkBlackList.createDefault(),
                    allowFailuresOnCurrentStep = true,
                )

            val hashEqualityTransformer = TvmHashConstraintsResolver(scope)
            val newPathConstraints =
                hashEqualityTransformer.generateNewPathConstraints()
                    ?: run {
                        logger.debug("Death in hashEqualityTransformer")
                        return null
                    }
            if (newPathConstraints != state.pathConstraints) {
                if (newPathConstraints.isFalse) {
                    logger.debug("Contradicting constraints after hashEqualityTransformer")
                    return null
                }
                val someCurrentModel = state.tvmModels.first()
                val violatedConstraints =
                    newPathConstraints
                        .tvmConstraintsSequence()
                        .filterNot { someCurrentModel.eval(it).isTrue }
                        .toList()
                val newModel =
                    if (violatedConstraints.isEmpty()) {
                        someCurrentModel
                    } else {
                        // the model satisfies all the other constraints, so only the slice of the violated ones is solved
                        val solverResult =
                            newPathConstraints.checkSliced(ctx, someCurrentModel, violatedConstraints) { query, _ ->
                                solver<TvmType>().check(query)
                            }
                        (solverResult as? USatResult)?.model
                            ?: run {
                                logger.debug {
                                    "Cannot get model after hashEqualityTransformer (solver result: $solverResult)"
                                }
                                return@with null
                            }
                    }

                val newState = state.clone(newPathConstraints)
                newState.models = listOf(newModel)
                newState.isExceptional = oldIsExceptional
                logger.debug("Changing state after solving constraints from hashEqualityTransformer")
                return postProcessState(newState)
            }

            state.isExceptional = oldIsExceptional

            // a substitution of fixed values replaces the state: from here on, the current one is in the asserter
            val asserter = TvmFixationAsserter(ctx, scope, tvmOptions.substituteFixedValuesInPostprocess)

            // must be asserted first
            assertFixation(asserter) { scope, resolver ->
                generateRandomAddressConstraint(scope)?.let { FixationResult.residual(it) }
            } ?: run {
                logger.debug("Cannot assert random address constraints")
                return null
            }

            // In some cases, public keys may be included in the hashed values
            assertFixation(asserter) { scope, resolver ->
                generatePublicKeyConstraints(scope)
            } ?: run {
                logger.debug("Cannot assert public key constraints")
                return null
            }

            postprocessDeferredEvalSymbols(asserter)
                ?: return null

            // must be asserted separately since it relies on correct hash values
            assertFixation(asserter) { scope, resolver ->
                generateSignatureConstraints(scope, resolver)
            } ?: run {
                logger.debug("Cannot assert signature constraints")
                return null
            }

            val resultState = asserter.state
            resultState.structuralConstraintsHolder.applyTo(asserter.scope)
                ?: run {
                    logger.debug("Cannot assert structural constraints")
                    return null
                }

            resultState.resolvedAuthValues = enumerateAuthValues(resultState)

            return resultState
        }

    data class CollectDepRefResult(
        val dependentRefs: List<UHeapRef>,
        val refStructureConstraints: List<UBoolExpr>,
    )

    /**
     * In this section, we say that expression A *depends* on expression B
     * iff we have to fixate the value of B before evaluating/fixating the value of A.
     *
     * The plan is to construct the dependency graph on the deferred evaluation symbols
     * (the symbols that require the computation on the resolved values) and using the said graph separate the symbols into optimal
     * batches such that a batch does not contain dependent symbols.
     *
     * We construct the dependency graph via the intermediate cells:  if `h = hash(c)`, then `h` depends on `c`, and if
     * `c.data` (or `c.refs[0].refs[1].data`) contain symbol s in subexpression, `c` depends on `s`, so, by transitivity,
     * `h` depends on `s`
     *
     */
    private fun postprocessDeferredEvalSymbols(asserter: TvmFixationAsserter): Unit? {
        // the dependencies are found before any substitution, the state changes only in the loop below
        val scope = asserter.scope
        val deferredEvalSymbols = collectDeferredEvalSymbols(asserter.state)

        /*
            In this section, we say that expression A *depends* on expression B
            iff we have to fixate the value of B before evaluating/fixating the value of A.

            We want to establish a dependency graph on the deferred evaluation symbols
         */

        lateinit var deferredEvaluationSymbolsToDependentRefs: Map<DeferredEvaluationSymbol, List<UHeapRef>>
        assertConstraints(scope) { resolver ->
            val collectionResults =
                deferredEvalSymbols.associateWith { symbol ->
                    symbol.collectDependentRefsAndCreateReferencesStructureConstraints(resolver)
                }
            deferredEvaluationSymbolsToDependentRefs =
                collectionResults.mapValues { it.value.dependentRefs }
            ctx.mkAnd(collectionResults.values.flatMap { it.refStructureConstraints })
        } ?: return null
        val refsToConsider = deferredEvaluationSymbolsToDependentRefs.values.flatten().toHashSet()

        val refsToDependentSymbols =
            collectDeferredEvalSymbolsDependentOnRefs(scope, deferredEvalSymbols, refsToConsider)
                ?: return null
        val deferredEvalSymbolDependency =
            deferredEvaluationSymbolsToDependentRefs.mapValues { entry ->
                entry.value.flatMap { refsToDependentSymbols.getOrDefault(it, listOf()) }
            }

        val processOrder = splitIntoLayers(deferredEvalSymbols, deferredEvalSymbolDependency)
        for (layer in processOrder) {
            val layerScope = asserter.scope
            val resolver =
                layerScope.calcOnState {
                    TvmTestStateResolver(ctx, tvmModels.first(), this)
                }
            var toAssert = FixationResult.EMPTY
            for (expr in layer) {
                val fixation =
                    expr.createFixation(layerScope, resolver, this)
                        ?: run {
                            logger.debug { "Cannot create fixation constraint for ${expr.javaClass.simpleName}" }
                            return null
                        }
                toAssert = toAssert and fixation
            }
            asserter.assert(toAssert)
                ?: run {
                    logger.debug {
                        "Cannot assert fixation constraints for deferred symbols: " +
                            layer.groupingBy { it.javaClass.simpleName }.eachCount()
                    }
                    return null
                }
        }
        return Unit
    }

    /**
     * Takes in a graph and returns the minimal amount of batches that disjointly cover all the nodes and
     * such that there are no edges that belong to a single batch.
     * @param deferredEvalSymbols are the graph nodes
     * @param deferredEvalSymbolDependency are the map from the nodes to its list of neighbors.
     *
     * The function assumes that the graph is acyclic, which is normally the case for dependencies which are based on
     * the relations "A is contained in the data of B"
     */
    private fun splitIntoLayers(
        deferredEvalSymbols: List<DeferredEvaluationSymbol>,
        deferredEvalSymbolDependency: Map<DeferredEvaluationSymbol, List<DeferredEvaluationSymbol>>,
    ): List<HashSet<DeferredEvaluationSymbol>> {
        // TODO: the algorithm here is quadratic, but I am pretty sure that this can be done in linear time
        val result = mutableListOf<HashSet<DeferredEvaluationSymbol>>()
        val prevLayers = hashSetOf<DeferredEvaluationSymbol>()
        val unprocessedSymbols = mutableSetOf<DeferredEvaluationSymbol>()
        unprocessedSymbols.addAll(deferredEvalSymbols)
        var depth = 0
        while (unprocessedSymbols.isNotEmpty()) {
            if (depth > deferredEvalSymbols.size) {
                error("infinite loop")
            }
            depth += 1
            val nextLayer = hashSetOf<DeferredEvaluationSymbol>()
            for (symbol in unprocessedSymbols) {
                val refDeps = deferredEvalSymbolDependency[symbol] ?: hashSetOf()
                if (refDeps.all { prevLayers.contains(it) }) {
                    nextLayer.add(symbol)
                }
            }
            result.add(nextLayer)
            prevLayers.addAll(nextLayer)
            unprocessedSymbols.removeAll(nextLayer)
        }
        return result
    }

    /**
     * Fixes whether each cell of the found code [value] is exotic. Without it the enumeration below could exclude
     * a found code by flipping the kind of one of its cells and keeping its data, which yields a cell that cannot
     * be built (e.g. an exotic cell with ordinary data).
     */
    private fun codeCellKindsAreFixed(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        value: TvmTestCellValue,
    ): UBoolExpr =
        with(ctx) {
            if (value !is TvmTestDataCellValue) {
                return trueExpr
            }
            val isExotic = scope.calcOnState { fieldManagers.cellExoticFieldManager.readCellIsExotic(this, ref) }
            value.refs.foldIndexed(isExotic eq mkBool(value.isExotic)) { index, acc, child ->
                val childRef = scope.calcOnState { readCellRef(ref, mkSizeExpr(index)) }
                acc and codeCellKindsAreFixed(scope, childRef, child)
            }
        }

    private fun enumerateAuthValues(state: TvmState): AuthAnalysisResult =
        with(ctx) {
            val tsaAccountId =
                state.inputIdToTsaAccountId.values
                    .singleOrNull()
                    ?.symbol
                    ?: return AuthAnalysisResult.NotCollected
            val visitor =
                object : DefaultUExprTransformer(ctx), TvmBvTransformer {
                    var foundTsaAccountId = false

                    override fun transform(expr: TsaAccountIdSymbol): UExpr<UBvSort> {
                        foundTsaAccountId = true
                        return expr
                    }

                    override fun transform(expr: TvmConstantHashSymbol): UExpr<UBvSort> = expr

                    override fun transform(expr: TvmSymbolicHashSymbol): UExpr<UBvSort> = expr
                }
            state.pathConstraints.tvmConstraintsSequence().forEach { visitor.apply(it) }
            if (visitor.foundTsaAccountId) {
                // we failed to eliminate the equalities with tsaAccountId, so we cannot extract any information
                return AuthAnalysisResult.Unknown
            }

            val scope =
                TvmStepScopeManager(
                    state.clone(),
                    UForkBlackList.Companion.createDefault(),
                    allowFailuresOnCurrentStep = false,
                )
            val values = mutableListOf<TvmTestAuthValue>()
            val modelsCountLimit = ctx.tvmOptions.enumeratingModelsCountLimit
            while (true) {
                val model = scope.calcOnState { tvmModels.first() }
                val isStateInit = model.eval(tsaAccountId.isStateInit).isTrue
                if (isStateInit) {
                    val resolver = TvmTestStateResolver(ctx, model, state)
                    val fixator = TvmValueFixator(resolver, ctx, structuralConstraintsOnly = false)
                    val code =
                        resolver.resolveRef(tsaAccountId.code) as? TvmTestCellValue
                            ?: break
                    scope.assert(codeCellKindsAreFixed(scope, tsaAccountId.code, code))
                        ?: break
                    val codeEqCs =
                        fixator.fixateConcreteValue(scope, tsaAccountId.code)
                            ?: break
                    values.add(TvmTestAuthValue.AuthorizedCode(code))
                    scope.assert(tsaAccountId.isStateInit.not() or (tsaAccountId.isStateInit and codeEqCs.not()))
                        ?: break
                } else {
                    val accountIdValue =
                        (model.eval(tsaAccountId.symbolicAccountId) as KBitVecValue<*>).toBigIntegerUnsigned()
                    values.add(TvmTestAuthValue.AuthorizedOwner(TvmTestIntegerValue(accountIdValue)))
                    val accountIdEqCs =
                        mkEq(
                            tsaAccountId.symbolicAccountId,
                            mkBv(accountIdValue, tsaAccountId.symbolicAccountId.sort.sizeBits),
                        )
                    scope.assert(tsaAccountId.isStateInit or (tsaAccountId.isStateInit.not() and accountIdEqCs.not()))
                        ?: break
                }
                if (values.size > modelsCountLimit) {
                    break
                }
            }
            return AuthAnalysisResult.Collected(values, modelsCountLimit)
        }

    private fun assertConstraints(
        scope: TvmStepScopeManager,
        constraintsBuilder: (TvmTestStateResolver) -> UBoolExpr?,
    ): Unit? {
        val resolver =
            scope.calcOnState {
                TvmTestStateResolver(ctx, tvmModels.first(), this)
            }
        val constraints =
            constraintsBuilder(resolver)
                ?: return null

        return scope.assert(constraints)
    }

    private fun assertFixation(
        asserter: TvmFixationAsserter,
        fixationBuilder: (TvmStepScopeManager, TvmTestStateResolver) -> FixationResult?,
    ): Unit? {
        val scope = asserter.scope
        val resolver =
            scope.calcOnState {
                TvmTestStateResolver(ctx, tvmModels.first(), this)
            }
        val fixation =
            fixationBuilder(scope, resolver)
                ?: return null

        return asserter.assert(fixation)
    }

    private fun generatePublicKeyConstraints(scope: TvmStepScopeManager): FixationResult {
        val signatureChecks = scope.calcOnState { signatureChecks }
        return signatureChecks.map { fixatePublicKey(it) }.combine()
    }

    private fun generateSignatureConstraints(
        scope: TvmStepScopeManager,
        resolver: TvmTestStateResolver,
    ): FixationResult {
        val signatureChecks = scope.calcOnState { signatureChecks }
        return signatureChecks.map { fixateSignatureCheck(it, resolver) }.combine()
    }

    private fun generateRandomAddressConstraint(scope: TvmStepScopeManager): UBoolExpr? =
        with(ctx) {
            val addresses = scope.calcOnState { fixatedRandomAddresses }

            addresses.fold(trueExpr as UBoolExpr) { acc, ref ->
                val randomAddress = generateRandomAddressCell()
                val randomConcreteSlice = scope.calcOnState { allocSliceFromCell(randomAddress.toTvmCell()) }

                val curConstraint =
                    scope.slicesDataBitsAreEqual(ref, randomConcreteSlice)
                        ?: return@with null

                acc and curConstraint
            }
        }

    private fun generateRandomAddressCell(): TvmTestDataCellValue {
        val prefix = TvmContext.STD_ADDRESS_TAG + "0".repeat(TvmContext.STD_WORKCHAIN_BITS + 1)
        val mainPart = random.nextBytes(TvmContext.ADDRESS_BITS / 8).toBitString().toBinary()
        val cell = TvmTestDataCellValue(prefix + mainPart)
        return cell
    }

    private fun fixatePublicKey(signatureCheck: TvmSignatureCheck): FixationResult =
        with(ctx) {
            val concreteKey = mkBvHex(publicKeyHex, int257sort.sizeBits)
            fixationOf(signatureCheck.publicKey, concreteKey.uncheckedCast())
        }

    @OptIn(ExperimentalStdlibApi::class)
    private fun fixateSignatureCheck(
        signatureCheck: TvmSignatureCheck,
        resolver: TvmTestStateResolver,
    ): FixationResult =
        with(ctx) {
            val hash = resolver.resolveInt257(signatureCheck.hash)
            val hashAsByteArray =
                hash.value
                    .toString(16)
                    .padStart(64, '0')
                    .hexToByteArray()
            val signatureHex = privateKey.sign(hashAsByteArray).toHexString()
            val concreteHash = mkBv(hash.value, int257sort)
            val concreteSignature = mkBvHex(signatureHex, signatureCheck.signature.sort.sizeBits)

            val hashFixation = fixationOf(signatureCheck.hash, concreteHash)

            val signatureFixation =
                if (signatureCheck.checkPassed) {
                    fixationOf(signatureCheck.signature, concreteSignature)
                } else {
                    FixationResult.residual(concreteSignature neq signatureCheck.signature)
                }

            return hashFixation and signatureFixation
        }

    fun fixateValue(
        scope: TvmStepScopeManager,
        resolver: TvmTestStateResolver,
        ref: UHeapRef,
        compareRecursively: Boolean = true,
    ): UBoolExpr? {
        val fixator = TvmValueFixator(resolver, ctx, structuralConstraintsOnly = false)
        val fixateValueCond =
            fixator.fixateConcreteValue(scope, ref, compareRecursively)
                ?: return null
        return fixateValueCond
    }

    private fun fixation(
        scope: TvmStepScopeManager,
        resolver: TvmTestStateResolver,
        ref: UHeapRef,
        compareRecursively: Boolean = true,
    ): FixationResult? =
        TvmValueFixator(resolver, ctx, structuralConstraintsOnly = false).fixation(scope, ref, compareRecursively)

    /**
     * Fixates ref's value given by model, and its hash (which is originally a mock).
     * */
    internal fun fixateValueAndHash(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        hash: UExpr<TvmInt257Sort>,
        resolver: TvmTestStateResolver,
    ): FixationResult? =
        with(ctx) {
            val value = resolver.resolveRef(ref)
            val valueFixation =
                fixation(scope, resolver, ref)
                    ?: return@with null
            val concreteHash = calculateConcreteHash(value)
            return valueFixation and fixationOf(hash, concreteHash.toBv257())
        }

    internal fun fixateValueAndSha256(
        scope: TvmStepScopeManager,
        ref: UHeapRef,
        sha256: UExpr<TvmInt257Sort>,
        resolver: TvmTestStateResolver,
    ): FixationResult? =
        with(ctx) {
            val value = resolver.resolveRef(ref)
            val valueFixation =
                fixation(scope, resolver, ref, compareRecursively = false)
                    ?: return@with null
            return valueFixation and fixationOf(sha256, calculateConcreteSha256(value))
        }

    internal fun fixateValueAndDepth(
        scope: TvmStepScopeManager,
        resolver: TvmTestStateResolver,
        ref: UHeapRef,
        depth: UExpr<TvmInt257Sort>,
    ): FixationResult? =
        with(ctx) {
            val value = resolver.resolveRef(ref)
            val valueFixation =
                fixation(scope, resolver, ref)
                    ?: return@with null
            return valueFixation and fixationOf(depth, calculateConcreteDepth(value))
        }

    fun fixateValueAndFwdFee(
        scope: TvmStepScopeManager,
        fwdFeeInfo: FwdFeeInfo,
        resolver: TvmTestStateResolver,
    ): FixationResult? =
        with(ctx) {
            val stateInitValue =
                fwdFeeInfo.stateInitRef?.let {
                    resolver.resolveRef(it) as? TvmTestCellValue
                        ?: error("Unexpected state init value")
                }
            val msgBodyValue =
                fwdFeeInfo.msgBodyRef?.let {
                    resolver.resolveRef(it) as? TvmTestCellValue
                        ?: error("Unexpected msg body value")
                }

            val stateInitFixation =
                fwdFeeInfo.stateInitRef?.let {
                    fixation(scope, resolver, it)
                        ?: return@with null
                } ?: FixationResult.EMPTY

            val msgBodyFixation =
                fwdFeeInfo.msgBodyRef?.let {
                    fixation(scope, resolver, it)
                        ?: return@with null
                } ?: FixationResult.EMPTY

            val concreteFwdFee = calculateConcreteForwardFee(stateInitValue, msgBodyValue)
            val fwdFeeFixation = fixationOf(fwdFeeInfo.symbolicFwdFee, concreteFwdFee.toBv257())

            return stateInitFixation and msgBodyFixation and fwdFeeFixation
        }

    fun fixateCdatasizeInfo(
        scope: TvmStepScopeManager,
        cdatasizeInfo: DataSizeInfo,
        resolver: TvmTestStateResolver,
    ): FixationResult? =
        with(ctx) {
            val analyzedCellFixation =
                fixation(scope, resolver, cdatasizeInfo.analyzedCell)
                    ?: return@with null
            val analyzedCell =
                cdatasizeInfo.analyzedCell.let {
                    resolver.resolveRef(it) as? TvmTestCellValue
                        ?: error("Unexpected not-cell")
                }
            val restriction = resolver.resolveInt257(cdatasizeInfo.maximumCellCount)

            val cells = listOf(transformTestCellIntoCell(analyzedCell))
            val bits = calculateNumberOfBitsInUniqueCells(cells)
            val uniqueCells = calculateNumberOfUniqueCells(cells)
            val refs = calculateNumberOfCellRefsInUniqueCells(cells)
            val sizeFixation =
                if (cdatasizeInfo.hasEnoughMaxCellCount) {
                    if (uniqueCells > restriction.value.toInt()) {
                        FixationResult.residual(falseExpr)
                    } else {
                        fixationOf(cdatasizeInfo.distinctCells, uniqueCells.toBv257()) and
                            fixationOf(cdatasizeInfo.cellRefs, refs.toBv257()) and
                            fixationOf(cdatasizeInfo.dataBits, bits.toBv257())
                    }
                } else {
                    if (uniqueCells > restriction.value.toInt()) {
                        FixationResult.EMPTY
                    } else {
                        FixationResult.residual(falseExpr)
                    }
                }
            sizeFixation and analyzedCellFixation and
                fixationOf(cdatasizeInfo.maximumCellCount, restriction.value.toBv257())
        }

    private fun calculateConcreteSha256(value: TvmTestReferenceValue): UExpr<TvmInt257Sort> =
        with(ctx) {
            when (value) {
                is TvmTestSliceValue -> {
                    val databits = value.cell.data.drop(value.dataPos)
                    val sha256 =
                        run {
                            val bytes = BitString(databits.map { it == '1' }).toByteArray()
                            shaFromBytes(bytes)
                        }
                    with(ctx) { mkBv(sha256, int257sort) }
                }

                is TvmTestCellValue -> {
                    error("Bad type; slice expected")
                }

                is TvmTestBuilderValue -> {
                    val databits = value.data
                    val sha256 =
                        run {
                            val bytes = BitString(databits.map { it == '1' }).toByteArray()
                            shaFromBytes(bytes)
                        }
                    with(ctx) { mkBv(sha256, int257sort) }
                }
            }
        }

    private fun shaFromBytes(bytes: ByteArray): BigInteger =
        BigInteger(
            // signum =
            1,
            // magnitude =
            MessageDigest.getInstance("SHA-256").digest(bytes),
        )

    private fun calculateConcreteDepth(value: TvmTestReferenceValue): UExpr<TvmInt257Sort> =
        with(ctx) {
            when (value) {
                is TvmTestCellValue -> {
                    val cell = transformTestCellIntoCell(value)
                    calculateCellDepth(cell).toBv257()
                }

                is TvmTestSliceValue -> {
                    calculateConcreteDepth(truncateSliceCell(value))
                }

                is TvmTestBuilderValue -> {
                    calculateConcreteDepth(value.endCell())
                }
            }
        }

    private fun calculateCellDepth(cell: Cell): Int {
        if (cell.refs.isEmpty()) {
            return 0
        }

        return 1 + cell.refs.maxOf { calculateCellDepth(it) }
    }
}
