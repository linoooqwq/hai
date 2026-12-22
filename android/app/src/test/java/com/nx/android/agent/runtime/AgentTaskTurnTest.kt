package com.nx.android.agent.runtime

import com.nx.android.agent.AgentEvent
import com.nx.android.agent.AgentToolCard
import com.nx.android.agent.AgentToolState
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class AgentTaskTurnTest {
    @Test
    fun `records tool results and stops at the call ceiling`() {
        val root = Files.createTempDirectory("task-turn").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val task = AgentTaskTurn(store, "repair", 1000)
            repeat(80) { index ->
                val card = AgentToolCard("$index", "read", "", AgentToolState.RUNNING)
                val allowed = task.observe(AgentEvent.ToolStarted(card), 1001)
                if (index == 79) assertFalse(allowed)
                task.observe(AgentEvent.ToolFinished("$index", AgentToolState.DONE, "ok"), 1002)
            }
            task.stopped(1003)
            task.observe(AgentEvent.TurnDone("", 50), 1004)
            val state = store.read(task.id)
            assertEquals("stopped", state.getString("status"))
            assertEquals(80, state.getInt("toolCalls"))
            assertEquals("result-unverified", state.getJSONArray("steps").getJSONObject(0).getString("status"))
            assertEquals(80, state.getInt("currentStep"))
            assertEquals(5, state.getJSONArray("plannedSteps").length())
        } finally {
            root.deleteRecursively()
        }
    }
}
