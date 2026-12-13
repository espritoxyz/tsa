package org.usvm.machine.slicing

import io.ksmt.expr.KConst
import io.ksmt.expr.KExpr
import io.ksmt.expr.KFunctionApp
import io.ksmt.expr.KIteExpr
import io.ksmt.sort.KSort
import io.ksmt.utils.uncheckedCast
import org.usvm.UAddressSort
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UConcreteHeapAddress
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UHeapRef
import org.usvm.UIndexedMethodReturnValue
import org.usvm.UIsSubtypeExpr
import org.usvm.UIsSupertypeExpr
import org.usvm.UMockSymbol
import org.usvm.UNullRef
import org.usvm.URegisterReading
import org.usvm.USort
import org.usvm.UTrackedSymbol
import org.usvm.collection.array.UAllocatedArrayReading
import org.usvm.collection.array.UInputArrayReading
import org.usvm.collection.array.length.UInputArrayLengthReading
import org.usvm.collection.field.UInputFieldReading
import org.usvm.collection.map.length.UInputMapLengthReading
import org.usvm.collection.map.primitive.UAllocatedMapReading
import org.usvm.collection.map.primitive.UInputMapReading
import org.usvm.collection.map.ref.UAllocatedRefMapWithInputKeysReading
import org.usvm.collection.map.ref.UInputRefMapWithAllocatedKeysReading
import org.usvm.collection.map.ref.UInputRefMapWithInputKeysReading
import org.usvm.collection.set.primitive.UAllocatedSetReading
import org.usvm.collection.set.primitive.UInputSetReading
import org.usvm.collection.set.ref.UAllocatedRefSetWithInputElementsReading
import org.usvm.collection.set.ref.UInputRefSetWithAllocatedElementsReading
import org.usvm.collection.set.ref.UInputRefSetWithInputElementsReading
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmSizeSort
import org.usvm.machine.intblast.TvmBvTransformer
import org.usvm.machine.state.TsaAccountIdSymbol
import org.usvm.machine.state.hash.TvmConstantHashSymbol
import org.usvm.machine.state.hash.TvmSymbolicHashSymbol
import org.usvm.machine.types.TvmType
import org.usvm.memory.UPinpointUpdateNode
import org.usvm.regions.Region
import org.usvm.solver.UExprTranslator

/** A free value of path constraints as a model stores it: models are combined key by key. */
sealed interface TvmSymbolKey {
    data class Register(
        val index: Int,
    ) : TvmSymbolKey

    data class Mock(
        val symbol: UMockSymbol<*>,
    ) : TvmSymbolKey

    data class InputField(
        val field: Any?,
        val sort: USort,
        val address: UConcreteHeapAddress,
    ) : TvmSymbolKey
}

/**
 * Returns the keys of all free values [expr] depends on, or `null` if [expr] reads a memory region whose values
 * cannot be told apart by such keys (dictionaries, arrays, sets, ranged copies) or contains raw constants.
 */
fun collectSymbolKeys(
    ctx: TvmContext,
    expr: UBoolExpr,
): Set<TvmSymbolKey>? {
    // a fresh collector per expression: the translator caches visited subexpressions and would skip
    // the ones shared with an earlier expression
    val collector = TvmSymbolKeyCollector(ctx)
    collector.apply(expr)
    return collector.keys.takeUnless { collector.foundUnsupported }
}

private class TvmSymbolKeyCollector(
    ctx: TvmContext,
) : UExprTranslator<TvmType, TvmSizeSort>(ctx),
    TvmBvTransformer {
    val keys = mutableSetOf<TvmSymbolKey>()
    var foundUnsupported = false

    private fun <Sort : USort> unsupported(expr: UExpr<Sort>): UExpr<Sort> {
        foundUnsupported = true
        return expr
    }

    override fun <Sort : USort> transform(expr: URegisterReading<Sort>): UExpr<Sort> {
        keys += TvmSymbolKey.Register(expr.idx)
        return expr
    }

    override fun <Sort : USort> transform(expr: UTrackedSymbol<Sort>): UExpr<Sort> {
        keys += TvmSymbolKey.Mock(expr)
        return expr
    }

    override fun <Method, Sort : USort> transform(expr: UIndexedMethodReturnValue<Method, Sort>): UExpr<Sort> {
        keys += TvmSymbolKey.Mock(expr)
        return expr
    }

    override fun <Field, Sort : USort> transform(expr: UInputFieldReading<Field, Sort>): UExpr<Sort> {
        val addresses = collectAddresses(expr.address) ?: return unsupported(expr)
        val fieldId = expr.collection.collectionId
        addresses.forEach { keys += TvmSymbolKey.InputField(fieldId.field, fieldId.sort, it) }

        for (update in expr.collection.updates) {
            if (update !is UPinpointUpdateNode) {
                return unsupported(expr)
            }
            apply(update.key)
            apply(update.guard)
            apply(update.value(update.key, composer = null))
        }
        return expr
    }

    /** Concrete addresses [ref] can be; the conditions choosing between them are collected as usual. */
    private fun collectAddresses(ref: UHeapRef): List<UConcreteHeapAddress>? =
        when (ref) {
            is UConcreteHeapRef -> listOf(ref.address)
            is KIteExpr<*> -> {
                apply(ref.condition)
                val trueAddresses = collectAddresses(ref.trueBranch.uncheckedCast()) ?: return null
                val falseAddresses = collectAddresses(ref.falseBranch.uncheckedCast()) ?: return null
                trueAddresses + falseAddresses
            }

            else -> null
        }

    // the solver sees a symbolic hash as its fallback mock
    override fun transform(expr: TvmSymbolicHashSymbol): UExpr<UBvSort> {
        apply(expr.fallbackExpr)
        return expr
    }

    override fun transform(expr: TvmConstantHashSymbol): UExpr<UBvSort> = expr

    override fun transform(expr: TsaAccountIdSymbol): UExpr<UBvSort> {
        apply(expr.isStateInit)
        apply(expr.boundStateInitHash)
        apply(expr.symbolicAccountId)
        return expr
    }

    // references are concrete in TSA, and their types are fixed explicitly
    override fun transform(expr: UConcreteHeapRef): UExpr<UAddressSort> = expr

    override fun transform(expr: UNullRef): UExpr<UAddressSort> = expr

    override fun transform(expr: UIsSubtypeExpr<TvmType>): UBoolExpr = expr

    override fun transform(expr: UIsSupertypeExpr<TvmType>): UBoolExpr = expr

    override fun <T : KSort> transform(expr: KConst<T>): KExpr<T> = unsupported(expr)

    override fun <T : KSort> transform(expr: KFunctionApp<T>): KExpr<T> = unsupported(expr)

    override fun <Sort : USort> transform(expr: UAllocatedArrayReading<TvmType, Sort, TvmSizeSort>): UExpr<Sort> =
        unsupported(expr)

    override fun <Sort : USort> transform(expr: UInputArrayReading<TvmType, Sort, TvmSizeSort>): UExpr<Sort> =
        unsupported(expr)

    override fun transform(expr: UInputArrayLengthReading<TvmType, TvmSizeSort>): UExpr<TvmSizeSort> = unsupported(expr)

    override fun <KeySort : USort, Sort : USort, Reg : Region<Reg>> transform(
        expr: UAllocatedMapReading<TvmType, KeySort, Sort, Reg>,
    ): UExpr<Sort> = unsupported(expr)

    override fun <KeySort : USort, Sort : USort, Reg : Region<Reg>> transform(
        expr: UInputMapReading<TvmType, KeySort, Sort, Reg>,
    ): UExpr<Sort> = unsupported(expr)

    override fun <Sort : USort> transform(expr: UAllocatedRefMapWithInputKeysReading<TvmType, Sort>): UExpr<Sort> =
        unsupported(expr)

    override fun <Sort : USort> transform(expr: UInputRefMapWithAllocatedKeysReading<TvmType, Sort>): UExpr<Sort> =
        unsupported(expr)

    override fun <Sort : USort> transform(expr: UInputRefMapWithInputKeysReading<TvmType, Sort>): UExpr<Sort> =
        unsupported(expr)

    override fun transform(expr: UInputMapLengthReading<TvmType, TvmSizeSort>): UExpr<TvmSizeSort> = unsupported(expr)

    override fun <ElemSort : USort, Reg : Region<Reg>> transform(
        expr: UAllocatedSetReading<TvmType, ElemSort, Reg>,
    ): UBoolExpr = unsupported(expr)

    override fun <ElemSort : USort, Reg : Region<Reg>> transform(
        expr: UInputSetReading<TvmType, ElemSort, Reg>,
    ): UBoolExpr = unsupported(expr)

    override fun transform(expr: UAllocatedRefSetWithInputElementsReading<TvmType>): UBoolExpr = unsupported(expr)

    override fun transform(expr: UInputRefSetWithAllocatedElementsReading<TvmType>): UBoolExpr = unsupported(expr)

    override fun transform(expr: UInputRefSetWithInputElementsReading<TvmType>): UBoolExpr = unsupported(expr)
}
