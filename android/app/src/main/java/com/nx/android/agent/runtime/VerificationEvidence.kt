package com.nx.android.agent.runtime

import com.nx.android.data.GameLog
import com.nx.android.data.Gamespec
import org.json.JSONObject
import java.io.File

/**
 * The verification evidence that rides in the next turn: the latest entries of a case's event log
 * (events.jsonl) and the tails of that game's runtime logs (log.txt, log.prev.txt, rebuild.log).
 *
 * This is read-only context: the assistant sees what the phone recorded after the player ran the
 * game and states it back; it never starts a fix on its own from it.
 */
internal object VerificationEvidence {

    /** How many of the newest events are carried */
    const val EVENTS = 10

    /** How many trailing lines of each log are carried */
    const val LOG_LINES = 30

    /** The whole block's budget, the same idea as DEVICE_STATE_CHARS */
    const val MAX_CHARS = 4000

    /** The marker written where the text crosses the budget */
    const val TRUNCATED = "\n... (truncated)"

    /** The three kinds the app records in events.jsonl: process exit, runtime rebuild, launch failure */
    private val KINDS = setOf(Gamespec.EXIT, Gamespec.REBUILD, Gamespec.LAUNCH_FAILED)

    /** One log's tail: the log's file name (log.txt, log.prev.txt, rebuild.log) and its last lines */
    data class LogTail(val name: String, val lines: List<String>)

    /**
     * Pure function: the evidence text, or "" when there is nothing (no event, no log line).
     *
     * Only the newest [EVENTS] events are kept; unknown event kinds and malformed entries are
     * skipped. Each log keeps its last [LOG_LINES] lines. The text is capped at [maxChars]:
     * when it is longer the oldest events are dropped first, then each log is shortened from the
     * top so its newest lines survive, and the truncation is marked in the text.
     */
    fun build(
        events: List<JSONObject>,
        logs: List<LogTail>,
        maxChars: Int = MAX_CHARS,
        maxEvents: Int = EVENTS,
        maxLogLines: Int = LOG_LINES,
    ): String {
        val keptEvents = events.filter { it.optString("kind") in KINDS }.takeLast(maxEvents).toMutableList()
        val keptLogs = logs
            .map { tail -> tail.name to tail.lines.takeLast(maxLogLines) }
            .filter { it.second.isNotEmpty() }
            .toMutableList()
        var cut = false
        while (true) {
            val text = render(keptEvents, keptLogs)
            val room = maxChars - if (cut) TRUNCATED.length else 0
            if (text.length <= room) return if (cut) text + TRUNCATED else text
            cut = true
            when {
                keptEvents.isNotEmpty() -> keptEvents.removeAt(0)
                keptLogs.any { it.second.size > 1 } -> {
                    // the longest log gives up its oldest line (the logs keep their order)
                    val longest = keptLogs.indices.maxByOrNull { keptLogs[it].second.size }!!
                    keptLogs[longest] = keptLogs[longest].first to keptLogs[longest].second.drop(1)
                }
                else -> {
                    // one header plus one line still too long: cut the text itself
                    val left = maxChars - TRUNCATED.length
                    return if (left <= 0) TRUNCATED.take(maxChars)
                    else text.trimEnd().take(left).trimEnd() + TRUNCATED
                }
            }
        }
    }

    /** The text as it stands: the events first (newest last, like events.jsonl itself), then each log's tail */
    private fun render(events: List<JSONObject>, logs: List<Pair<String, List<String>>>): String {
        val sb = StringBuilder()
        if (events.isNotEmpty()) {
            sb.append("recent events (").append(events.size).append(" of the newest, oldest first):\n")
            for (e in events) sb.append("  ").append(eventLine(e)).append('\n')
        }
        for ((name, lines) in logs) {
            sb.append("--- ").append(name).append(" (last ").append(lines.size).append(" lines) ---\n")
            for (line in lines) sb.append(line).append('\n')
        }
        return sb.toString().trimEnd('\n')
    }

    /** One event: `[ts] kind: detail` (the detail is what appendEvent wrote, at most 300 chars) */
    private fun eventLine(e: JSONObject): String {
        val sb = StringBuilder()
        sb.append('[').append(e.optLong("ts", 0L)).append("] ").append(e.optString("kind"))
        val detail = e.optString("detail")
        if (detail.isNotBlank()) sb.append(": ").append(detail)
        return sb.toString()
    }

    /**
     * Reads the evidence for the case in [caseDir] from the game's data pack: Gamespec.events() for
     * the event log and GameLog.logs(pack) for the three logs' tails. Empty when the pack has no
     * log and the case has no event. A failure reading anything yields what was read so far.
     */
    fun read(nxHome: File, caseDir: File, pack: File?): String {
        val titleId = caseDir.name
        val events = runCatching { Gamespec.events(nxHome, titleId) }.getOrDefault(emptyList())
        val logs = runCatching {
            if (pack == null) emptyList() else GameLog.logs(pack).mapNotNull { (name, file) ->
                GameLog.tail(file, LOG_LINES)?.let { LogTail(name, it) }
            }
        }.getOrDefault(emptyList())
        return build(events, logs)
    }
}
