package com.nx.android.agent.runtime

import com.nx.android.agent.AgentEvent
import com.nx.android.agent.AgentToolCard
import com.nx.android.agent.AgentToolState
import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskRollbackTest {
    private fun sourceRoot(root: File): File = root.resolve("source").also { it.mkdirs() }

    private fun workspace(root: File): File = root.resolve("workspace")

    private fun toolStarted(id: String, name: String, args: JSONObject? = null, summary: String = "") =
        AgentEvent.ToolStarted(AgentToolCard(id, name, summary, AgentToolState.RUNNING), args)

    @Test
    fun `pre-attempt snapshots restore only the failed attempt`() {
        val root = Files.createTempDirectory("attempt-store").toFile()
        try {
            val source = sourceRoot(root)
            val file = source.resolve("profile.txt").also { it.writeText("task-original") }
            val store = AgentTaskStore(workspace(root), source)
            val state = JSONObject()
            assertTrue(store.beginAttempt("task", 1, listOf("profile.txt"), state))
            file.writeText("first-good")
            assertTrue(store.beginAttempt("task", 1, listOf("profile.txt"), state))
            assertTrue(store.restoreAttempt("task", 1, state))
            assertEquals("task-original", file.readText())

            file.writeText("first-good")
            assertTrue(store.beginAttempt("task", 2, listOf("profile.txt"), state))
            file.writeText("second-bad")
            assertTrue(store.beginAttempt("task", 2, listOf("profile.txt"), state))
            assertTrue(store.restoreAttempt("task", 2, state))
            assertEquals("first-good", file.readText())

            val reopened = AgentTaskStore(workspace(root), source).read("task")
            val attempts = reopened.getJSONObject("attempts")
            assertEquals("restored", attempts.getJSONObject("2").getString("status"))
            val recovery = reopened.getJSONArray("recoverySnapshots").getJSONObject(1)
            val failed = workspace(root).resolve("tasks/task/recovery/${recovery.getString("file")}")
            assertEquals("second-bad", failed.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `single attempt snapshot restores direct edits without pre-finalizing`() {
        val root = Files.createTempDirectory("attempt-direct").toFile()
        try {
            val source = sourceRoot(root)
            val existing = source.resolve("existing.txt").also { it.writeText("original") }
            val store = AgentTaskStore(workspace(root), source)
            val state = JSONObject()
            assertTrue(store.beginAttempt("task", 1, listOf("existing.txt", "fresh.txt"), state))
            existing.writeText("attempt edit")
            source.resolve("fresh.txt").writeText("new content")
            assertTrue(store.restoreAttempt("task", 1, state))
            assertEquals("original", existing.readText())
            assertFalse(source.resolve("fresh.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `new and existing files reject independent edits during attempt restore`() {
        val root = Files.createTempDirectory("attempt-conflict").toFile()
        try {
            val source = sourceRoot(root)
            val store = AgentTaskStore(workspace(root), source)
            val state = JSONObject()
            val created = source.resolve("created.txt")
            assertTrue(store.beginAttempt("task", 1, listOf("created.txt"), state))
            created.writeText("failed output")
            assertTrue(store.beginAttempt("task", 1, listOf("created.txt"), state))
            val createdPaths = state.getJSONObject("attempts").getJSONObject("1").getJSONArray("createdPaths")
            assertEquals("created.txt", createdPaths.getString(0))
            assertTrue(store.restoreAttempt("task", 1, state))
            assertFalse(created.exists())
            val recovery = state.getJSONArray("recoverySnapshots").getJSONObject(0)
            val preserved = workspace(root).resolve("tasks/task/recovery/${recovery.getString("file")}")
            assertEquals("failed output", preserved.readText())

            assertTrue(store.beginAttempt("task", 2, listOf("created.txt"), state))
            created.writeText("attempt output")
            assertTrue(store.beginAttempt("task", 2, listOf("created.txt"), state))
            created.writeText("independent edit")
            assertFalse(store.restoreAttempt("task", 2, state))
            assertEquals("independent edit", created.readText())
            val conflict = state.getJSONObject("attempts").getJSONObject("2").getJSONArray("restoreConflicts")
            assertEquals("created.txt", conflict.getString(0))

            val existing = source.resolve("profile.txt").also { it.writeText("original") }
            assertTrue(store.beginAttempt("task", 3, listOf("profile.txt"), state))
            existing.writeText("attempt output")
            assertTrue(store.beginAttempt("task", 3, listOf("profile.txt"), state))
            existing.writeText("independent edit")
            assertFalse(store.restoreAttempt("task", 3, state))
            assertEquals("independent edit", existing.readText())
            assertTrue(runCatching { store.beginAttempt("task", 4, listOf("../outside"), state) }.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `compile failure restores changed files and records incomplete diagnostics`() {
        val root = Files.createTempDirectory("compile-failure").toFile()
        try {
            val source = sourceRoot(root)
            val file = source.resolve("engine.c").also { it.writeText("before") }
            val store = AgentTaskStore(workspace(root), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(toolStarted("edit-1", "edit", JSONObject().put("path", "engine.c")), 1001))
            file.writeText("after")
            assertTrue(task.observe(toolStarted("build-1", "bash",
                JSONObject().put("command", "python3 -m porter host --package demo")), 1002))
            val diagnostic = "ld: error: undefined symbol: foo"
            assertFalse(task.observe(AgentEvent.ToolFinished("build-1", AgentToolState.FAILED, diagnostic), 1003))
            task.stopped(1004)
            assertEquals("before", file.readText())
            val state = store.read(task.id)
            assertEquals("stopped", state.getString("status"))
            assertEquals(1, state.getInt("compileAttempts"))
            assertTrue(state.getString("stopReason").contains("restored"))
            val failure = state.getJSONArray("buildFailures").getJSONObject(0)
            assertEquals(diagnostic, failure.getString("diagnostic"))
            assertFalse(failure.getBoolean("diagnosticComplete"))
            assertEquals("restored", state.getJSONObject("attempts").getJSONObject("1").getString("status"))
            val recovery = state.getJSONArray("recoverySnapshots").getJSONObject(0)
            val failed = workspace(root).resolve("tasks/${task.id}/recovery/${recovery.getString("file")}")
            assertEquals("after", failed.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `unchanged failed change is refused and compile attempts are capped`() {
        val root = Files.createTempDirectory("compile-budget").toFile()
        try {
            val source = sourceRoot(root)
            val file = source.resolve("engine.c").also { it.writeText("before") }
            val store = AgentTaskStore(workspace(root), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(toolStarted("edit-1", "edit", JSONObject().put("path", "engine.c")), 1001))
            file.writeText("bad patch")
            assertTrue(task.observe(toolStarted("build-1", "bash",
                JSONObject().put("command", "python3 -m porter host")), 1002))
            assertFalse(task.observe(AgentEvent.ToolFinished("build-1", AgentToolState.FAILED, "failed"), 1003))
            task.stopped(1004)

            assertTrue(task.observe(toolStarted("edit-2", "edit", JSONObject().put("path", "engine.c")), 2000))
            file.writeText("bad patch")
            val same = toolStarted("build-2", "bash", summary = "{\"command\":\"python3 -m porter host\"}")
            assertFalse(task.observe(same, 2001))
            val state = store.read(task.id)
            assertEquals(1, state.getInt("compileAttempts"))
            assertTrue(state.getString("stopReason").contains("same failed change"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `turn token totals accumulate and compile budget blocks the fourth attempt`() {
        val root = Files.createTempDirectory("turn-budget").toFile()
        try {
            val source = sourceRoot(root)
            val file = source.resolve("engine.c").also { it.writeText("before") }
            val store = AgentTaskStore(workspace(root), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(AgentEvent.TurnDone("one", 1200), 1001))
            assertTrue(task.observe(AgentEvent.TurnDone("two", 1300), 1002))
            val tokens = store.read(task.id)
            assertEquals(2500L, tokens.getLong("generatedTokens"))
            assertTrue(tokens.isNull("reportedCostUsd"))
            assertTrue(task.reportCost(null, 1003))
            assertTrue(store.read(task.id).isNull("reportedCostUsd"))
            assertFalse(task.reportCost(2.0, 1004))
            assertEquals(2.0, store.read(task.id).getDouble("reportedCostUsd"), 0.0)

            val compileTask = AgentTaskTurn(store, "repair", 2000)
            for (attempt in 1..3) {
                val at = 2000L + attempt * 10
                assertTrue(compileTask.observe(toolStarted("edit-$attempt", "edit",
                    JSONObject().put("path", "engine.c")), at))
                file.writeText("good-$attempt")
                assertTrue("attempt $attempt: ${store.read(compileTask.id)}",
                    compileTask.observe(toolStarted("build-$attempt", "bash",
                        JSONObject().put("command", "python3 -m porter host")), at + 1))
                val finished = compileTask.observe(AgentEvent.ToolFinished("build-$attempt",
                    AgentToolState.DONE, "ok"), at + 2)
                if (attempt < 3) assertTrue("finish $attempt: ${store.read(compileTask.id)}", finished)
            }
            assertFalse(compileTask.observe(toolStarted("build-4", "bash",
                JSONObject().put("command", "python3 -m porter host")), 2040))
            val finalState = store.read(compileTask.id)
            assertEquals(3, finalState.getInt("compileAttempts"))
            assertTrue(finalState.getString("stopReason").contains("Compile attempt budget"))
        } finally {
            root.deleteRecursively()
        }
    }
}
