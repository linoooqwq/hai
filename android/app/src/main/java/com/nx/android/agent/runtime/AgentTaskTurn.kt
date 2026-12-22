package com.nx.android.agent.runtime

import com.nx.android.agent.AgentEvent
import com.nx.android.agent.AgentToolState
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

class AgentTaskTurn(private val store: AgentTaskStore, request: String, now: Long) {
    val id: String = UUID.randomUUID().toString()
    private var budget = AgentTaskBudget(startedAtMillis = now)
    private var stopped = false
    private val steps = JSONArray()
    private val pendingAttemptFiles = linkedSetOf<String>()
    private val buildCalls = mutableMapOf<String, Int>()
    private val state = JSONObject()
        .put("request", request)
        .put("schemaVersion", 2)
        .put("titleId", "")
        .put("game", "")
        .put("startedAtMillis", now)
        .put("updatedAtMillis", now)
        .put("status", "running")
        .put("steps", steps)
        .put("plannedSteps", JSONArray()
            .put("Analyze the request")
            .put("Inspect affected files")
            .put("Apply the repair")
            .put("Build or validate the result")
            .put("Leave device validation pending"))
        .put("currentStep", 0)
        .put("reportedCostUsd", JSONObject.NULL)
        .put("generatedTokens", 0)
        .put("toolCalls", 0)
        .put("compileAttempts", 0)
        .put("originals", JSONObject())
        .put("changedPaths", JSONArray())
        .put("buildEvidence", JSONArray())
        .put("buildFailures", JSONArray())
        .put("unresolvedChecks", JSONArray().put("Device validation pending"))

    init { store.write(id, state) }

    fun observe(event: AgentEvent, now: Long): Boolean {
        var allowAfterEvent = false
        when (event) {
            is AgentEvent.ToolStarted -> {
                budget = budget.copy(toolCalls = budget.toolCalls + 1)
                steps.put(JSONObject().put("id", event.card.id).put("description", event.card.name)
                    .put("status", "running").put("verified", false))
                state.put("currentStep", steps.length()).put("toolCalls", budget.toolCalls)
                val editPath = editedPath(event)
                if (editPath != null) {
                    val normalized = runCatching { store.normalizeSourcePath(editPath) }.getOrNull()
                        ?: return stopTurn("Cannot resolve edited path: $editPath", now)
                    if (normalized !in pendingAttemptFiles) {
                        if (!budget.canStart(now, additionalCompiles = 1)) {
                            return stopTurn("Task budget exhausted before editing $normalized", now)
                        }
                        val snapshotted = runCatching {
                            store.beginAttempt(id, budget.compileAttempts + 1, listOf(normalized), state)
                        }.getOrDefault(false)
                        if (!snapshotted) {
                            return stopTurn("Could not snapshot $normalized before editing", now)
                        }
                        pendingAttemptFiles += normalized
                    }
                }
                if (isBuildTool(event)) {
                    val attemptNo = budget.compileAttempts + 1
                    if (!budget.canStart(now, additionalCompiles = 1)) {
                        return stopTurn("Compile attempt budget exhausted before attempt $attemptNo", now)
                    }
                    val snapshotted = runCatching {
                        store.beginAttempt(id, attemptNo, pendingAttemptFiles.toList(), state)
                    }.getOrDefault(false)
                    if (!snapshotted) {
                        return stopTurn("Could not complete pre-compile snapshot for attempt $attemptNo", now)
                    }
                    val duplicate = previousFailedAttempt(attemptNo)
                    if (duplicate != null) {
                        return stopTurn("Refusing to repeat the same failed change from attempt $duplicate", now)
                    }
                    state.optJSONObject("attempts")?.optJSONObject(attemptNo.toString())
                        ?.put("status", "building")
                    budget = budget.copy(compileAttempts = attemptNo)
                    state.put("compileAttempts", budget.compileAttempts)
                    allowAfterEvent = true
                    buildCalls[event.card.id] = attemptNo
                    pendingAttemptFiles.clear()
                }
            }
            is AgentEvent.ToolFinished -> {
                for (index in 0 until steps.length()) {
                    val step = steps.getJSONObject(index)
                    if (step.optString("id") == event.id) {
                        step.put("status", if (event.state == AgentToolState.DONE) "result-unverified" else "failed")
                        step.put("result", event.resultSummary)
                    }
                }
                val attemptNo = buildCalls.remove(event.id)
                if (attemptNo != null) {
                    if (event.state == AgentToolState.FAILED) {
                        recordBuildFailure(attemptNo, event, now)
                        val restored = runCatching { store.restoreAttempt(id, attemptNo, state) }.getOrDefault(false)
                        val attempt = state.optJSONObject("attempts")?.optJSONObject(attemptNo.toString())
                        val conflicts = attempt?.optJSONArray("restoreConflicts") ?: JSONArray()
                        val reason = if (restored) {
                            "Compile attempt $attemptNo failed; restored changed files and stopped for the next turn"
                        } else {
                            val paths = (0 until conflicts.length()).joinToString(", ") { conflicts.optString(it) }
                            "Compile attempt $attemptNo failed; restore blocked for: ${paths.ifBlank { "unknown path" }}"
                        }
                        return stopTurn(reason, now)
                    } else {
                        val attempt = state.optJSONObject("attempts")?.optJSONObject(attemptNo.toString())
                        if (attempt != null) {
                            attempt.put("status", "succeeded")
                            attempt.put("finishedAtMillis", now)
                        }
                        val evidence = state.optJSONArray("buildEvidence")
                            ?: JSONArray().also { state.put("buildEvidence", it) }
                        evidence.put(JSONObject().put("attempt", attemptNo).put("toolCallId", event.id)
                            .put("summary", event.resultSummary).put("atMillis", now))
                    }
                }
            }
            is AgentEvent.TurnDone -> {
                budget = budget.copy(generatedTokens = budget.generatedTokens + event.tokens)
                state.put("generatedTokens", budget.generatedTokens)
                if (!stopped) state.put("status", "finished-unverified")
            }
            is AgentEvent.Failed -> if (!stopped) state.put("status", "failed")
            else -> return true
        }
        state.put("updatedAtMillis", now)
        store.write(id, state)
        return allowAfterEvent || budget.canStart(now)
    }

    fun reportCost(costUsd: Double?, now: Long): Boolean {
        if (costUsd != null && costUsd.isFinite() && costUsd >= 0.0) {
            budget = budget.copy(reportedCostUsd = costUsd)
            state.put("reportedCostUsd", costUsd)
        }
        state.put("updatedAtMillis", now)
        store.write(id, state)
        return budget.canStart(now)
    }

    fun stopped(now: Long) {
        stopped = true
        state.put("status", "stopped").put("updatedAtMillis", now)
        store.write(id, state)
    }

    private fun stopTurn(reason: String, now: Long): Boolean {
        stopped = true
        state.put("status", "stopped").put("stopReason", reason).put("updatedAtMillis", now)
        store.write(id, state)
        return false
    }

    private fun editedPath(event: AgentEvent.ToolStarted): String? {
        if (event.card.name.lowercase() !in EDIT_TOOLS) return null
        val args = event.arguments
        if (args != null) {
            for (key in listOf("path", "file_path", "filePath", "file")) {
                val value = args.optString(key, "").trim()
                if (value.isNotEmpty()) return value
            }
        }
        val match = PATH_IN_SUMMARY.find(event.card.argsSummary) ?: return null
        return unescapeJsonString(match.groupValues[1])
    }

    private fun unescapeJsonString(value: String): String =
        value.replace("\\/", "/").replace("\\\"", "\"").replace("\\\\", "\\")

    private fun isBuildTool(event: AgentEvent.ToolStarted): Boolean {
        val name = event.card.name.lowercase()
        if (name in BUILD_TOOL_NAMES) return true
        val args = event.arguments
        val command = args?.optString("command", "").orEmpty()
            .ifBlank { args?.optString("cmd", "").orEmpty() }
            .ifBlank { args?.optString("script", "").orEmpty() }
            .ifBlank { event.card.argsSummary }
        return BUILD_COMMAND.containsMatchIn(command)
    }

    private fun recordBuildFailure(attemptNo: Int, event: AgentEvent.ToolFinished, now: Long) {
        val attempt = state.optJSONObject("attempts")?.optJSONObject(attemptNo.toString())
        if (attempt != null) {
            attempt.put("status", "failed")
            attempt.put("buildFailed", true)
            attempt.put("diagnostic", event.resultSummary)
            attempt.put("failedAtMillis", now)
        }
        val paths = JSONArray()
        attempt?.optJSONObject("files")?.keys()?.forEach { paths.put(it) }
        val failures = state.optJSONArray("buildFailures")
            ?: JSONArray().also { state.put("buildFailures", it) }
        failures.put(JSONObject().put("attempt", attemptNo).put("toolCallId", event.id)
            .put("diagnostic", event.resultSummary).put("diagnosticComplete", false)
            .put("paths", paths).put("atMillis", now))
    }

    private fun previousFailedAttempt(currentNo: Int): Int? {
        val attempts = state.optJSONObject("attempts") ?: return null
        val currentFiles = attempts.optJSONObject(currentNo.toString())?.optJSONObject("files") ?: return null
        if (currentFiles.length() == 0) return null
        val signature = attemptSignature(currentFiles)
        for (key in attempts.keys()) {
            val number = key.toIntOrNull() ?: continue
            if (number >= currentNo) continue
            val previous = attempts.optJSONObject(key) ?: continue
            if (!previous.optBoolean("buildFailed") && previous.optString("status") != "failed") continue
            val previousFiles = previous.optJSONObject("files") ?: continue
            if (attemptSignature(previousFiles) == signature) return number
        }
        return null
    }

    private fun attemptSignature(files: JSONObject): String =
        files.keys().asSequence().sorted().joinToString("|") { path ->
            val entry = files.getJSONObject(path)
            "$path:${entry.optBoolean("expectedExists")}:${entry.optString("expectedSha256")}"
        }

    private companion object {
        val EDIT_TOOLS = setOf("edit", "write", "apply_patch", "multi_edit", "create_file", "replace")
        val BUILD_TOOL_NAMES = setOf("build", "compile", "gradle", "gradlew", "xcodebuild", "cmake", "ninja")
        val BUILD_COMMAND = Regex(
            "(?:\\S*/)?python3?(?:\\.\\d+)?\\s+-m\\s+porter\\s+(?:host|rebuild-runtime)\\b|" +
                "(?:^|[;&|]\\s*|[\"'])(?:\\./)?gradlew?\\b|" +
                "\\b(?:cargo\\s+(?:build|check|test)|cmake\\s+--build|xcodebuild)\\b",
            RegexOption.IGNORE_CASE,
        )
        val PATH_IN_SUMMARY = Regex("\"(?:path|file_path|filePath|file)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
    }
}
