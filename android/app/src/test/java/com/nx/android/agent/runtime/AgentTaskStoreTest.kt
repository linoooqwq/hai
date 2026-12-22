package com.nx.android.agent.runtime

import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskStoreTest {
    @Test
    fun `state and snapshots survive reopening and conflict prevents restoration`() {
        val root = Files.createTempDirectory("task-store").toFile()
        try {
            val workspace = root.resolve("workspace")
            val source = root.resolve("source").also { it.mkdirs() }
            val file = source.resolve("profile.txt").also { it.writeText("original") }
            val store = AgentTaskStore(workspace, source)
            val state = JSONObject().put("request", "repair").put("titleId", "123")
            store.snapshot("task-1", "profile.txt", state)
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
            store.snapshot("task", "profile.txt", state)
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
}
