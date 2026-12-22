package com.nx.android.agent

import com.nx.android.agent.runtime.composeTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The turn the model reads: the memory block rides ahead, the player's words come last.
 *
 * The page state does not ride along any more - it lives in the page state snapshot, and
 * the assistant reads that file when it needs it. So a turn never carries a page block.
 */
class AgentTurnRenderTest {

    @Test
    fun `without a device or a memory the message is just the words`() {
        assertEquals("为啥闪退", composeTurn("为啥闪退"))
    }

    @Test
    fun `no page context rides into the turn`() {
        val composed = composeTurn("为啥闪退", "某设备上某游戏的修法", "app version: 0.4.0")

        assertFalse(composed.contains("[page context]"))
        assertFalse(composed.contains("working on"))
    }

    @Test
    fun `memory rides ahead of the words`() {
        val composed = composeTurn("试试", "某设备上某游戏的修法")

        assertTrue(composed.startsWith("[memory] 某设备上某游戏的修法"))
        assertTrue(composed.endsWith("player says: 试试"))
    }

    @Test
    fun `the device block rides ahead of the memory`() {
        val composed = composeTurn("试试", "记得的那件事", "app version: 0.4.0")

        assertTrue(composed.indexOf("[device]") < composed.indexOf("[memory]"))
        assertTrue(composed.endsWith("player says: 试试"))
    }

    @Test
    fun `without verification evidence the turn is exactly as before`() {
        val before = "[device] app version: 0.4.0\n[memory] 记得的那件事\nplayer says: 试试"
        assertEquals(before, composeTurn("试试", "记得的那件事", "app version: 0.4.0"))
        assertEquals(before, composeTurn("试试", "记得的那件事", "app version: 0.4.0", ""))
        assertEquals(before, composeTurn("试试", "记得的那件事", "app version: 0.4.0", "  \n"))
    }

    @Test
    fun `verification evidence rides after the memory and before the words`() {
        val evidence = "--- log.txt (last 2 lines) ---\n[dm] line one\n[dm] line two"
        val composed = composeTurn("试试", "记得的那件事", "app version: 0.4.0", evidence)

        val device = composed.indexOf("[device]")
        val memory = composed.indexOf("[memory]")
        val verification = composed.indexOf("[verification]")
        val words = composed.indexOf("player says: ")
        assertTrue(device in 0 until memory)
        assertTrue(memory < verification)
        assertTrue(verification < words)
        assertTrue(composed.substring(verification).startsWith("[verification] $evidence\nplayer says: 试试"))
        assertTrue(composed.endsWith("player says: 试试"))
    }

    @Test
    fun `verification evidence alone still composes a turn`() {
        val composed = composeTurn("试试", "", "", "recent events:\n  [1] launch_failed")

        assertEquals("[verification] recent events:\n  [1] launch_failed\nplayer says: 试试", composed)
    }
}
