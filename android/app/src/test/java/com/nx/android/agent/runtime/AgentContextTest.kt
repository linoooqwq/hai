package com.nx.android.agent.runtime

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentContextTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `loads only requested files and caps the result`() {
        val root = folder.newFolder("workspace")
        val global = File(root, "global.md").apply { writeText("global memory") }
        val device = File(root, "device.md").apply { writeText("device memory") }

        val result = AgentContext.boundedLayers(
            listOf(AgentMemoryLayer.GLOBAL to global),
            100,
        )

        assertTrue(result.contains("[global]"))
        assertTrue(result.contains("global memory"))
        assertFalse(result.contains("device memory"))
        assertEquals("[global]\nglobal memory", result)
        assertTrue(device.isFile)
    }

    @Test
    fun `truncates context layers at the exact character boundary`() {
        val root = folder.newFolder("bounded")
        val global = File(root, "global.md").apply { writeText("0123456789") }
        val result = AgentContext.boundedLayers(listOf(AgentMemoryLayer.GLOBAL to global), 5)
        assertEquals(5, result.length)
        assertTrue(result.startsWith("[glob"))
    }

    @Test
    fun `selects device and fault context from symptoms`() {
        assertTrue(AgentContext.needsDevice("check the Vulkan driver"))
        assertTrue(AgentContext.needsFault("the game crashed after the intro"))
        assertFalse(AgentContext.needsDevice("please explain the controls"))
    }

    @Test
    fun `summarizes near the context limit`() {
        assertFalse(AgentContext.nearLimit(80, 100))
        assertTrue(AgentContext.nearLimit(85, 100))
        val summary = AgentContext.taskSummary("# task\nnoise\n[tool]\nmore\nlast")
        assertTrue(summary.contains("# task"))
        assertTrue(summary.contains("[tool]"))
    }
}
