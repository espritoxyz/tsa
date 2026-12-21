package org.usvm.machine.postprocess

import io.ksmt.expr.KExpr
import io.ksmt.expr.transformer.KNonRecursiveTransformer
import io.ksmt.sort.KBoolSort
import org.ton.bytecode.TvmCodeBlock
import org.usvm.UBoolExpr
import org.usvm.UBvSort
import org.usvm.UExpr
import org.usvm.collection.set.primitive.UAllocatedSetReading
import org.usvm.collection.set.primitive.UInputSetReading
import org.usvm.collection.set.primitive.USetEntryLValue
import org.usvm.collections.immutable.internal.MutabilityOwnership
import org.usvm.constraints.UEqualityConstraints
import org.usvm.constraints.UTypeConstraints
import org.usvm.machine.TvmComponents
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmOptions
import org.usvm.machine.interpreter.inputdict.DictKeyKind
import org.usvm.machine.interpreter.inputdict.InputDict
import org.usvm.machine.interpreter.inputdict.InputDictRootInformation
import org.usvm.machine.interpreter.inputdict.Modification
import org.usvm.machine.interpreter.inputdict.TypedDictKey
import org.usvm.machine.state.DictId
import org.usvm.machine.state.DictKeyInfo
import org.usvm.machine.state.TvmPathConstraints
import org.usvm.machine.types.TvmDictCellType
import org.usvm.machine.types.TvmType
import org.usvm.memory.UMemory
import org.usvm.solver.UUnsatResult
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Substitution of fixed dictionary keys: the result must be equivalent to the original constraint under the fixing
 * equalities, and must not keep readings of the key sets when all keys are known.
 */
class TvmPartialComposerDictTest {
    private val options = TvmOptions()
    private val components = TvmComponents(options)
    private val ctx = TvmContext(options, components)

    @AfterTest
    fun close() {
        components.close()
    }

    private val ownership = MutabilityOwnership()
    private val memory =
        UMemory<TvmType, TvmCodeBlock>(
            ctx,
            ownership,
            UTypeConstraints(ownership, ctx.typeSystem(), UEqualityConstraints(ctx, ownership)),
        )

    private val keyLength = 16
    private val dictId = DictId(keyLength)
    private val keySort = ctx.mkBvSort(keyLength.toUInt())

    private fun key(name: String): UExpr<UBvSort> = ctx.mkTrackedSymbol(keySort, name)

    private fun value(v: Int): UExpr<UBvSort> = ctx.mkBv(v, keySort)

    private fun entry(
        dict: org.usvm.UHeapRef,
        key: UExpr<UBvSort>,
    ) = USetEntryLValue(keySort, dict, key, dictId, DictKeyInfo)

    private fun containsKey(
        dict: org.usvm.UHeapRef,
        key: UExpr<UBvSort>,
    ): UBoolExpr = memory.read(entry(dict, key))

    private fun composerOf(fixation: FixationResult): TvmPartialComposer =
        TvmPartialComposer(ctx, assertNotNull(TvmFixationSubstitution().with(fixation.fixations)))

    /** `bindings => (original <=> composed)` is valid. */
    private fun assertEquivalentUnder(
        fixation: FixationResult,
        original: UBoolExpr,
        composed: UBoolExpr,
    ): Unit =
        with(ctx) {
            val pc = TvmPathConstraints(this, MutabilityOwnership())
            fixation.fixations.forEach { pc += it.toConstraint(this) }
            pc += mkNot(mkEq(original, composed))
            assertIs<UUnsatResult<*>>(solver<TvmType>().check(pc))
            Unit
        }

    private fun readsKeySets(expr: UExpr<*>): Boolean {
        var found = false
        val visitor =
            object : KNonRecursiveTransformer(ctx) {
                override fun <T : io.ksmt.sort.KSort> transformExpr(expr: KExpr<T>): KExpr<T> {
                    if (expr is UAllocatedSetReading<*, *, *> || expr is UInputSetReading<*, *, *>) {
                        found = true
                    }
                    return expr
                }
            }
        visitor.apply(expr)
        return found
    }

    @Test
    fun `allocated dictionary with fixed keys has no key set readings after substitution`() =
        with(ctx) {
            val dict = memory.allocConcrete(TvmDictCellType)
            val k1 = key("k1")
            val k2 = key("k2")
            val k3 = key("k3")
            memory.write(entry(dict, k1), trueExpr, trueExpr)
            memory.write(entry(dict, k2), trueExpr, trueExpr)
            memory.write(entry(dict, k1), falseExpr, trueExpr)

            val queries = listOf(containsKey(dict, k1), containsKey(dict, k2), containsKey(dict, k3))
            val fixation = fixationOf(k1, value(1)) and fixationOf(k2, value(2)) and fixationOf(k3, value(2))
            val composer = composerOf(fixation)

            val composed = queries.map { composer.compose(it) }
            queries.zip(composed).forEach { (original, result) -> assertEquivalentUnder(fixation, original, result) }
            assertEquals(listOf(falseExpr, trueExpr, trueExpr), composed)
        }

    @Test
    fun `allocated dictionary with partly fixed keys stays equivalent`() =
        with(ctx) {
            val dict = memory.allocConcrete(TvmDictCellType)
            val k1 = key("k1")
            val k2 = key("k2")
            memory.write(entry(dict, k1), trueExpr, trueExpr)
            memory.write(entry(dict, k2), falseExpr, mkTrackedSymbol(boolSort, "guard"))

            val query = containsKey(dict, k1)
            val fixation = fixationOf(k1, value(7))
            val composed = composerOf(fixation).compose(query)

            assertEquivalentUnder(fixation, query, composed)
        }

    @Test
    fun `unrelated substitution keeps allocated set reading unchanged`() =
        with(ctx) {
            val dict = memory.allocConcrete(TvmDictCellType)
            val k1 = key("k1")
            memory.write(entry(dict, k1), trueExpr, trueExpr)
            val query = containsKey(dict, key("k2"))

            kotlin.test.assertSame(query, composerOf(fixationOf(key("other"), value(1))).compose(query))
        }

    @Test
    fun `input dictionary key set reading stays equivalent`() =
        with(ctx) {
            val dict = memory.allocStatic(TvmDictCellType)
            val k1 = key("k1")
            val k2 = key("k2")
            memory.write(entry(dict, k1), trueExpr, trueExpr)
            val query = containsKey(dict, k2)
            assertIs<UInputSetReading<*, *, *>>(query.let { (it as? KExpr<KBoolSort>) })

            val fixation = fixationOf(k1, value(3)) and fixationOf(k2, value(4))
            val composed = composerOf(fixation).compose(query)

            assertEquivalentUnder(fixation, query, composed)
        }

    @Test
    fun `input dictionary key set reading drops writes of other fixed keys`() =
        with(ctx) {
            val dict = memory.allocStatic(TvmDictCellType)
            val k1 = key("k1")
            val k2 = key("k2")
            val k3 = key("k3")
            val k4 = key("k4")
            memory.write(entry(dict, k1), trueExpr, trueExpr)
            memory.write(entry(dict, k2), falseExpr, trueExpr)
            val hit = containsKey(dict, k3)
            val miss = containsKey(dict, k4)

            val fixation =
                fixationOf(k1, value(1)) and fixationOf(k2, value(2)) and fixationOf(k3, value(1)) and
                    fixationOf(k4, value(5))
            val composer = composerOf(fixation)
            val composedHit = composer.compose(hit)
            val composedMiss = composer.compose(miss)

            assertEquivalentUnder(fixation, hit, composedHit)
            assertEquivalentUnder(fixation, miss, composedMiss)
            assertEquals(trueExpr, composedHit)
            val missReading = assertIs<UInputSetReading<*, *, *>>(composedMiss)
            assertEquals(value(5), missReading.element)
            assertEquals(0, missReading.collection.updates.count())
        }

    @Test
    fun `input dictionary membership conditions fold when keys are fixed`() =
        with(ctx) {
            val root = TypedDictKey(key("root"), DictKeyKind.UNSIGNED_INT)
            val stored = TypedDictKey(key("stored"), DictKeyKind.UNSIGNED_INT)
            val removed = TypedDictKey(key("removed"), DictKeyKind.UNSIGNED_INT)
            val dict =
                InputDict()
                    .withModification(Modification.Store(stored, trueExpr))
                    .withModification(Modification.Remove(removed))
            val rootInfo = InputDictRootInformation(symbols = kotlinx.collections.immutable.persistentHashSetOf(root))
            val conditions = dict.getCurrentlyDiscoveredKeys(this, rootInfo).map { it.guard }

            val fixation =
                fixationOf(root.expr, value(1)) and fixationOf(stored.expr, value(2)) and
                    fixationOf(removed.expr, value(2))
            val composer = composerOf(fixation)
            val composed = conditions.map { composer.compose(it) }

            conditions.zip(composed).forEach { (original, result) -> assertEquivalentUnder(fixation, original, result) }
            composed.forEach { assertFalse(it != trueExpr && it != falseExpr, "Not folded: $it") }
        }
}
