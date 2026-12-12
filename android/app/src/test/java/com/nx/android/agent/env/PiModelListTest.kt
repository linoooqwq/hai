package com.nx.android.agent.env

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The engine's model list: the table it prints, read back.
 */
class PiModelListTest {

    /** What `pi --list-models moonshotai-cn` prints: a header and a row per model. */
    private val table = """
        provider     model                    context  max-out  thinking  images
        moonshotai-cn  kimi-latest              256K     32K      yes      no
        moonshotai-cn  kimi-k2-turbo-preview   256K     32K      no       no
        moonshotai    moonshot-v1-8k           128K     8K       no       no
    """.trimIndent()

    @Test
    fun theRowsOfThatProviderAreTaken() {
        val models = PiModelList.parse(table, "moonshotai-cn")

        assertEquals(listOf("kimi-latest", "kimi-k2-turbo-preview"), models.map { it.id })
    }

    @Test
    fun theHeaderIsNotAModel() {
        val models = PiModelList.parse(table, "provider")

        assertTrue(models.isEmpty())
    }

    @Test
    fun theContextIsRead() {
        val models = PiModelList.parse(table, "moonshotai-cn")

        assertEquals(256_000L, models[0].contextWindow)
    }

    @Test
    fun thinkingIsRead() {
        val models = PiModelList.parse(table, "moonshotai-cn")

        assertTrue(models[0].reasoning)
        assertEquals(false, models[1].reasoning)
    }

    @Test
    fun theImagesColumnIsRead() {
        val table = """
            provider     model                    context  max-out  thinking  images
            example      vision-model             128K     8K       no       yes
            example      text-model               128K     8K       no       no
        """.trimIndent()
        val models = PiModelList.parse(table, "example")

        assertEquals(true, models[0].images)
        assertEquals(false, models[1].images)
    }

    @Test
    fun theImagesColumnIsNoInTheSampleTable() {
        val models = PiModelList.parse(table, "moonshotai-cn")

        assertEquals(false, models[0].images)
        assertEquals(false, models[1].images)
    }

    @Test
    fun knownVisionModelCountsEvenWhenTheColumnSaysNo() {
        // glm-5.3-flash, 2026-11-30: pi still lists images=no, but the 1x1 probe passes.
        val table = """
            provider     model                    context  max-out  thinking  images
            zhipu        glm-5.3-flash            1M       32K      no       no
            zhipu        glm-5.3-flashx           1M       32K      no       no
            zhipu        glm-4.6                  200K     32K      no       no
        """.trimIndent()
        val models = PiModelList.parse(table, "zhipu")

        assertEquals(true, models[0].images)
        assertEquals(true, models[1].images)
        assertEquals(false, models[2].images)
    }

    @Test
    fun knownVisionModelMatchesWithProviderPrefixAndCase() {
        assertTrue(PiModelList.isKnownVisionModel("zhipu/glm-5.3-flash"))
        assertTrue(PiModelList.isKnownVisionModel("GLM-5.3-Flash"))
        assertTrue(PiModelList.isKnownVisionModel("deepseek-flash"))
        assertTrue(PiModelList.isKnownVisionModel("deepseek-ai/DeepSeek-V4.1-Flash-1017"))
        assertTrue(PiModelList.isKnownVisionModel("gemini-3.5-flash"))
        assertTrue(PiModelList.isKnownVisionModel("gemini-3.5-flash-lite"))
        assertEquals(false, PiModelList.isKnownVisionModel("gemini-3.8-flash"))
        assertTrue(PiModelList.isKnownVisionModel("auto"))
        assertTrue(PiModelList.isKnownVisionModel("auto-vision"))
        assertTrue(PiModelList.isKnownVisionModel("autogw/auto"))
        assertEquals(false, PiModelList.isKnownVisionModel("glm-4.6"))
        assertEquals(false, PiModelList.isKnownVisionModel("gpt-oss-120b"))
        assertEquals(false, PiModelList.isKnownVisionModel("deepseek-chat"))
    }

    @Test
    fun aTableWithoutTheImagesColumnReadsAsNo() {
        val table = """
            provider     model                    context  max-out  thinking
            example      text-model               128K     8K       no
        """.trimIndent()
        val models = PiModelList.parse(table, "example")

        assertEquals(1, models.size)
        assertEquals(false, models[0].images)
    }

    @Test
    fun anotherProvidersRowsAreLeftAlone() {
        // 模糊匹配会把国际版那家也带出来：只留自己要的那一家
        val models = PiModelList.parse(table, "moonshotai-cn")

        assertEquals(false, models.any { it.id == "moonshot-v1-8k" })
    }

    @Test
    fun noiseDoesNotBreakTheReading() {
        val noisy = """
            Warning: errors loading models.json:
            some detail

            $table
        """.trimIndent()

        val models = PiModelList.parse(noisy, "moonshotai-cn")

        assertEquals(2, models.size)
    }

    @Test
    fun aTableThatIsNotThereGivesNothing() {
        assertTrue(PiModelList.parse("No models matching \"kimi\"", "moonshotai-cn").isEmpty())
        assertTrue(PiModelList.parse("", "moonshotai-cn").isEmpty())
    }

    @Test
    fun theTokenCountsAreRead() {
        assertEquals(200_000L, PiModelList.parseTokens("200K"))
        assertEquals(1_500_000L, PiModelList.parseTokens("1.5M"))
        assertEquals(1_000_000L, PiModelList.parseTokens("1M"))
        assertEquals(131_072L, PiModelList.parseTokens("131072"))
        assertEquals(0L, PiModelList.parseTokens(""))
    }
}
