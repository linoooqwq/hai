package com.nx.android.agent.runtime

import com.nx.android.agent.AgentEvent
import com.nx.android.agent.AgentToolCard
import com.nx.android.agent.AgentToolState
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskStoreTest {
    @Test
    fun `resume invalidates stale or missing evidence even when marked verified`() {
        val root = Files.createTempDirectory("task-evidence").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val artifact = source.resolve("output").also { it.writeText("built") }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val evidence = JSONObject().put("stepId", "build").put("status", "succeeded").put("artifacts", org.json.JSONArray()
                .put(JSONObject().put("path", "output").put("sha256", AgentTaskStore.hash(artifact.readBytes()))))
            val steps = org.json.JSONArray().put(JSONObject().put("id", "build").put("status", "done")
                .put("verified", true)).put(JSONObject().put("id", "other").put("status", "done")
                .put("verified", true))
            store.write("task", JSONObject().put("schemaVersion", 2).put("steps", steps)
                .put("buildEvidence", org.json.JSONArray().put(evidence)))
            assertEquals(listOf(2), store.resumeCheck("task").reanalyzeSteps)
            artifact.writeText("changed")
            assertEquals(listOf(1, 2), store.prepareResume("task").reanalyzeSteps)
            val saved = store.read("task").getJSONArray("steps")
            assertEquals("pending", saved.getJSONObject(0).getString("status"))
            assertFalse(saved.getJSONObject(0).getBoolean("verified"))
            assertEquals("pending", saved.getJSONObject(1).getString("status"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `state and snapshots survive reopening and conflict prevents restoration`() {
        val root = Files.createTempDirectory("task-store").toFile()
        try {
            val workspace = root.resolve("workspace")
            val source = root.resolve("source").also { it.mkdirs() }
            val file = source.resolve("profile.txt").also { it.writeText("original") }
            val store = AgentTaskStore(workspace, source)
            val state = JSONObject().put("request", "repair").put("titleId", "123")
            store.snapshot("task-1", "profile.txt", state, preEdit = true)
            val reopened = AgentTaskStore(workspace, source)
            val saved = reopened.read("task-1")
            assertEquals("repair", saved.getString("request"))
            assertTrue(reopened.verifyOriginal("task-1", "profile.txt", saved))
            file.writeText("task edit")
            val expected = AgentTaskStore.hash(file.readBytes())
            file.writeText("external edit")
            assertFalse(reopened.restore("task-1", "profile.txt", expected, saved))
            assertEquals("external edit", file.readText())
            file.writeText("task edit")
            assertTrue(reopened.restore("task-1", "profile.txt", expected, saved))
            assertEquals("original", file.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `rejects unsafe paths and corrupted backups`() {
        val root = Files.createTempDirectory("task-store").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            source.resolve("profile").writeText("original")
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val state = JSONObject()
            assertTrue(runCatching { store.snapshot("task", "../outside", state) }.isFailure)
            assertTrue(runCatching { store.snapshot("task", "prod.keys", state) }.isFailure)
            store.snapshot("task", "profile", state)
            val backup = state.getJSONObject("originals").getJSONObject("profile").getString("backup")
            root.resolve("workspace/tasks/task/original/$backup").writeText("corrupted")
            assertFalse(store.verifyOriginal("task", "profile", state))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `restores under lock and preserves pre-restore state for a second restore`() {
        val root = Files.createTempDirectory("task-restore").toFile()
        try {
            val workspace = root.resolve("workspace")
            val source = root.resolve("source").also { it.mkdirs() }
            val file = source.resolve("profile.txt").also { it.writeText("original") }
            val store = AgentTaskStore(workspace, source)
            val state = JSONObject().put("request", "repair")
            store.snapshot("task", "profile.txt", state, preEdit = true)
            file.writeText("edited")
            val editedHash = AgentTaskStore.hash(file.readBytes())
            assertTrue(store.restore("task", "profile.txt", editedHash, state))
            assertEquals("original", file.readText())
            val recovery = state.getJSONArray("recoverySnapshots").getJSONObject(0)
            val recoveryFile = workspace.resolve("tasks/task/recovery/${recovery.getString("file")}")
            assertEquals("edited", recoveryFile.readText())
            assertFalse(store.restore("task", "profile.txt", editedHash, state))
            assertEquals("original", file.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `lists tasks and requests reanalysis when a completed step has no evidence`() {
        val root = Files.createTempDirectory("task-check").toFile()
        try {
            val workspace = root.resolve("workspace")
            val source = root.resolve("source").also { it.mkdirs() }
            val store = AgentTaskStore(workspace, source)
            val state = JSONObject()
                .put("request", "repair")
                .put("titleId", "123")
                .put("status", "finished-unverified")
                .put("updatedAtMillis", 42L)
                .put("steps", org.json.JSONArray().put(JSONObject()
                    .put("id", "build").put("description", "Build app").put("status", "done")))
            store.write("task-one", state)
            assertEquals("task-one", store.list().single().id)
            val check = store.resumeCheck("task-one", request = "repair", titleId = "123")
            assertTrue(check.canContinue)
            assertEquals(listOf(1), check.reanalyzeSteps)
            assertFalse(store.resumeCheck("task-one", request = "different").canContinue)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `agent task turn build evidence is verifiable and survives resume`() {
        val root = Files.createTempDirectory("task-evidence-e2e").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val file = source.resolve("engine.c").also { it.writeText("before") }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("edit-1", "edit", "", AgentToolState.RUNNING),
                JSONObject().put("path", "engine.c")), 1001))
            file.writeText("after")
            assertTrue(task.observe(AgentEvent.ToolFinished("edit-1", AgentToolState.DONE, "ok"), 1002))
            assertTrue(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("build-1", "bash", "python3 -m porter host", AgentToolState.RUNNING),
                JSONObject().put("command", "python3 -m porter host")), 1003))
            assertTrue(task.observe(AgentEvent.ToolFinished("build-1", AgentToolState.DONE, "built"), 1004))
            val state = store.read(task.id)
            val evidence = state.getJSONArray("buildEvidence").getJSONObject(0)
            assertEquals("build-1", evidence.getString("stepId"))
            assertEquals("succeeded", evidence.getString("status"))
            val artifact = evidence.getJSONArray("artifacts").getJSONObject(0)
            assertEquals("engine.c", artifact.getString("path"))
            assertEquals(AgentTaskStore.hash(file.readBytes()), artifact.getString("sha256"))

            val steps = state.getJSONArray("steps")
            val buildStep = (0 until steps.length())
                .map { steps.getJSONObject(it) }
                .single { it.getString("id") == "build-1" }
            assertEquals("done", buildStep.getString("status"))
            assertTrue(buildStep.getBoolean("verified"))
            assertTrue(store.resumeCheck(task.id).reanalyzeSteps.isEmpty())

            file.writeText("changed")
            val updated = store.read(task.id)
            val changed = updated.getJSONArray("changedPaths")
            for (index in 0 until changed.length()) {
                val entry = changed.getJSONObject(index)
                if (entry.getString("path") == "engine.c") {
                    entry.put("sha256", AgentTaskStore.hash(file.readBytes()))
                }
            }
            store.write(task.id, updated)
            val stale = store.resumeCheck(task.id).reanalyzeSteps
            assertEquals(listOf(2), stale)
            assertTrue(store.prepareResume(task.id).reanalyzeSteps.isNotEmpty())
            val saved = store.read(task.id).getJSONArray("steps").getJSONObject(stale.single() - 1)
            assertEquals("pending", saved.getString("status"))
            assertEquals("done", saved.getString("previousStatus"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `legacy build evidence stays compatible without resetting steps`() {
        val root = Files.createTempDirectory("task-legacy-evidence").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val steps = JSONArray().put(JSONObject().put("id", "build-1").put("status", "done")
                .put("verified", true))
            val evidence = JSONArray().put(JSONObject().put("attempt", 1).put("toolCallId", "build-1")
                .put("summary", "built").put("atMillis", 1L))
            store.write("legacy", JSONObject().put("schemaVersion", 2).put("steps", steps)
                .put("buildEvidence", evidence))
            assertTrue(store.resumeCheck("legacy").reanalyzeSteps.isEmpty())
            assertTrue(store.prepareResume("legacy").reanalyzeSteps.isEmpty())
            assertEquals("done", store.read("legacy").getJSONArray("steps").getJSONObject(0).getString("status"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `tool-start snapshots default to non-pre-edit and refuse restoration`() {
        val root = Files.createTempDirectory("task-pre-edit-store").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val file = source.resolve("profile.txt").also { it.writeText("original") }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val state = JSONObject()
            store.snapshot("task", "profile.txt", state)
            val entry = state.getJSONObject("originals").getJSONObject("profile.txt")
            assertFalse(entry.getBoolean("preEdit"))
            assertEquals("tool-started", entry.getString("capture"))
            file.writeText("edited")
            val editedHash = AgentTaskStore.hash(file.readBytes())
            assertFalse(store.restore("task", "profile.txt", editedHash, state))
            assertEquals("edited", file.readText())
            val preEdit = JSONObject(state.toString())
            preEdit.getJSONObject("originals").getJSONObject("profile.txt").put("preEdit", true)
            assertTrue(store.restore("task", "profile.txt", editedHash, preEdit))
            assertEquals("original", file.readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
