package org.usvm.machine.postprocess

import io.ksmt.sort.KBvSort
import org.usvm.UAddressSort
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UConcreteHeapRef
import org.usvm.UExpr
import org.usvm.UExprTransformer
import org.usvm.UIndexedMethodReturnValue
import org.usvm.UIsSubtypeExpr
import org.usvm.UIsSupertypeExpr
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
import org.usvm.machine.intblast.TvmMultiplication
import org.usvm.machine.intblast.TvmSignedDivision
import org.usvm.machine.intblast.TvmSignedModulo
import org.usvm.machine.intblast.TvmTransformer
import org.usvm.machine.state.TsaAccountIdSymbol
import org.usvm.machine.state.hash.TvmConstantHashSymbol
import org.usvm.machine.state.hash.TvmSymbolicHashSymbol
import org.usvm.machine.state.hash.transformDefault
import org.usvm.machine.types.TvmType
import org.usvm.regions.Region

/**
 * Counts the distinct readings of symbolic collections other than input fields (dictionary key sets, arrays, maps)
 * in [constraints]: the solver handles them with the theory of arrays, so the count shows how much of the memory
 * stays symbolic after postprocessing. Readings nested in the updates of other collections are not counted.
 */
fun countCollectionReadings(
    ctx: TvmContext,
    constraints: Sequence<UBoolExpr>,
): Int {
    val counter = CollectionReadingsCounter(ctx)
    constraints.forEach { counter.apply(it) }
    return counter.readings.size
}

private class CollectionReadingsCounter(
    override val ctx: TvmContext,
) : UExprTransformer<TvmType, TvmSizeSort>(ctx),
    TvmTransformer {
    val readings = hashSetOf<UExpr<*>>()

    private fun <Sort : USort> record(expr: UExpr<Sort>): UExpr<Sort> {
        readings += expr
        return expr
    }

    override fun <Sort : USort> transform(expr: UAllocatedArrayReading<TvmType, Sort, TvmSizeSort>): UExpr<Sort> =
        record(expr)

    override fun <Sort : USort> transform(expr: UInputArrayReading<TvmType, Sort, TvmSizeSort>): UExpr<Sort> =
        record(expr)

    override fun transform(expr: UInputArrayLengthReading<TvmType, TvmSizeSort>): UExpr<TvmSizeSort> = record(expr)

    override fun <KeySort : USort, Sort : USort, Reg : Region<Reg>> transform(
        expr: UAllocatedMapReading<TvmType, KeySort, Sort, Reg>,
    ): UExpr<Sort> = record(expr)

    override fun <KeySort : USort, Sort : USort, Reg : Region<Reg>> transform(
        expr: UInputMapReading<TvmType, KeySort, Sort, Reg>,
    ): UExpr<Sort> = record(expr)

    override fun <Sort : USort> transform(expr: UAllocatedRefMapWithInputKeysReading<TvmType, Sort>): UExpr<Sort> =
        record(expr)

    override fun <Sort : USort> transform(expr: UInputRefMapWithAllocatedKeysReading<TvmType, Sort>): UExpr<Sort> =
        record(expr)

    override fun <Sort : USort> transform(expr: UInputRefMapWithInputKeysReading<TvmType, Sort>): UExpr<Sort> =
        record(expr)

    override fun transform(expr: UInputMapLengthReading<TvmType, TvmSizeSort>): UExpr<TvmSizeSort> = record(expr)

    override fun <ElemSort : USort, Reg : Region<Reg>> transform(
        expr: UAllocatedSetReading<TvmType, ElemSort, Reg>,
    ): UBoolExpr = record(expr)

    override fun <ElemSort : USort, Reg : Region<Reg>> transform(
        expr: UInputSetReading<TvmType, ElemSort, Reg>,
    ): UBoolExpr = record(expr)

    override fun transform(expr: UAllocatedRefSetWithInputElementsReading<TvmType>): UBoolExpr = record(expr)

    override fun transform(expr: UInputRefSetWithAllocatedElementsReading<TvmType>): UBoolExpr = record(expr)

    override fun transform(expr: UInputRefSetWithInputElementsReading<TvmType>): UBoolExpr = record(expr)

    override fun <Field, Sort : USort> transform(expr: UInputFieldReading<Field, Sort>): UExpr<Sort> =
        transformExprAfterTransformed(expr, expr.address) { expr }

    override fun <Sort : USort> transform(expr: URegisterReading<Sort>): UExpr<Sort> = expr

    override fun <Sort : USort> transform(expr: UTrackedSymbol<Sort>): UExpr<Sort> = expr

    override fun <Method, Sort : USort> transform(expr: UIndexedMethodReturnValue<Method, Sort>): UExpr<Sort> = expr

    override fun transform(expr: UIsSubtypeExpr<TvmType>): UBoolExpr = expr

    override fun transform(expr: UIsSupertypeExpr<TvmType>): UBoolExpr = expr

    override fun transform(expr: UConcreteHeapRef): UExpr<UAddressSort> = expr

    override fun transform(expr: UNullRef): UExpr<UAddressSort> = expr

    override fun transform(expr: TvmSymbolicHashSymbol): UExpr<UBvSort> = expr

    override fun transform(expr: TvmConstantHashSymbol): UExpr<UBvSort> = expr

    override fun transform(expr: TsaAccountIdSymbol): UExpr<UBvSort> = expr

    override fun <Sort : KBvSort> transform(expr: TvmSignedDivision<Sort>): UExpr<Sort> = transformDefault(expr)

    override fun <Sort : KBvSort> transform(expr: TvmMultiplication<Sort>): UExpr<Sort> = transformDefault(expr)

    override fun <Sort : KBvSort> transform(expr: TvmSignedModulo<Sort>): UExpr<Sort> = transformDefault(expr)
}
