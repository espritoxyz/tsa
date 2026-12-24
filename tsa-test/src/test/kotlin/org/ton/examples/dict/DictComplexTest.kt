package org.ton.examples.dict

import org.ton.boc.BagOfCells
import org.ton.bytecode.MethodId
import org.ton.test.gen.dsl.render.TsRenderer
import org.ton.test.utils.TvmTestExecutor
import org.ton.test.utils.compareSymbolicAndConcreteResultsFunc
import org.ton.test.utils.extractResource
import org.ton.test.utils.funcCompileAndAnalyzeAllMethods
import org.ton.test.utils.propertiesFound
import org.usvm.machine.BocAnalyzer
import org.usvm.machine.TvmConcreteContractData
import org.usvm.machine.TvmOptions
import org.usvm.machine.getResourcePath
import org.usvm.test.resolver.TvmTestFailure
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class DictComplexTest {
    private val nearestPath: String = "/dict/nearest.fc"
    private val minmaxPath: String = "/dict/minmax.fc"

    private val bigConcreteDictCode: String = "/contracts/EQCYU8pXneDdrKrD7KF_arCs-pbl9zzsdg33c0T5akHOnEd-.boc"
    private val bigConcreteDictData: String = "/contracts/EQCYU8pXneDdrKrD7KF_arCs-pbl9zzsdg33c0T5akHOnEd-_data.boc"

    private val veryBigConcreteDictCode: String = "/contracts/EQAebdctnt2DE6nSS3dkFHmdxHa4ml_Y8U_SShBYdGCYqj_9.boc"
    private val veryBigConcreteDictData: String = "/contracts/EQAebdctnt2DE6nSS3dkFHmdxHa4ml_Y8U_SShBYdGCYqj_9_data.boc"

    private val potentialDictOverflow = "/dict/value_overflow.fc"
    private val dictFixation = "/dict/dict_fixation.fc"
    private val dictFixationInputRef = "/dict/dict-fixation-input-dict.fc"

    @Test
    fun nearestTest() {
        compareSymbolicAndConcreteResultsFunc(nearestPath, methods = setOf(0, 1))
    }

    @Test
    fun minmaxTest() {
        compareSymbolicAndConcreteResultsFunc(minmaxPath, methods = setOf(0))
    }

    @Test
    fun testBigConcreteDict() {
        // 5k elements in concrete dict
        runTestWithBigConcreteDict(bigConcreteDictCode, bigConcreteDictData)
    }

    @Test
    fun testVeryBigConcreteDict() {
        // around 24k elements in concrete dict, and C4 contains much more data
        runTestWithBigConcreteDict(veryBigConcreteDictCode, veryBigConcreteDictData)
    }

    private fun runTestWithBigConcreteDict(
        codePath: String,
        dataPath: String,
    ) {
        val resourcePath = getResourcePath<DictComplexTest>(codePath)
        val dataResourcePath = getResourcePath<DictComplexTest>(dataPath)
        val data = dataResourcePath.toFile().readBytes()
        val parsedData = BagOfCells(data).roots.single()

        val tests =
            BocAnalyzer.analyzeSpecificMethod(
                resourcePath,
                methodId = MethodId.ZERO,
                concreteContractData = TvmConcreteContractData(contractC4 = parsedData),
                tvmOptions =
                    TvmOptions(
                        quietMode = false,
                        timeout = 30.seconds,
                    ),
            )

        assertTrue { tests.isNotEmpty() }
    }

    @Test
    fun testDictValueOverflow() {
        val path = extractResource(potentialDictOverflow)
        val results = funcCompileAndAnalyzeAllMethods(path)

        assertEquals(1, results.size)

        val tests = results.single()

        propertiesFound(
            tests,
            listOf(
                { test -> (test.result as? TvmTestFailure)?.exitCode == 999 },
                { test -> (test.result as? TvmTestFailure)?.exitCode == 1000 },
            ),
        )

        TvmTestExecutor.executeGeneratedTests(results, path, TsRenderer.ContractType.Func)
    }

    @Test
    fun testDictFixation() {
        val path = extractResource(dictFixation)
        val results = funcCompileAndAnalyzeAllMethods(path)

        assertEquals(1, results.size)

        val tests = results.single()

        propertiesFound(
            tests,
            listOf(
                { test -> (test.result as? TvmTestFailure)?.exitCode == 999 },
                { test -> (test.result as? TvmTestFailure)?.exitCode == 1000 },
                { test -> (test.result as? TvmTestFailure)?.exitCode == 1001 },
                { test -> (test.result as? TvmTestFailure)?.exitCode == 1002 },
            ),
        )

        TvmTestExecutor.executeGeneratedTests(results, path, TsRenderer.ContractType.Func)
    }

    @Test
    fun testDictInMandatoryRef() {
        val path = extractResource("/dict/dict-in-ref/dict_in_ref.fc")
        val results = funcCompileAndAnalyzeAllMethods(path)
        val tests = results.single()

        propertiesFound(
            tests,
            listOf(
                { test -> (test.result as? TvmTestFailure)?.exitCode == 99 },
                { test -> (test.result as? TvmTestFailure)?.exitCode == 100 },
                { test -> (test.result as? TvmTestFailure)?.exitCode == 101 },
            ),
        )

        TvmTestExecutor.executeGeneratedTests(results, path, TsRenderer.ContractType.Func)
    }

    @Test
    fun testDictFixationInputRef() {
        val path = extractResource(dictFixationInputRef)
        // we check that we do not throw a runtime exception when we try to fixate the values of ite dict refs
        funcCompileAndAnalyzeAllMethods(path)
    }

    // the generated tests are executed: the values fixed in postprocessing must agree with the hashes
    private fun checkHashFixationOfDict(
        resource: String,
        exitCodes: List<Int>,
    ) {
        val path = extractResource(resource)
        val options = TvmOptions(performAdditionalChecksWhileResolving = true)
        val results = funcCompileAndAnalyzeAllMethods(path, tvmOptions = options)
        propertiesFound(
            results.single(),
            exitCodes.map { code -> { test -> (test.result as? TvmTestFailure)?.exitCode == code } },
        )
        TvmTestExecutor.executeGeneratedTests(results, path, TsRenderer.ContractType.Func)
    }

    @Test
    fun `hash of modified input dictionary`() {
        checkHashFixationOfDict("/dict/postprocess/input-dict-modified-hash.fc", listOf(400, 403, 404, 405))
    }

    @Test
    fun `hash of allocated dictionary with input keys`() {
        checkHashFixationOfDict("/dict/postprocess/allocated-dict-input-keys-hash.fc", listOf(501, 502, 503, 504))
    }

    @Test
    fun `hash of nested input dictionaries`() {
        checkHashFixationOfDict("/dict/postprocess/nested-dict-hash.fc", listOf(600, 601, 602, 603, 604))
    }
}
