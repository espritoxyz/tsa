package org.usvm.machine.postprocess

import io.ksmt.sort.KBoolSort
import io.ksmt.sort.KBvSort
import io.ksmt.utils.uncheckedCast
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentHashMapOf
import org.ton.bytecode.TvmCodeBlock
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UCollectionReading
import org.usvm.UComposer
import org.usvm.UExpr
import org.usvm.UIndexedMethodReturnValue
import org.usvm.UIsSubtypeExpr
import org.usvm.UIsSupertypeExpr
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
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.constraints.UEqualityConstraints
import org.usvm.constraints.UTypeConstraints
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
import org.usvm.memory.UMemory
import org.usvm.memory.UPinpointUpdateNode
import org.usvm.memory.USymbolicCollection
import org.usvm.memory.USymbolicCollectionId
import org.usvm.regions.Region
import java.math.BigInteger

/** Known bits of one free value: the bits set in [mask] are equal to the same bits of [value]. */
data class KnownBits(
    val mask: BigInteger,
    val value: BigInteger,
)

/**
 * Constants accumulated for free values of the path constraints during postprocessing.
 * A free value may be known only partially (e.g. a prefix of the data of an input cell).
 */
class TvmFixationSubstitution private constructor(
    val known: PersistentMap<FixationAtomKey, KnownBits>,
) {
    constructor() : this(persistentHashMapOf())

    val isEmpty: Boolean
        get() = known.isEmpty()

    /** The substitution extended by [fixations], or `null` if some fixation contradicts a known value. */
    fun with(fixations: Iterable<AtomFixation>): TvmFixationSubstitution? {
        var result = known
        for (fixation in fixations) {
            val (mask, value) =
                when (fixation) {
                    is BoolAtomFixation -> {
                        BigInteger.ONE to (if (fixation.value) BigInteger.ONE else BigInteger.ZERO)
                    }

                    is BitsAtomFixation -> {
                        val width = fixation.high - fixation.low + 1
                        val mask = (BigInteger.ONE.shiftLeft(width) - BigInteger.ONE).shiftLeft(fixation.low)
                        mask to fixation.value.shiftLeft(fixation.low)
                    }
                }
            val old = result[fixation.key]
            if (old == null) {
                result = result.put(fixation.key, KnownBits(mask, value))
                continue
            }
            val common = old.mask.and(mask)
            if (old.value.and(common) != value.and(common)) {
                return null
            }
            result = result.put(fixation.key, KnownBits(old.mask.or(mask), old.value.or(value)))
        }
        return TvmFixationSubstitution(result)
    }
}

/**
 * Replaces the free values known in [substitution] by constants; a partially known value becomes
 * a concatenation of constants and extracts of the original value. The expressions over them are rebuilt with
 * simplification, so constant subexpressions fold.
 *
 * Collection readings are composed by [UComposer] over an empty symbolic memory: the updates of a collection are
 * replayed with composed keys, values and guards, writes that cannot hit the read key are dropped, and the rest
 * is read back as a reading of the same initial collection. Unknown values stay as they are.
 */
class TvmPartialComposer(
    override val ctx: TvmContext,
    private val substitution: TvmFixationSubstitution,
    ownership: MutabilityOwnership = MutabilityOwnership(),
) : UComposer<TvmType, TvmSizeSort>(ctx, emptyMemory(ctx, ownership), ownership),
    TvmTransformer {
    override fun <Sort : USort> compose(expr: UExpr<Sort>): UExpr<Sort> =
        if (substitution.isEmpty) expr else apply(expr)

    private fun <Sort : USort> substituteOrKeep(
        expr: UExpr<Sort>,
        key: FixationAtomKey?,
    ): UExpr<Sort> {
        val known = key?.let { substitution.known[it] } ?: return expr
        return with(ctx) {
            when (val sort = expr.sort) {
                is KBoolSort -> mkBool(known.value.testBit(0)).uncheckedCast()
                is KBvSort -> partiallyKnownBv(expr.uncheckedCast(), sort.sizeBits.toInt(), known).uncheckedCast()
                else -> expr
            }
        }
    }

    private fun partiallyKnownBv(
        original: UExpr<KBvSort>,
        width: Int,
        known: KnownBits,
    ): UExpr<KBvSort> =
        with(ctx) {
            // runs of known and unknown bits, from the highest one
            var result: UExpr<KBvSort>? = null
            var high = width - 1
            while (high >= 0) {
                val isKnown = known.mask.testBit(high)
                var low = high
                while (low > 0 && known.mask.testBit(low - 1) == isKnown) {
                    low--
                }
                val part =
                    when {
                        isKnown -> {
                            val partWidth = high - low + 1
                            val bits =
                                known.value
                                    .shiftRight(low)
                                    .and(BigInteger.ONE.shiftLeft(partWidth) - BigInteger.ONE)
                            mkBv(bits, partWidth.toUInt())
                        }

                        low == 0 && high == width - 1 -> original
                        else -> mkBvExtractExpr(high, low, original)
                    }
                result = result?.let { mkBvConcatExpr(it, part) } ?: part
                high = low - 1
            }
            checkNotNull(result)
        }

    /**
     * [UComposer] rebuilds a collection reading even if nothing in it changes, and collections are not interned,
     * so the result would be a new expression equal to [expr] only semantically.
     */
    private inline fun <Id : USymbolicCollectionId<Key, Sort, Id>, Key, Sort : USort> composeReading(
        expr: UCollectionReading<Id, Key, Sort>,
        key: Key,
        compose: () -> UExpr<Sort>,
    ): UExpr<Sort> = if (isUnchanged(expr.collection, key)) expr else compose()

    private fun <Id : USymbolicCollectionId<Key, Sort, Id>, Key, Sort : USort> isUnchanged(
        collection: USymbolicCollection<Id, Key, Sort>,
        key: Key,
    ): Boolean {
        val keyInfo = collection.collectionId.keyInfo()
        if (keyInfo.mapKey(key, this) != key) {
            return false
        }
        return collection.updates.all { update ->
            update is UPinpointUpdateNode<Key, Sort> &&
                keyInfo.mapKey(update.key, this) == update.key &&
                apply(update.guard) == update.guard &&
                update.value(update.key, composer = null).let { apply(it) == it }
        }
    }

    // the key is taken from the original reading: it requires that no update hits the address
    override fun <Field, Sort : USort> transform(expr: UInputFieldReading<Field, Sort>): UExpr<Sort> =
        substituteOrKeep(composeReading(expr, expr.address) { super<UComposer>.transform(expr) }, atomKey(expr))

    override fun transform(expr: UInputArrayLengthReading<TvmType, TvmSizeSort>): UExpr<TvmSizeSort> =
        composeReading(expr, expr.address) { super<UComposer>.transform(expr) }

    override fun <Sort : USort> transform(expr: UInputArrayReading<TvmType, Sort, TvmSizeSort>): UExpr<Sort> =
        composeReading(expr, expr.address to expr.index) { super<UComposer>.transform(expr) }

    override fun <Sort : USort> transform(expr: UAllocatedArrayReading<TvmType, Sort, TvmSizeSort>): UExpr<Sort> =
        composeReading(expr, expr.index) { super<UComposer>.transform(expr) }

    override fun <KeySort : USort, Sort : USort, Reg : Region<Reg>> transform(
        expr: UAllocatedMapReading<TvmType, KeySort, Sort, Reg>,
    ): UExpr<Sort> = composeReading(expr, expr.key) { super<UComposer>.transform(expr) }

    override fun <KeySort : USort, Sort : USort, Reg : Region<Reg>> transform(
        expr: UInputMapReading<TvmType, KeySort, Sort, Reg>,
    ): UExpr<Sort> = composeReading(expr, expr.address to expr.key) { super<UComposer>.transform(expr) }

    override fun <Sort : USort> transform(expr: UAllocatedRefMapWithInputKeysReading<TvmType, Sort>): UExpr<Sort> =
        composeReading(expr, expr.keyRef) { super<UComposer>.transform(expr) }

    override fun <Sort : USort> transform(expr: UInputRefMapWithAllocatedKeysReading<TvmType, Sort>): UExpr<Sort> =
        composeReading(expr, expr.mapRef) { super<UComposer>.transform(expr) }

    override fun <Sort : USort> transform(expr: UInputRefMapWithInputKeysReading<TvmType, Sort>): UExpr<Sort> =
        composeReading(expr, expr.mapRef to expr.keyRef) { super<UComposer>.transform(expr) }

    override fun transform(expr: UInputMapLengthReading<TvmType, TvmSizeSort>): UExpr<TvmSizeSort> =
        composeReading(expr, expr.address) { super<UComposer>.transform(expr) }

    override fun <ElemSort : USort, Reg : Region<Reg>> transform(
        expr: UAllocatedSetReading<TvmType, ElemSort, Reg>,
    ): UBoolExpr = composeReading(expr, expr.element) { super<UComposer>.transform(expr) }

    override fun <ElemSort : USort, Reg : Region<Reg>> transform(
        expr: UInputSetReading<TvmType, ElemSort, Reg>,
    ): UBoolExpr = composeReading(expr, expr.address to expr.element) { super<UComposer>.transform(expr) }

    override fun transform(expr: UAllocatedRefSetWithInputElementsReading<TvmType>): UBoolExpr =
        composeReading(expr, expr.elementRef) { super<UComposer>.transform(expr) }

    override fun transform(expr: UInputRefSetWithAllocatedElementsReading<TvmType>): UBoolExpr =
        composeReading(expr, expr.setRef) { super<UComposer>.transform(expr) }

    override fun transform(expr: UInputRefSetWithInputElementsReading<TvmType>): UBoolExpr =
        composeReading(expr, expr.setRef to expr.elementRef) { super<UComposer>.transform(expr) }

    override fun <Sort : USort> transform(expr: UTrackedSymbol<Sort>): UExpr<Sort> =
        substituteOrKeep(expr, FixationAtomKey.Mock(expr))

    override fun <Method, Sort : USort> transform(expr: UIndexedMethodReturnValue<Method, Sort>): UExpr<Sort> =
        substituteOrKeep(expr, FixationAtomKey.Mock(expr))

    override fun transform(expr: TvmSymbolicHashSymbol): UExpr<UBvSort> {
        val fallback = expr.fallbackExpr
        val known = substitution.known[FixationAtomKey.Mock(fallback)] ?: return expr
        val full = BigInteger.ONE.shiftLeft(fallback.sort.sizeBits.toInt()) - BigInteger.ONE
        // the hash resolver compares hashes as whole symbols, so a partially known hash stays symbolic
        return if (known.mask == full) ctx.mkBv(known.value, fallback.sort) else expr
    }

    override fun transform(expr: TvmConstantHashSymbol): UExpr<UBvSort> = expr

    // the account id is compared with other values only as a whole symbol
    override fun transform(expr: TsaAccountIdSymbol): UExpr<UBvSort> = expr

    override fun <Sort : KBvSort> transform(expr: TvmSignedDivision<Sort>): UExpr<Sort> = transformDefault(expr)

    override fun <Sort : KBvSort> transform(expr: TvmMultiplication<Sort>): UExpr<Sort> = transformDefault(expr)

    override fun <Sort : KBvSort> transform(expr: TvmSignedModulo<Sort>): UExpr<Sort> = transformDefault(expr)

    // the state memory is not available here: registers and types are kept as they are
    override fun <Sort : USort> transform(expr: URegisterReading<Sort>): UExpr<Sort> = expr

    override fun transform(expr: UIsSubtypeExpr<TvmType>): UBoolExpr = expr

    override fun transform(expr: UIsSupertypeExpr<TvmType>): UBoolExpr = expr
}

private fun emptyMemory(
    ctx: TvmContext,
    ownership: MutabilityOwnership,
): UMemory<TvmType, TvmCodeBlock> =
    UMemory(
        ctx,
        ownership,
        UTypeConstraints(ownership, ctx.typeSystem(), UEqualityConstraints(ctx, ownership)),
    )
