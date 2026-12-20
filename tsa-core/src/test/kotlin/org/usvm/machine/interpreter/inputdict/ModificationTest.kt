package org.usvm.machine.interpreter.inputdict

import kotlinx.collections.immutable.persistentHashSetOf
import org.usvm.machine.TvmComponents
import org.usvm.machine.TvmContext
import org.usvm.machine.TvmOptions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ModificationTest {
    private val options = TvmOptions()
    private val components = TvmComponents(options)
    private val ctx = TvmContext(options, components)

    @AfterTest
    fun close() {
        components.close()
    }

    private fun key(name: String) = TypedDictKey(ctx.mkTrackedSymbol(ctx.mkBvSort(16u), name), DictKeyKind.UNSIGNED_INT)

    @Test
    fun `keys of the root dictionary stay discovered after modifications`() =
        with(ctx) {
            val root = key("root")
            val stored = key("stored")
            val removed = key("removed")
            val dict =
                InputDict()
                    .withModification(Modification.Store(stored, trueExpr))
                    .withModification(Modification.Remove(removed))
            val rootInfo = InputDictRootInformation(symbols = persistentHashSetOf(root))

            val keys = dict.getCurrentlyDiscoveredKeys(this, rootInfo).associate { it.symbol to it.guard }

            assertEquals(setOf(root, stored), keys.keys)
            assertEquals(mkNot(mkEq(root.expr, removed.expr)), keys[root])
            assertEquals(mkNot(mkEq(stored.expr, removed.expr)), keys[stored])
        }
}
