package org.ton.examples.dict

import org.ton.test.utils.compareSymbolicAndConcreteFromResource
import kotlin.test.Test

class DictigetjmpTest {
    private val dictigetjmpFif: String = "/dict/dictigetjmp/Dictigetjmp.fif"

    @Test
    fun `method selector with DICTIGETJMP`() {
        compareSymbolicAndConcreteFromResource(testPath = dictigetjmpFif, lastMethodIndex = 2)
    }
}
