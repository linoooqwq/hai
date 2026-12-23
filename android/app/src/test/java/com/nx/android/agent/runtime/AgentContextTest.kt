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
    fun `containsAny matches ascii words on boundaries and chinese as substrings`() {
        assertFalse(AgentContext.needsDevice("explain the program"))
        assertFalse(AgentContext.needsFault("open the dialog and check the logic"))
        assertTrue(AgentContext.needsDevice("the ram is full"))
        assertTrue(AgentContext.needsFault("the log shows an error"))
        assertTrue(AgentContext.needsDevice("\u8bf7\u770b\u4e00\u4e0b\u8bbe\u5907\u5185\u5b58"))
    }

    @Test
    fun `summarizes near the context limit`() {
        assertFalse(AgentContext.nearLimit(80, 100))
        assertTrue(AgentContext.nearLimit(85, 100))
        val summary = AgentContext.taskSummary("# task\nnoise\n[tool]\nmore\nlast")
        assertTrue(summary.contains("# task"))
        assertTrue(summary.contains("[tool]"))
    }

    @Test
    fun `task summary reserves room for the tail`() {
        val text = (0 until 60).joinToString("\n") { "# heading $it " + "x".repeat(20) } +
            "\nlast evidence line"
        val summary = AgentContext.taskSummary(text, 80)
        assertTrue(summary.length <= 80)
        assertTrue(summary.contains("last evidence line"))
    }

    @Test
    fun `task summary keeps shorter headings after one that does not fit`() {
        val text = "# " + "x".repeat(100) + "\n# short\n" +
            (0 until 8).joinToString("\n") { "tail line $it" } + "\nlast evidence line"
        val summary = AgentContext.taskSummary(text, 120)
        assertTrue(summary.length <= 120)
        assertTrue(summary.contains("# short"))
        assertTrue(summary.contains("last evidence line"))
        assertFalse(summary.contains("x".repeat(100)))
    }

    @Test
    fun `nearLimit fails closed on an invalid threshold`() {
        assertFalse(AgentContext.nearLimit(99, 100, 1.0))
        assertTrue(AgentContext.nearLimit(100, 100, 1.0))
        assertTrue(AgentContext.nearLimit(1, 100, 0.0))
        assertTrue(AgentContext.nearLimit(1, 100, -0.5))
        assertTrue(AgentContext.nearLimit(1, 100, 1.5))
        assertTrue(AgentContext.nearLimit(1, 100, Double.NaN))
    }
}
