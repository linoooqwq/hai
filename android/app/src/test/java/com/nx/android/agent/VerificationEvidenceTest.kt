package com.nx.android.agent

import com.nx.android.agent.runtime.VerificationEvidence
import com.nx.android.agent.runtime.VerificationEvidence.LogTail
import com.nx.android.data.Gamespec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The verification evidence block: the case's recent events and the tails of the game's runtime
 * logs, assembled by a pure function and capped by a character budget.
 */
class VerificationEvidenceTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun event(ts: Long, kind: String = Gamespec.EXIT, detail: String = "") = JSONObject().apply {
        put("ts", ts)
        put("kind", kind)
        if (detail.isNotEmpty()) put("detail", detail)
    }

    @Test
    fun `empty input gives no evidence`() {
        assertEquals("", VerificationEvidence.build(emptyList(), emptyList()))
        assertEquals("", VerificationEvidence.build(emptyList(), listOf(LogTail("log.txt", emptyList()))))
        assertEquals("", VerificationEvidence.build(listOf(event(1, "unknown_kind")), emptyList()))
    }

    @Test
    fun `events come first and each log follows with its tail`() {
        val text = VerificationEvidence.build(
            listOf(event(100, Gamespec.EXIT, "code 1"), event(200, Gamespec.REBUILD)),
            listOf(LogTail("log.txt", listOf("a", "b")), LogTail("rebuild.log", listOf("r1"))),
        )

        val events = text.indexOf("recent events (2 of the newest, oldest first):")
        val log = text.indexOf("--- log.txt (last 2 lines) ---")
        val rebuild = text.indexOf("--- rebuild.log (last 1 lines) ---")
        assertTrue(events == 0)
        assertTrue(events < log && log < rebuild)
        assertTrue(text.contains("[100] process_exit: code 1"))
        assertTrue(text.contains("[200] runtime_rebuild"))
        assertTrue(text.contains("--- log.txt (last 2 lines) ---\na\nb\n"))
        assertTrue(text.endsWith("r1"))
        assertFalse(text.contains("truncated"))
    }

    @Test
    fun `only the newest events below the kind filter are kept`() {
        val events = (1..25).map { event(it.toLong()) } + event(99, "something_else")

        val text = VerificationEvidence.build(events, emptyList())

        assertTrue(text.startsWith("recent events (${VerificationEvidence.EVENTS} of the newest"))
        assertFalse(text.contains("[15]"))
        assertTrue(text.contains("[16]"))
        assertTrue(text.contains("[25]"))
        assertFalse(text.contains("something_else"))
    }

    @Test
    fun `each log keeps only its last lines`() {
        val lines = (1..50).map { "line $it" }

        val text = VerificationEvidence.build(emptyList(), listOf(LogTail("log.txt", lines)))

        assertTrue(text.startsWith("--- log.txt (last ${VerificationEvidence.LOG_LINES} lines) ---"))
        assertFalse(text.contains("line 20\n"))
        assertTrue(text.contains("line 21\n"))
        assertTrue(text.endsWith("line 50"))
    }

    @Test
    fun `over the budget the oldest events go first and the cut is marked`() {
        val events = (1..10).map { event(it.toLong(), Gamespec.EXIT, "e$it-" + "x".repeat(120)) }
        val log = LogTail("log.txt", (1..3).map { "L$it-" + "y".repeat(60) })

        val text = VerificationEvidence.build(events, listOf(log), maxChars = 1500)

        assertTrue("within budget: ${text.length}", text.length <= 1500)
        assertTrue(text.endsWith(VerificationEvidence.TRUNCATED))
        assertTrue("the newest event survives", text.contains("e10"))
        assertFalse("the oldest event went first", text.contains("e1-"))
        assertTrue("the events keep their order", text.indexOf("e8") < text.indexOf("e10"))
        assertTrue("the log lines survive whole", text.contains("L1-") && text.contains("L3-"))
        assertTrue("the header counts what is carried", text.startsWith("recent events (8 of the newest"))
    }

    @Test
    fun `over the budget with logs only the logs shorten from the top`() {
        val logs = listOf(
            LogTail("log.txt", (1..10).map { "A$it-" + "a".repeat(80) }),
            LogTail("log.prev.txt", (1..10).map { "B$it-" + "b".repeat(80) }),
        )

        val text = VerificationEvidence.build(emptyList(), logs, maxChars = 1200)

        assertTrue("within budget: ${text.length}", text.length <= 1200)
        assertTrue(text.endsWith(VerificationEvidence.TRUNCATED))
        assertTrue(text.contains("A10"))
        assertTrue(text.contains("B10"))
        assertFalse("the oldest lines went first", text.contains("A1-") || text.contains("B1-"))
        assertTrue("both logs are still there", text.contains("--- log.txt") && text.contains("--- log.prev.txt"))
        assertTrue("the header counts what is carried", Regex("^--- log\\.txt \\(last \\d+ lines\\)").containsMatchIn(text))
    }

    @Test
    fun `a single line over the whole budget is cut inside the line and marked`() {
        val text = VerificationEvidence.build(
            emptyList(),
            listOf(LogTail("log.txt", listOf("z".repeat(5000)))),
            maxChars = 400,
        )

        assertEquals(400, text.length)
        assertTrue(text.endsWith(VerificationEvidence.TRUNCATED))
        assertTrue(text.startsWith("--- log.txt"))
    }

    @Test
    fun `the last line that fits is kept whole while it fits`() {
        val oneLine = "--- log.txt (last 1 lines) ---\n" + "z".repeat(100)

        assertEquals(oneLine, VerificationEvidence.build(emptyList(), listOf(LogTail("log.txt", listOf("z".repeat(100)))), maxChars = 1000))
        assertTrue(VerificationEvidence.build(emptyList(), listOf(LogTail("log.txt", listOf("z".repeat(100)))), maxChars = 40)
            .endsWith(VerificationEvidence.TRUNCATED))
    }

    @Test
    fun `read pulls the case events and the three logs of the pack`() {
        val nxHome = folder.newFolder("nx2a")
        val titleId = "0100000000010000"
        val caseDir = Gamespec.dir(nxHome, titleId).apply { mkdirs() }
        Gamespec.appendEvent(nxHome, titleId, Gamespec.EXIT, "code 1", at = 500L)
        Gamespec.appendEvent(nxHome, titleId, Gamespec.REBUILD, "rebuilt", at = 600L)
        File(caseDir, Gamespec.SPEC_FILE).writeText("# case")
        val pack = folder.newFolder("pack-data")
        File(pack, "log.txt").writeText((1..40).joinToString("\n") { "run line $it" } + "\n")
        File(pack, "log.prev.txt").writeText("previous run\n")
        File(pack, "rebuild.log").writeText("rebuild ok\n")

        val text = VerificationEvidence.read(nxHome, caseDir, pack)

        assertTrue(text.contains("[500] process_exit: code 1"))
        assertTrue(text.contains("[600] runtime_rebuild: rebuilt"))
        assertTrue(text.contains("--- log.txt (last 30 lines) ---"))
        assertTrue(text.contains("run line 11"))
        assertFalse(text.contains("run line 10\n"))
        assertTrue(text.contains("--- log.prev.txt (last 1 lines) ---\nprevious run"))
        assertTrue(text.contains("--- rebuild.log (last 1 lines) ---\nrebuild ok"))
    }

    @Test
    fun `no pack means only the events`() {
        val nxHome = folder.newFolder("nx2a")
        val titleId = "0100000000020000"
        val caseDir = Gamespec.dir(nxHome, titleId).apply { mkdirs() }
        Gamespec.appendEvent(nxHome, titleId, Gamespec.LAUNCH_FAILED, "no binary", at = 700L)

        val text = VerificationEvidence.read(nxHome, caseDir, null)

        assertEquals("recent events (1 of the newest, oldest first):\n  [700] launch_failed: no binary", text)
    }

    @Test
    fun `a case with neither events nor logs reads as empty`() {
        val nxHome = folder.newFolder("nx2a")
        val caseDir = Gamespec.dir(nxHome, "0100000000030000").apply { mkdirs() }
        val pack = folder.newFolder("empty-pack")

        assertEquals("", VerificationEvidence.read(nxHome, caseDir, pack))
    }
}
