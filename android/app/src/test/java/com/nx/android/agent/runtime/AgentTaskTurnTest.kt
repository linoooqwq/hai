package com.nx.android.agent.runtime

import com.nx.android.agent.AgentEvent
import com.nx.android.agent.AgentFailure
import com.nx.android.agent.AgentToolCard
import com.nx.android.agent.AgentToolState
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskTurnTest {
    private fun toolStarted(id: String, name: String, args: JSONObject? = null, summary: String = "") =
        AgentEvent.ToolStarted(AgentToolCard(id, name, summary, AgentToolState.RUNNING), args)

    @Test
    fun `reopening a task restores cumulative budget`() {
        val root = Files.createTempDirectory("task-resume-budget").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val first = AgentTaskTurn(store, "repair", 1000)
            repeat(2) { first.observe(AgentEvent.TurnDone("", 10_000), 1001L + it) }
            first.reportCost(2.0, 1003)
            val resumed = AgentTaskTurn(store, "repair", 2000, taskId = first.id)
            assertFalse(resumed.canStart(2000))
            assertEquals(first.id, resumed.id)
            assertEquals(20_000L, store.read(first.id).getLong("generatedTokens"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `continuing task inherits tool and compile attempts from first message`() {
        val root = Files.createTempDirectory("task-cross-turn-budget").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val first = AgentTaskTurn(store, "repair", 1000)
            repeat(2) { index ->
                assertTrue(first.observe(AgentEvent.ToolStarted(
                    AgentToolCard("read-$index", "read", "", AgentToolState.RUNNING)), 1001L + index))
                assertTrue(first.observe(AgentEvent.ToolFinished("read-$index", AgentToolState.DONE, "ok"), 1003L + index))
            }
            val continued = AgentTaskTurn(store, "continue", 2000, taskId = first.id)
            assertTrue(continued.observe(AgentEvent.ToolStarted(
                AgentToolCard("read-2", "read", "", AgentToolState.RUNNING)), 2001))
            assertEquals(3, store.read(first.id).getInt("toolCalls"))
            assertEquals(first.id, continued.id)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `exhausted output budget stops the task and reports a budget code`() {
        val root = Files.createTempDirectory("task-result-after-budget").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("last", "read", "", AgentToolState.RUNNING)), 1001))
            assertTrue(task.observe(AgentEvent.ToolFinished("last", AgentToolState.DONE, "result"), 1002))
            assertFalse(task.observe(AgentEvent.TurnDone("finished", 20_000), 1003))
            assertEquals(AgentFailure.BUDGET, task.failureCode)
            assertFalse(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("new", "read", "", AgentToolState.RUNNING)), 1004))
            assertEquals("stopped", store.read(task.id).getString("status"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `negative token reports do not reduce generated tokens`() {
        val root = Files.createTempDirectory("task-negative-tokens").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(AgentEvent.TurnDone("done", -500), 1001))
            assertEquals(0L, store.read(task.id).getLong("generatedTokens"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `streaming usage stops a turn at the output token budget`() {
        val root = Files.createTempDirectory("task-stream-budget").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(AgentEvent.UsageUpdated(100, 1000, 15_000), 1001))
            assertFalse(task.observe(AgentEvent.UsageUpdated(200, 1000, 20_000), 1002))
            assertEquals(AgentFailure.BUDGET, task.failureCode)
            assertEquals("stopped", store.read(task.id).getString("status"))
            assertEquals(20_000L, store.read(task.id).getLong("generatedTokens"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `streamed tokens are not counted twice when the turn settles`() {
        val root = Files.createTempDirectory("task-stream-count").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(AgentEvent.UsageUpdated(100, 1000, 4_000), 1001))
            assertTrue(task.observe(AgentEvent.UsageUpdated(200, 1000, 7_500), 1002))
            assertTrue(task.observe(AgentEvent.TurnDone("done", 7_500), 1003))
            assertEquals(7_500L, store.read(task.id).getLong("generatedTokens"))
            // A turn that never streamed usage still counts its reported tokens.
            assertTrue(task.observe(AgentEvent.TurnDone("next", 500), 1004))
            assertEquals(8_000L, store.read(task.id).getLong("generatedTokens"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `after stop receiving TurnDone does not double-count`() {
        val root = Files.createTempDirectory("task-stop-turn-done").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val task = AgentTaskTurn(store, "repair", 1000)
            assertTrue(task.observe(AgentEvent.UsageUpdated(100, 1000, 15_000), 1001))
            assertFalse(task.observe(AgentEvent.UsageUpdated(200, 1000, 20_000), 1002))
            assertEquals(AgentFailure.BUDGET, task.failureCode)
            assertTrue(task.observe(AgentEvent.TurnDone("done", 25_000), 1003))
            val state = store.read(task.id)
            assertEquals(20_000L, state.getLong("generatedTokens"))
            assertEquals("stopped", state.getString("status"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `real build entry points count as compile attempts`() {
        val root = Files.createTempDirectory("task-build-detection").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            source.resolve("engine.c").writeText("before")
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val commands = listOf(
                "bash packaging/android-apk/build_apk.sh debug",
                "sh packaging/android-apk/build_apk.sh",
                "python3 nxnative/dm/android/build.py --game 0100000000000000",
                "python3 -m porter port --game 0100000000000000",
                "python -m porter host",
                "python3 -m porter rebuild-runtime",
                "make -j4",
                "make -C nxnative/dm/android",
                "make all",
                "./build.sh",
                "bash -c \"make -j4\"",
                "cd nxnative/dm/android && make -j4",
                "cd nxnative/dm/android && ./gradlew assembleDebug",
                "bash -lc \"make -j4\"",
                "sh -lc 'python3 -m porter host'",
                "bash -lc \"cmake --build build\"",
                "./gradlew :android:testDebugUnitTest",
                "env FOO=bar ./gradlew assembleDebug",
                "cargo build",
                "cmake --build build",
                "ninja",
            )
            commands.forEachIndexed { index, command ->
                val task = AgentTaskTurn(store, "repair-$index", 1000L + index)
                assertTrue("build not detected: $command", task.observe(AgentEvent.ToolStarted(
                    AgentToolCard("build-$index", "bash", command, AgentToolState.RUNNING),
                    JSONObject().put("command", command)), 1001L + index))
                assertEquals("compile attempts for $command", 1, store.read(task.id).getInt("compileAttempts"))
            }
            val nonBuilds = listOf(
                "make install",
                "make clean",
                "make -C nxnative/dm/android clean",
                "make PREFIX=/usr install",
                "echo make install",
                "python3 -m porter tools --download",
                "cargo clean",
                "grep -n make file",
                "cd nxnative/dm/android && ls",
                "bash -lc \"make install\"",
                "bash -lc \"echo hello\"",
            )
            nonBuilds.forEachIndexed { index, command ->
                val task = AgentTaskTurn(store, "plain-$index", 5000L + index)
                assertTrue("ordinary command failed: $command", task.observe(AgentEvent.ToolStarted(
                    AgentToolCard("plain-$index", "bash", command, AgentToolState.RUNNING),
                    JSONObject().put("command", command)), 5001L + index))
                assertEquals("not a build: $command", 0, store.read(task.id).getInt("compileAttempts"))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `build detection reads real JSONObject command arguments and summary fallback`() {
        val root = Files.createTempDirectory("task-build-args").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val real = AgentTaskTurn(store, "real", 1000)
            assertTrue(real.observe(AgentEvent.ToolStarted(
                AgentToolCard("b1", "bash", "{\"command\":\"make -j4\"}", AgentToolState.RUNNING),
                JSONObject().put("command", "make -j4")), 1001))
            assertEquals(1, store.read(real.id).getInt("compileAttempts"))

            val nested = AgentTaskTurn(store, "nested", 2000)
            assertTrue(nested.observe(AgentEvent.ToolStarted(
                AgentToolCard("b2", "bash", "", AgentToolState.RUNNING),
                JSONObject().put("command", JSONObject().put("command", "python3 -m porter host"))), 2001))
            assertEquals(1, store.read(nested.id).getInt("compileAttempts"))

            val summary = AgentTaskTurn(store, "summary", 3000)
            assertTrue(summary.observe(AgentEvent.ToolStarted(
                AgentToolCard("b3", "bash", "{\"command\":\"make -j4\"}", AgentToolState.RUNNING), null), 3001))
            assertEquals(1, store.read(summary.id).getInt("compileAttempts"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `unrecognised source changes are folded into the build attempt`() {
        val root = Files.createTempDirectory("task-build-fallback").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            source.resolve("engine.c").writeText("base")
            val missed = source.resolve("missed.c").also { it.writeText("base") }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            // A change no edit heuristic saw (e.g. a shell form the scanner does not know).
            missed.writeText("edited")
            assertTrue(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("build-1", "bash", "make -j4", AgentToolState.RUNNING),
                JSONObject().put("command", "make -j4")), 1001))
            val state = store.read(task.id)
            val files = state.getJSONObject("attempts").getJSONObject("1").getJSONObject("files")
            assertTrue("missed.c is folded into the attempt", files.has("missed.c"))
            assertFalse("an untouched file is not folded", files.has("engine.c"))
            val changed = state.getJSONArray("changedPaths")
            assertEquals("missed.c", changed.getJSONObject(0).getString("path"))
            // The failed build's changes are rolled back to the pre-build content.
            missed.writeText("built")
            assertFalse(task.observe(AgentEvent.ToolFinished("build-1", AgentToolState.FAILED, "error: boom"), 1002))
            assertEquals("edited", missed.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `build evidence covers folded changes and build outputs are not folded again`() {
        val root = Files.createTempDirectory("task-build-fallback-ok").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val missed = source.resolve("missed.c").also { it.writeText("base") }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            missed.writeText("edited")
            assertTrue(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("build-1", "bash", "make -j4", AgentToolState.RUNNING),
                JSONObject().put("command", "make -j4")), 1001))
            // The build itself writes an output file.
            source.resolve("generated.c").writeText("built")
            assertTrue(task.observe(AgentEvent.ToolFinished("build-1", AgentToolState.DONE, "built"), 1002))
            val evidence = store.read(task.id).getJSONArray("buildEvidence").getJSONObject(0)
            val artifacts = evidence.getJSONArray("artifacts")
            assertEquals("missed.c", artifacts.getJSONObject(0).getString("path"))
            assertEquals(AgentTaskStore.hash(missed.readBytes()), artifacts.getJSONObject(0).getString("sha256"))
            // Outputs written by the build itself are not edits of the next attempt.
            assertTrue(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("build-2", "bash", "make -j4", AgentToolState.RUNNING),
                JSONObject().put("command", "make -j4")), 1003))
            val files = store.read(task.id).getJSONObject("attempts").getJSONObject("2").getJSONObject("files")
            assertFalse(files.has("generated.c"))
            assertFalse(files.has("missed.c"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `unrelated file created during the task is not rolled back by a failed build`() {
        val root = Files.createTempDirectory("task-build-unrelated").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            source.resolve("engine.c").writeText("base")
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            val caseDir = source.resolve("gamespec")
            caseDir.mkdirs()
            val caseFile = caseDir.resolve("case-notes.md")
            caseFile.writeText("task note")
            assertTrue(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("build-1", "bash", "make -j4", AgentToolState.RUNNING),
                JSONObject().put("command", "make -j4")), 1001))
            val state = store.read(task.id)
            val files = state.getJSONObject("attempts").getJSONObject("1").getJSONObject("files")
            assertFalse("a new untracked file is not folded into the attempt", files.has("gamespec/case-notes.md"))
            assertEquals(0, state.getJSONArray("changedPaths").length())
            assertTrue(state.getJSONArray("warnings").getJSONObject(0).getString("message")
                .contains("gamespec/case-notes.md"))
            caseFile.writeText("edited during the build")
            assertFalse(task.observe(AgentEvent.ToolFinished("build-1", AgentToolState.FAILED, "error: boom"), 1002))
            assertEquals("edited during the build", caseFile.readText())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `obvious build outputs are not recorded as build evidence artifacts`() {
        val root = Files.createTempDirectory("task-build-output-evidence").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            source.resolve("engine.c").writeText("base")
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            val command = "make -j4 > build.log 2>&1"
            assertTrue(task.observe(AgentEvent.ToolStarted(
                AgentToolCard("build-1", "bash", command, AgentToolState.RUNNING),
                JSONObject().put("command", command)), 1001))
            source.resolve("build.log").writeText("done")
            source.resolve("generated").mkdirs()
            source.resolve("generated/table.o").writeText("obj")
            assertTrue(task.observe(AgentEvent.ToolFinished("build-1", AgentToolState.DONE, "done"), 1002))
            val evidence = store.read(task.id).getJSONArray("buildEvidence").getJSONObject(0)
            assertEquals(0, evidence.getJSONArray("artifacts").length())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `records the selected game at turn creation`() {
        val root = Files.createTempDirectory("task-game").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val task = AgentTaskTurn(store, "repair", 1000, "0100000000000001", "Selected game")
            val state = store.read(task.id)
            assertEquals("0100000000000001", state.getString("titleId"))
            assertEquals("Selected game", state.getString("game"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `records tool results and stops at the call ceiling`() {
        val root = Files.createTempDirectory("task-turn").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val task = AgentTaskTurn(store, "repair", 1000)
            repeat(80) { index ->
                val card = AgentToolCard("$index", "read", "", AgentToolState.RUNNING)
                val allowed = task.observe(AgentEvent.ToolStarted(card), 1001)
                if (index == 79) assertTrue(allowed)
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

    @Test
    fun `canResume follows the remaining task budget`() {
        val root = Files.createTempDirectory("task-can-resume").toFile()
        try {
            val store = AgentTaskStore(root, root)
            val open = AgentTaskTurn(store, "repair", 1000)
            assertTrue(AgentTaskTurn.canResume(store, open.id, 1001))
            assertFalse(AgentTaskTurn.canResume(store, open.id, 1000 + AgentTaskBudget.WALL_MILLIS))
            val spent = AgentTaskTurn(store, "repair", 2000)
            spent.observe(AgentEvent.TurnDone("done", 20_000), 2001)
            assertFalse(AgentTaskTurn.canResume(store, spent.id, 2002))
            assertFalse(AgentTaskTurn.canResume(store, "missing", 2002))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `shell edits are discovered across common shell forms`() {
        val cases = listOf(
            "sed -i.bak 's/a/b/' profile.txt" to listOf("profile.txt"),
            "sed --in-place -e 's/a/b/' profile.txt" to listOf("profile.txt"),
            "sed -i 's/a/b/' file.txt 2>/dev/null" to listOf("file.txt"),
            "python -c \"open('py.txt','w').write('x')\"" to listOf("py.txt"),
            "python3 -c \"from pathlib import Path; Path('p.txt').write_text('x')\"" to listOf("p.txt"),
            "echo x | tee out.txt" to listOf("out.txt"),
            "cp src.txt dest.txt" to listOf("dest.txt"),
            "mv old.txt new.txt" to listOf("old.txt", "new.txt"),
            "awk -i inplace '{print}' file.txt" to listOf("file.txt"),
            "dd if=src.bin of=dest.bin" to listOf("dest.bin"),
            "echo ok 2>&1" to emptyList(),
            "cat file.txt > out.txt 2>&1" to listOf("out.txt"),
        )
        cases.forEachIndexed { index, (command, expected) ->
            val root = Files.createTempDirectory("task-shell-forms-$index").toFile()
            try {
                val source = root.resolve("source").also { it.mkdirs() }
                val store = AgentTaskStore(root.resolve("workspace"), source)
                val task = AgentTaskTurn(store, "repair", 1000L + index)
                assertTrue("shell command rejected: $command", task.observe(AgentEvent.ToolStarted(
                    AgentToolCard("shell-$index", "bash", command, AgentToolState.RUNNING),
                    JSONObject().put("command", command)), 1001L + index))
                val originals = store.read(task.id).optJSONObject("originals")
                val actual = originals?.keys()?.asSequence()?.toList()?.sorted().orEmpty()
                assertEquals("tracked paths for $command", expected.sorted(), actual)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun `multi-file edits snapshot and record every changed path`() {
        val root = Files.createTempDirectory("task-multi-edit").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val patch = "*** Begin Patch\n*** Update File: a.txt\n@@\n-old\n+new\n" +
                "*** Update File: b.txt\n@@\n-old\n+new\n*** End Patch"
            val cases = listOf(
                Triple("apply_patch", JSONObject().put("input", patch), listOf("a.txt", "b.txt")),
                Triple("multi_edit", JSONObject().put("edits", JSONArray()
                    .put(JSONObject().put("file_path", "c.txt"))
                    .put(JSONObject().put("file_path", "d.txt"))), listOf("c.txt", "d.txt")),
            )
            cases.forEachIndexed { index, (name, args, expected) ->
                val task = AgentTaskTurn(store, "repair-$index", 1000L + index)
                assertTrue("edit rejected: $name", task.observe(AgentEvent.ToolStarted(
                    AgentToolCard("edit-$index", name, "", AgentToolState.RUNNING), args), 1001L + index))
                val originals = store.read(task.id).optJSONObject("originals")
                val tracked = originals?.keys()?.asSequence()?.toList()?.sorted().orEmpty()
                assertEquals("snapshots for $name", expected.sorted(), tracked)
                for (path in expected) source.resolve(path).writeText("edited")
                assertTrue(task.observe(AgentEvent.ToolFinished("edit-$index", AgentToolState.DONE, "ok"),
                    1002L + index))
                val changed = store.read(task.id).getJSONArray("changedPaths")
                val paths = (0 until changed.length()).map { changed.getJSONObject(it).getString("path") }.sorted()
                assertEquals("changed paths for $name", expected.sorted(), paths)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `shell edits are snapshotted and included in attempt rollback`() {
        val root = Files.createTempDirectory("task-shell-edit").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val file = source.resolve("profile.txt").also { it.writeText("before") }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            val shell = AgentEvent.ToolStarted(AgentToolCard("shell", "bash", "sed -i s/a/b/ profile.txt",
                AgentToolState.RUNNING), JSONObject().put("command", "sed -i s/a/b/ profile.txt"))
            assertTrue(task.observe(shell, 1001))
            file.writeText("after")
            assertTrue(task.observe(AgentEvent.ToolFinished("shell", AgentToolState.DONE, "ok"), 1002))
            assertEquals("profile.txt", store.read(task.id).getJSONArray("changedPaths")
                .getJSONObject(0).getString("path"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `result and failed diagnostics are bounded with accurate completeness`() {
        val root = Files.createTempDirectory("task-bounded-result").toFile()
        try {
            val source = root.resolve("source").also { it.mkdirs() }
            val file = source.resolve("profile.txt").also { it.writeText("before") }
            val store = AgentTaskStore(root.resolve("workspace"), source)
            val task = AgentTaskTurn(store, "repair", 1000)
            val longText = "head" + "x".repeat(5000) + "tail"
            assertTrue(task.observe(toolStarted("edit", "edit", JSONObject().put("path", "profile.txt")), 1001))
            file.writeText("after")
            assertTrue(task.observe(toolStarted("build", "bash", JSONObject().put("command", "make")), 1002))
            assertFalse(task.observe(AgentEvent.ToolFinished("build", AgentToolState.FAILED, longText), 1003))
            val state = store.read(task.id)
            val diagnostic = state.getJSONArray("buildFailures").getJSONObject(0)
            assertTrue(diagnostic.getString("diagnostic").length <= 4000)
            assertFalse(diagnostic.getBoolean("diagnosticComplete"))
            assertTrue(diagnostic.getString("diagnostic").contains("truncated"))
            val attempt = state.getJSONObject("attempts").getJSONObject("1")
            assertFalse(attempt.has("diagnostic"))
            assertEquals(0, attempt.getInt("failureIndex"))
            assertFalse(attempt.getBoolean("diagnosticComplete"))
        } finally {
            root.deleteRecursively()
        }
    }
}
