package com.nx.android.agent.runtime

import com.nx.android.agent.AgentEvent
import com.nx.android.agent.AgentFailure
import com.nx.android.agent.AgentToolState
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

class AgentTaskTurn(
    private val store: AgentTaskStore,
    request: String,
    now: Long,
    titleId: String = "",
    game: String = "",
    taskId: String? = null,
) {
    val id: String = taskId ?: UUID.randomUUID().toString()
    private val existing = taskId?.let { runCatching { store.read(it) }.getOrNull() }
    private var budget = restoredBudget(existing, now)
    private var stopped = false
    private var stopFailure: AgentFailure? = null
    private val state = existing ?: JSONObject()
        .put("request", request)
        .put("schemaVersion", 2)
        .put("titleId", titleId)
        .put("game", game)
        .put("startedAtMillis", now)
        .put("updatedAtMillis", now)
        .put("status", "running")
        .put("steps", JSONArray())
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
    private val steps = state.optJSONArray("steps") ?: JSONArray().also { state.put("steps", it) }
    private val pendingAttemptFiles = linkedSetOf<String>()
    private val buildCalls = mutableMapOf<String, Int>()
    private val editCalls = mutableMapOf<String, String>()
    // The source tree when the task started: a build compares against it to
    // catch changes the shell edit heuristics missed.
    private var sourceBaseline: Map<String, String>? =
        runCatching { store.sourceManifest() }.getOrNull()
    // Tokens the current turn has already reported through streaming usage events.
    private var streamedTokens = 0L

    init {
        state.put("status", "running").put("updatedAtMillis", now)
        if (state.optString("titleId").isBlank() && titleId.isNotBlank()) state.put("titleId", titleId)
        if (state.optString("game").isBlank() && game.isNotBlank()) state.put("game", game)
        store.write(id, state)
    }

    val failureCode: AgentFailure? get() = stopFailure

    fun canStart(now: Long): Boolean = !stopped && budget.canStart(now)

    fun observe(event: AgentEvent, now: Long): Boolean {
        var dirty = false
        when (event) {
            is AgentEvent.ToolStarted -> {
                val build = isBuildTool(event)
                if (!budget.canStart(now, additionalToolCalls = 1, additionalCompiles = if (build) 1 else 0)) {
                    return stopTurn("Task budget exhausted before ${event.card.name}", now, AgentFailure.BUDGET)
                }
                budget = budget.copy(toolCalls = budget.toolCalls + 1)
                steps.put(JSONObject().put("id", event.card.id).put("description", event.card.name)
                    .put("status", "running").put("verified", false))
                state.put("currentStep", steps.length()).put("toolCalls", budget.toolCalls)
                dirty = true
                val editPaths = (editedPaths(event) + shellEditedPaths(event, now)).distinct()
                for (path in editPaths) {
                    val normalized = runCatching { store.normalizeSourcePath(path) }.getOrNull()
                    if (normalized == null) {
                        warn("Cannot resolve edited path: $path", now)
                        continue
                    }
                    if (store.isExistingDirectory(normalized)) {
                        warn("Skipping directory path: $normalized", now)
                        continue
                    }
                    if (normalized !in pendingAttemptFiles) {
                        val snapshotted = runCatching {
                            if (!state.optJSONObject("originals")?.has(normalized).orFalse()) {
                                store.snapshot(id, normalized, state)
                            }
                            store.beginAttempt(id, budget.compileAttempts + 1, listOf(normalized), state)
                        }.getOrDefault(false)
                        if (!snapshotted) {
                            return stopTurn("Could not snapshot $normalized before editing", now,
                                AgentFailure.TASK_STOPPED)
                        }
                        pendingAttemptFiles += normalized
                    }
                    editCalls[event.card.id] = (editCalls[event.card.id].orEmpty() + normalized + "\n")
                }
                if (build) {
                    val attemptNo = budget.compileAttempts + 1
                    val missed = unrecognizedSourceChanges()
                    for (path in missed.untrackedNew) {
                        warn("New file not folded into build attempt: $path", now)
                    }
                    for (path in missed.folded) {
                        runCatching { store.recordChangedPath(id, path, state) }
                    }
                    val snapshotted = runCatching {
                        store.beginAttempt(id, attemptNo, (pendingAttemptFiles + missed.folded).toList(), state)
                    }.getOrDefault(false)
                    if (!snapshotted) {
                        return stopTurn("Could not complete pre-compile snapshot for attempt $attemptNo", now,
                            AgentFailure.BUILD_FAILED)
                    }
                    val duplicate = previousFailedAttempt(attemptNo)
                    if (duplicate != null) {
                        return stopTurn("Refusing to repeat the same failed change from attempt $duplicate", now,
                            AgentFailure.BUILD_FAILED)
                    }
                    state.optJSONObject("attempts")?.optJSONObject(attemptNo.toString())
                        ?.put("status", "building")
                    budget = budget.copy(compileAttempts = attemptNo)
                    state.put("compileAttempts", budget.compileAttempts)
                    buildCalls[event.card.id] = attemptNo
                    pendingAttemptFiles.clear()
                }
            }
            is AgentEvent.ToolFinished -> {
                var stepUpdated = false
                for (index in 0 until steps.length()) {
                    val step = steps.getJSONObject(index)
                    if (step.optString("id") == event.id) {
                        step.put("status", if (event.state == AgentToolState.DONE) "result-unverified" else "failed")
                        step.put("result", bounded(event.resultSummary).first)
                        stepUpdated = true
                    }
                }
                if (stepUpdated) dirty = true
                val edited = editCalls.remove(event.id)
                if (edited != null && event.state == AgentToolState.DONE) {
                    edited.lineSequence().filter(String::isNotBlank).forEach { store.recordChangedPath(id, it, state) }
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
                        return stopTurn(reason, now, AgentFailure.BUILD_FAILED)
                    } else {
                        val attempt = state.optJSONObject("attempts")?.optJSONObject(attemptNo.toString())
                        if (attempt != null) {
                            attempt.put("status", "succeeded")
                            attempt.put("finishedAtMillis", now)
                        }
                        if (recordBuildEvidence(attemptNo, event, now)) {
                            // The evidence carries the artifact hashes hasEvidenceForStep
                            // checks on resume: a successful build with artifacts is a
                            // verified step. Builds with no changed file stay unverified.
                            markStep(event.id, "done", verified = true)
                        }
                        // Build outputs are not edits of the next attempt.
                        sourceBaseline = runCatching { store.sourceManifest() }.getOrNull() ?: sourceBaseline
                        dirty = true
                    }
                }
            }
            is AgentEvent.UsageUpdated -> {
                val reported = event.generatedTokens.coerceAtLeast(0L)
                if (reported > streamedTokens) {
                    val delta = reported - streamedTokens
                    streamedTokens = reported
                    budget = budget.copy(generatedTokens = budget.generatedTokens + delta)
                    state.put("generatedTokens", budget.generatedTokens)
                    dirty = true
                    if (!stopped && !budget.canStart(now)) {
                        return stopTurn("Task budget exhausted while the turn was streaming", now,
                            AgentFailure.BUDGET)
                    }
                }
            }
            is AgentEvent.TurnDone -> {
                if (stopped) {
                    // The stop already counted the streamed total; a late TurnDone
                    // must not add the remaining ledger amount a second time.
                    streamedTokens = 0L
                    return true
                }
                val total = event.tokens.coerceAtLeast(0L)
                val remainder = (total - streamedTokens).coerceAtLeast(0L)
                streamedTokens = 0L
                budget = budget.copy(generatedTokens = budget.generatedTokens + remainder)
                state.put("generatedTokens", budget.generatedTokens)
                dirty = true
                if (!budget.canStart(now)) {
                    return stopTurn("Task budget exhausted after turn", now, AgentFailure.BUDGET)
                }
                state.put("status", "finished-unverified")
            }
            is AgentEvent.Failed -> if (!stopped) {
                state.put("status", "failed")
                dirty = true
            }
            else -> return true
        }
        if (dirty) store.write(id, state.put("updatedAtMillis", now))
        return true
    }

    fun reportCost(costUsd: Double?, now: Long): Boolean {
        if (costUsd != null && costUsd.isFinite() && costUsd >= 0.0) {
            budget = budget.copy(reportedCostUsd = costUsd)
            state.put("reportedCostUsd", costUsd)
        }
        val exhausted = !budget.canStart(now)
        if (exhausted && !stopped) {
            return stopTurn("Task budget exhausted after reporting cost", now, AgentFailure.BUDGET)
        }
        state.put("updatedAtMillis", now)
        store.write(id, state)
        return !exhausted && !stopped
    }

    fun stopped(now: Long) {
        stopped = true
        state.put("status", "stopped").put("updatedAtMillis", now)
        store.write(id, state)
    }

    fun stopForBudget(now: Long): Boolean = stopTurn("Task budget exhausted", now, AgentFailure.BUDGET)

    private fun stopTurn(reason: String, now: Long, failure: AgentFailure): Boolean {
        stopped = true
        stopFailure = failure
        state.put("status", "stopped").put("stopReason", reason).put("updatedAtMillis", now)
        store.write(id, state)
        return false
    }

    private fun warn(message: String, now: Long) {
        val warnings = state.optJSONArray("warnings") ?: JSONArray().also { state.put("warnings", it) }
        if (warnings.length() >= 50) warnings.remove(0)
        warnings.put(JSONObject().put("message", message).put("atMillis", now))
    }

    private fun editedPaths(event: AgentEvent.ToolStarted): List<String> {
        if (event.card.name.lowercase() !in EDIT_TOOLS) return emptyList()
        val paths = mutableListOf<String>()
        event.arguments?.let { collectEditedPaths(it, paths) }
        if (paths.isEmpty()) {
            for (match in PATH_IN_SUMMARY.findAll(event.card.argsSummary)) {
                paths += unescapeJsonString(match.groupValues[1])
            }
        }
        return paths.map { it.trim().trim('"', '\'') }.filter { it.isNotBlank() }.distinct()
    }

    private fun collectEditedPaths(value: Any?, out: MutableList<String>) {
        when (value) {
            is JSONObject -> {
                for (key in DIRECT_PATH_KEYS) {
                    val item = value.opt(key)
                    if (item is String && item.isNotBlank()) out += item
                }
                for (key in NESTED_PATH_KEYS) {
                    val nested = value.opt(key) ?: continue
                    when (nested) {
                        is JSONArray -> for (index in 0 until nested.length()) {
                            collectEditedPaths(nested.opt(index), out)
                        }
                        is JSONObject -> {
                            for (path in nested.keys()) {
                                if (looksLikePath(path)) out += path
                                collectEditedPaths(nested.opt(path), out)
                            }
                        }
                    }
                }
                for (key in PATCH_TEXT_KEYS) {
                    val text = value.optString(key, "")
                    if (text.isNotBlank()) out += patchPaths(text)
                }
            }
            is JSONArray -> for (index in 0 until value.length()) collectEditedPaths(value.opt(index), out)
            is String -> if (looksLikePath(value)) out += value
        }
    }

    private fun looksLikePath(value: String): Boolean {
        val text = value.trim()
        if (text.isEmpty() || text.contains('\n')) return false
        return text.contains('/') || text.contains('.') || text.contains('\\')
    }

    private fun patchPaths(text: String): List<String> {
        val out = mutableListOf<String>()
        for (match in PATCH_HEADER.findAll(text)) {
            for (group in 1..4) {
                val raw = match.groupValues[group].trim().trim('"', '\'')
                if (raw.isNotBlank() && raw != "/dev/null") out += raw
            }
        }
        return out
    }

    private fun shellEditedPaths(event: AgentEvent.ToolStarted, now: Long): List<String> {
        if (event.card.name.lowercase() !in SHELL_TOOL_NAMES) return emptyList()
        val command = commandOf(event)
        if (command.isBlank()) return emptyList()
        val scan = scanShellEdits(command)
        for (warning in scan.warnings) warn(warning, now)
        return scan.paths
    }

    private fun commandOf(event: AgentEvent.ToolStarted): String {
        val args = event.arguments
        if (args != null) extractCommand(args)?.let { return it }
        val summary = event.card.argsSummary
        if (summary.isNotBlank()) {
            COMMAND_IN_SUMMARY.find(summary)?.let { return unescapeJsonString(it.groupValues[1]) }
            if (summary.trimStart().startsWith("{")) {
                runCatching { JSONObject(summary) }.getOrNull()?.let { parsed ->
                    extractCommand(parsed)?.let { return it }
                }
            }
        }
        return summary
    }

    private fun extractCommand(args: JSONObject): String? {
        for (key in COMMAND_KEYS) {
            val value = args.opt(key) ?: continue
            val text = when (value) {
                is String -> value
                is JSONObject -> extractCommand(value) ?: value.toString()
                is JSONArray -> (0 until value.length()).joinToString(" ") { value.optString(it) }
                else -> value.toString()
            }
            if (text.isNotBlank()) return text
        }
        for (key in NESTED_COMMAND_KEYS) {
            val nested = args.optJSONObject(key) ?: continue
            extractCommand(nested)?.let { return it }
        }
        return null
    }

    private fun unescapeJsonString(value: String): String =
        value.replace("\\/", "/").replace("\\\"", "\"").replace("\\\\", "\\")

    private fun isBuildTool(event: AgentEvent.ToolStarted): Boolean {
        val name = event.card.name.lowercase()
        if (name in BUILD_TOOL_NAMES) return true
        val command = commandOf(event)
        if (command.isBlank()) return false
        return isBuildCommand(command, 0)
    }

    private fun isBuildCommand(command: String, depth: Int): Boolean {
        if (depth > 4) return false
        for (rawSegment in splitSegments(command)) {
            val cleaned = scanRedirects(rawSegment).cleaned
            val tokens = tokenize(cleaned)
            val start = commandStartIndex(tokens)
            if (start >= tokens.size) continue
            val commandToken = tokens[start]
            val name = commandToken.substringAfterLast('/').lowercase()
            val args = tokens.subList(start + 1, tokens.size)
            if (isBuildInvocation(name, commandToken, args, depth)) return true
        }
        return false
    }

    private fun isBuildInvocation(name: String, commandToken: String, args: List<String>, depth: Int): Boolean =
        when {
            name in GRADLE_NAMES -> true
            name in DIRECT_BUILD_COMMANDS -> true
            name == "cargo" -> args.firstOrNull { !it.startsWith("-") }?.lowercase() in CARGO_BUILD_SUBCOMMANDS
            name == "cmake" -> args.any { it == "--build" || it.startsWith("--build=") }
            name == "make" || name == "gmake" -> isBuildMake(args)
            name in SHELL_NAMES -> {
                val inline = shellInlineCommand(args)
                if (inline != null) {
                    isBuildCommand(inline, depth + 1)
                } else {
                    val script = args.firstOrNull { !it.startsWith("-") }
                    script != null && isBuildScript(script)
                }
            }
            name.startsWith("python") -> {
                val module = args.indexOf("-m")
                if (module >= 0 && module + 2 < args.size && args[module + 1] == "porter") {
                    args[module + 2].lowercase() in PORTER_BUILD_SUBCOMMANDS
                } else {
                    val script = args.firstOrNull { !it.startsWith("-") }
                    script != null && isBuildScript(script)
                }
            }
            else -> isBuildScript(commandToken)
        }

    private fun isBuildScript(path: String): Boolean {
        val normalized = path.replace('\\', '/').trim().trim('"', '\'').lowercase()
        if (normalized.isBlank()) return false
        return normalized == "build.sh" || normalized.endsWith("/build.sh") ||
            normalized.endsWith("packaging/android-apk/build_apk.sh") ||
            normalized.endsWith("nxnative/dm/android/build.py") ||
            normalized.endsWith("gradlew") || normalized.endsWith("gradlew.bat")
    }

    private fun isBuildMake(args: List<String>): Boolean {
        val targets = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            if (arg == "--") {
                targets += args.drop(index + 1).filter { !it.startsWith("-") }
                break
            }
            if (arg.startsWith("-")) {
                if (arg in MAKE_VALUE_FLAGS && index + 1 < args.size) {
                    index += 2
                    continue
                }
                if (arg == "-j" && index + 1 < args.size && args[index + 1].toIntOrNull() != null) {
                    index += 2
                    continue
                }
                index++
                continue
            }
            if (ASSIGNMENT.matches(arg)) {
                index++
                continue
            }
            targets += arg
            index++
        }
        if (targets.isEmpty()) return true
        return targets.any { !isNonBuildMakeTarget(it) }
    }

    private fun isNonBuildMakeTarget(target: String): Boolean {
        val name = target.lowercase()
        return name == "install" || name.startsWith("install-") || name == "uninstall" ||
            name == "clean" || name.startsWith("clean-") || name == "distclean" ||
            name == "mrproper" || name == "maintainer-clean" || name == "help" ||
            name == "list" || name == "print-config" || name == "show"
    }

    private fun recordBuildFailure(attemptNo: Int, event: AgentEvent.ToolFinished, now: Long) {
        val diagnostic = bounded(event.resultSummary)
        val failures = state.optJSONArray("buildFailures")
            ?: JSONArray().also { state.put("buildFailures", it) }
        val paths = JSONArray()
        val attempt = state.optJSONObject("attempts")?.optJSONObject(attemptNo.toString())
        attempt?.optJSONObject("files")?.keys()?.forEach { paths.put(it) }
        val failureIndex = failures.length()
        failures.put(JSONObject().put("attempt", attemptNo).put("toolCallId", event.id)
            .put("diagnostic", diagnostic.first).put("diagnosticComplete", !diagnostic.second)
            .put("paths", paths).put("atMillis", now))
        if (attempt != null) {
            attempt.put("status", "failed")
            attempt.put("buildFailed", true)
            attempt.put("failureIndex", failureIndex)
            attempt.put("diagnosticComplete", !diagnostic.second)
            attempt.put("failedAtMillis", now)
        }
    }

    private fun markStep(stepId: String, status: String, verified: Boolean) {
        for (index in 0 until steps.length()) {
            val step = steps.getJSONObject(index)
            if (step.optString("id") == stepId) {
                step.put("status", status).put("verified", verified)
            }
        }
    }

    /**
     * Paths that changed since the task started but no edit heuristic recorded:
     * a shell edit written in a form the scanner does not understand, or a file
     * changed outside the observed tools. Folding changes to files that were
     * already in the task-start baseline into the build attempt gives them the
     * same pre-build snapshot, rollback and build evidence as a tracked edit.
     * Files created after the task started are unrelated to the attempt (case
     * files, logs, tool-written patches, build outputs) and only get a warning.
     */
    private fun unrecognizedSourceChanges(): SourceChanges {
        val baseline = sourceBaseline ?: return SourceChanges(emptyList(), emptyList())
        val current = runCatching { store.sourceManifest() }.getOrNull()
            ?: return SourceChanges(emptyList(), emptyList())
        if (current.isEmpty() && baseline.isEmpty()) return SourceChanges(emptyList(), emptyList())
        val tracked = mutableSetOf<String>()
        tracked += pendingAttemptFiles
        state.optJSONObject("originals")?.keys()?.forEach { tracked += it }
        state.optJSONArray("changedPaths")?.let { changed ->
            for (index in 0 until changed.length()) {
                changed.optJSONObject(index)?.optString("path")?.takeIf { it.isNotBlank() }?.let { tracked += it }
            }
        }
        state.optJSONObject("attempts")?.let { attempts ->
            for (key in attempts.keys()) {
                attempts.optJSONObject(key)?.optJSONObject("files")?.keys()?.forEach { tracked += it }
            }
        }
        val folded = linkedSetOf<String>()
        val untrackedNew = linkedSetOf<String>()
        for ((path, signature) in current) {
            if (baseline[path] == signature) continue
            if (baseline.containsKey(path)) folded += path else untrackedNew += path
        }
        for (path in baseline.keys) {
            if (path !in current) folded += path
        }
        return SourceChanges(
            folded = folded.mapNotNull { store.trackableSourcePath(it) }
                .filter { it !in tracked }
                .distinct()
                .sorted(),
            untrackedNew = untrackedNew.mapNotNull { store.trackableSourcePath(it) }
                .filter { it !in tracked }
                .distinct()
                .sorted(),
        )
    }

    private fun recordBuildEvidence(attemptNo: Int, event: AgentEvent.ToolFinished, now: Long): Boolean {
        val attempt = state.optJSONObject("attempts")?.optJSONObject(attemptNo.toString())
        val artifacts = JSONArray()
        attempt?.optJSONObject("files")?.keys()?.forEach { path ->
            if (isObviousBuildOutput(path)) return@forEach
            store.currentHash(path)?.let { digest ->
                artifacts.put(JSONObject().put("path", path).put("sha256", digest))
            }
        }
        val evidence = state.optJSONArray("buildEvidence")
            ?: JSONArray().also { state.put("buildEvidence", it) }
        evidence.put(JSONObject()
            .put("attempt", attemptNo)
            .put("toolCallId", event.id)
            .put("stepId", event.id)
            .put("status", "succeeded")
            .put("artifacts", artifacts)
            .put("summary", bounded(event.resultSummary).first)
            .put("atMillis", now))
        return artifacts.length() > 0
    }

    private fun isObviousBuildOutput(path: String): Boolean {
        val normalized = path.replace('\\', '/').lowercase()
        val name = normalized.substringAfterLast('/')
        if (normalized.split('/').any { it in OBVIOUS_BUILD_OUTPUT_DIRS }) return true
        if (VERSIONED_SO.matches(name)) return true
        val dot = name.lastIndexOf('.')
        return dot > 0 && name.substring(dot + 1) in OBVIOUS_BUILD_OUTPUT_EXTENSIONS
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

    private fun scanShellEdits(command: String): ShellEditScan {
        val paths = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        for (rawSegment in splitSegments(command)) {
            val redirect = scanRedirects(rawSegment)
            for (target in redirect.outputs) collectShellPath(target, paths, warnings)
            val tokens = tokenize(redirect.cleaned)
            scanCommand(tokens, redirect, paths, warnings, 0)
        }
        return ShellEditScan(paths.distinct(), warnings.distinct())
    }

    private fun scanCommand(
        tokens: List<String>,
        redirect: RedirectScan,
        paths: MutableList<String>,
        warnings: MutableList<String>,
        depth: Int,
    ) {
        if (depth > 4) return
        var index = commandStartIndex(tokens)
        if (index >= tokens.size) return
        var xargs = false
        while (index < tokens.size && tokens[index].lowercase() == "xargs") {
            xargs = true
            index++
            while (index < tokens.size && tokens[index].startsWith("-")) {
                val flag = tokens[index]
                index++
                if (flag in XARGS_VALUE_FLAGS && index < tokens.size) index++
            }
        }
        if (index >= tokens.size) return
        val commandToken = tokens[index]
        val name = commandToken.substringAfterLast('/').lowercase()
        val args = tokens.subList(index + 1, tokens.size)
        val before = paths.size
        when {
            name in SHELL_NAMES -> {
                val inline = shellInlineCommand(args)
                if (inline != null) {
                    val nested = scanShellEdits(inline)
                    paths += nested.paths
                    warnings += nested.warnings
                }
            }
            name == "sed" -> scanSed(args, xargs, paths, warnings)
            name == "perl" -> scanPerl(args, xargs, paths, warnings)
            name == "awk" || name == "gawk" -> scanAwk(args, xargs, paths, warnings)
            name == "tee" -> scanTee(args, paths, warnings)
            name == "cp" || name == "install" -> scanCopyLike(args, includeSource = false, xargs, paths, warnings)
            name == "mv" -> scanCopyLike(args, includeSource = true, xargs, paths, warnings)
            name == "rm" -> scanRm(args, xargs, paths, warnings)
            name == "dd" -> scanDd(args, paths, warnings)
            name.startsWith("python") -> scanPython(args, xargs, paths, warnings)
            name == "git" -> scanGit(args, redirect, paths, warnings)
            name == "patch" -> scanPatch(args, redirect, paths, warnings)
        }
        if (xargs && paths.size == before) {
            warnings += "xargs edit paths cannot be determined"
        }
    }

    private fun scanSed(
        args: List<String>,
        xargs: Boolean,
        paths: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        var inPlace = false
        var hasScriptOption = false
        val positionals = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            if (arg == "--") {
                positionals += args.drop(index + 1)
                break
            }
            if (arg.startsWith("--")) {
                when {
                    arg == "--in-place" || arg.startsWith("--in-place=") -> inPlace = true
                    arg == "--expression" || arg == "--file" -> {
                        hasScriptOption = true
                        index++
                    }
                    arg.startsWith("--expression=") || arg.startsWith("--file=") -> hasScriptOption = true
                }
                index++
                continue
            }
            if (arg.startsWith("-") && arg.length > 1) {
                val flags = arg.substring(1)
                var flagIndex = 0
                while (flagIndex < flags.length) {
                    when (flags[flagIndex]) {
                        'i' -> inPlace = true
                        'e', 'f' -> {
                            hasScriptOption = true
                            if (flagIndex == flags.length - 1) index++
                            flagIndex = flags.length
                            continue
                        }
                    }
                    flagIndex++
                }
                index++
                continue
            }
            positionals += arg
            index++
        }
        if (!inPlace) return
        val files = if (hasScriptOption) positionals else positionals.drop(1)
        for (file in files) collectShellPath(file, paths, warnings)
        if (xargs && files.isEmpty()) warnings += "xargs sed -i paths cannot be determined"
    }

    private fun scanPerl(
        args: List<String>,
        xargs: Boolean,
        paths: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        var inPlace = false
        var hasExpression = false
        val positionals = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            if (arg == "--") {
                positionals += args.drop(index + 1)
                break
            }
            if (arg.startsWith("-") && arg.length > 1) {
                if (arg.startsWith("--")) {
                    if (arg == "--in-place" || arg.startsWith("--in-place=")) inPlace = true
                    index++
                    continue
                }
                val flags = arg.substring(1)
                var flagIndex = 0
                while (flagIndex < flags.length) {
                    when (flags[flagIndex]) {
                        'i' -> inPlace = true
                        'e', 'E' -> {
                            hasExpression = true
                            if (flagIndex == flags.length - 1) index++
                            flagIndex = flags.length
                            continue
                        }
                    }
                    flagIndex++
                }
                index++
                continue
            }
            positionals += arg
            index++
        }
        if (!inPlace) return
        val files = if (hasExpression) positionals else positionals.drop(1)
        for (file in files) collectShellPath(file, paths, warnings)
        if (xargs && files.isEmpty()) warnings += "xargs perl -i paths cannot be determined"
    }

    private fun scanAwk(
        args: List<String>,
        xargs: Boolean,
        paths: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        var inPlace = false
        var programFromFile = false
        val positionals = mutableListOf<String>()
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            when {
                arg == "-i" && index + 1 < args.size && args[index + 1] == "inplace" -> {
                    inPlace = true
                    index += 2
                    continue
                }
                arg == "-iinplace" -> {
                    inPlace = true
                    index++
                    continue
                }
                arg == "-f" -> {
                    programFromFile = true
                    index += 2
                    continue
                }
                arg.startsWith("-f") && arg.length > 2 -> {
                    programFromFile = true
                    index++
                    continue
                }
                arg == "-v" || arg == "-F" -> {
                    index += 2
                    continue
                }
                arg.startsWith("-") -> {
                    index++
                    continue
                }
                else -> {
                    positionals += arg
                    index++
                }
            }
        }
        if (!inPlace) return
        val files = if (programFromFile) positionals else positionals.drop(1)
        for (file in files) collectShellPath(file, paths, warnings)
        if (xargs && files.isEmpty()) warnings += "xargs awk -i inplace paths cannot be determined"
    }

    private fun scanTee(args: List<String>, paths: MutableList<String>, warnings: MutableList<String>) {
        for (arg in args) {
            if (arg.startsWith("-") || arg == "-") continue
            collectShellPath(arg, paths, warnings)
        }
    }

    private fun scanCopyLike(
        args: List<String>,
        includeSource: Boolean,
        xargs: Boolean,
        paths: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        val positionals = mutableListOf<String>()
        var targetDirectory: String? = null
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            if (arg == "--") {
                positionals += args.drop(index + 1)
                break
            }
            if (arg == "-t" || arg == "--target-directory") {
                if (index + 1 < args.size) targetDirectory = args[index + 1]
                index += 2
                continue
            }
            if (arg.startsWith("--target-directory=")) {
                targetDirectory = arg.substringAfter("=")
                index++
                continue
            }
            if (arg == "-S" || arg == "--suffix" || arg == "-m" || arg == "-o" || arg == "-g") {
                index += 2
                continue
            }
            if (arg.startsWith("-")) {
                index++
                continue
            }
            positionals += arg
            index++
        }
        if (targetDirectory != null) {
            collectShellPath(targetDirectory, paths, warnings)
        } else if (positionals.size >= 2) {
            if (includeSource) {
                for (source in positionals.dropLast(1)) collectShellPath(source, paths, warnings)
            }
            collectShellPath(positionals.last(), paths, warnings)
        }
        if (xargs && positionals.size < 2) warnings += "xargs copy/move paths cannot be determined"
    }

    private fun scanRm(
        args: List<String>,
        xargs: Boolean,
        paths: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        val files = mutableListOf<String>()
        var literal = false
        for (arg in args) {
            if (!literal && arg == "--") {
                literal = true
                continue
            }
            if (!literal && arg.startsWith("-")) continue
            files += arg
        }
        for (file in files) collectShellPath(file, paths, warnings)
        if (xargs && files.isEmpty()) warnings += "xargs rm paths cannot be determined"
    }

    private fun scanDd(args: List<String>, paths: MutableList<String>, warnings: MutableList<String>) {
        for (arg in args) {
            if (arg.startsWith("of=")) collectShellPath(arg.removePrefix("of="), paths, warnings)
        }
    }

    private fun scanPython(
        args: List<String>,
        xargs: Boolean,
        paths: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        var code: String? = null
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            if (arg == "-c") {
                if (index + 1 < args.size) code = args[index + 1]
                break
            }
            if (arg.startsWith("-c") && arg.length > 2) {
                code = arg.substring(2)
                break
            }
            if (arg == "-m") break
            if (arg.startsWith("-")) {
                index++
                continue
            }
            break
        }
        if (code == null) {
            if (xargs) warnings += "xargs python edit paths cannot be determined"
            return
        }
        val found = pythonEditedPaths(code)
        for (path in found) collectShellPath(path, paths, warnings)
        if (found.isEmpty() && PYTHON_WRITE_HINT.containsMatchIn(code)) {
            warnings += "python -c edit paths could not be resolved"
        }
    }

    private fun pythonEditedPaths(code: String): List<String> {
        val out = mutableListOf<String>()
        for (match in PY_OPEN.findAll(code)) {
            val mode = match.groupValues[4]
            if (mode.isNotEmpty() && mode.any { it == 'w' || it == 'a' || it == 'x' || it == '+' }) {
                out += match.groupValues[2]
            }
        }
        for (match in PY_PATH_WRITE.findAll(code)) out += match.groupValues[2]
        for (match in PY_PATH_RENAME.findAll(code)) {
            out += match.groupValues[2]
            out += match.groupValues[4]
        }
        for (match in PY_OS_REMOVE.findAll(code)) out += match.groupValues[2]
        for (match in PY_OS_RENAME.findAll(code)) {
            out += match.groupValues[2]
            out += match.groupValues[4]
        }
        for (match in PY_SHUTIL.findAll(code)) {
            out += match.groupValues[5]
            if (match.groupValues[1] == "move") out += match.groupValues[3]
        }
        return out.filter { it.isNotBlank() }.distinct()
    }

    private fun scanGit(
        args: List<String>,
        redirect: RedirectScan,
        paths: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        var index = 0
        while (index < args.size && args[index].startsWith("-")) {
            if (args[index] == "-C" && index + 1 < args.size) index += 2 else index++
        }
        if (index >= args.size) return
        val sub = args[index].lowercase()
        val rest = args.subList(index + 1, args.size)
        when (sub) {
            "apply" -> {
                val patchFile = rest.firstOrNull { !it.startsWith("-") } ?: redirect.inputs.lastOrNull()
                if (patchFile == null) {
                    warnings += "git apply edit paths could not be determined"
                } else {
                    val text = store.readSourceText(patchFile)
                    if (text == null) {
                        warnings += "git apply patch file is not readable in the source tree: $patchFile"
                    } else {
                        for (path in patchPaths(text)) collectShellPath(path, paths, warnings)
                    }
                }
            }
            "mv", "rm" -> {
                val literal = mutableListOf<String>()
                var afterDash = false
                for (arg in rest) {
                    if (!afterDash && arg == "--") {
                        afterDash = true
                        continue
                    }
                    if (!afterDash && arg.startsWith("-")) continue
                    literal += arg
                }
                for (file in literal) collectShellPath(file, paths, warnings)
            }
            "restore" -> {
                val after = if (rest.contains("--")) rest.dropWhile { it != "--" }.drop(1)
                else rest.filter { !it.startsWith("-") }
                for (file in after) collectShellPath(file, paths, warnings)
            }
            "checkout" -> {
                if (rest.contains("--")) {
                    for (file in rest.dropWhile { it != "--" }.drop(1)) {
                        collectShellPath(file, paths, warnings)
                    }
                }
            }
        }
    }

    private fun scanPatch(
        args: List<String>,
        redirect: RedirectScan,
        paths: MutableList<String>,
        warnings: MutableList<String>,
    ) {
        val patchFile = redirect.inputs.lastOrNull()
            ?: args.firstOrNull { !it.startsWith("-") && it != "<" }
        if (patchFile == null) {
            warnings += "patch edit paths could not be determined"
            return
        }
        val text = store.readSourceText(patchFile)
        if (text == null) {
            warnings += "patch file is not readable in the source tree: $patchFile"
            return
        }
        for (path in patchPaths(text)) collectShellPath(path, paths, warnings)
    }

    private fun collectShellPath(raw: String, paths: MutableList<String>, warnings: MutableList<String>) {
        val path = raw.trim().trim('"', '\'')
        if (path.isBlank() || path == "-" || isIgnoredTarget(path)) return
        if (path.startsWith("~") || path.contains('$') || path.contains('`') ||
            path.contains('*') || path.contains('?') || path.contains('{') || path.contains('}')
        ) {
            warnings += "Shell edit path needs manual verification: $path"
            return
        }
        paths += path
    }

    private fun splitSegments(command: String): List<String> {
        val segments = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var index = 0
        while (index < command.length) {
            val c = command[index]
            if (escaped) {
                current.append(c)
                escaped = false
                index++
                continue
            }
            if (c == '\\' && quote != '\'') {
                current.append(c)
                escaped = true
                index++
                continue
            }
            if (quote != null) {
                current.append(c)
                if (c == quote) quote = null
                index++
                continue
            }
            when (c) {
                '\'', '"' -> {
                    quote = c
                    current.append(c)
                }
                ';', '\n' -> {
                    if (current.isNotBlank()) segments += current.toString()
                    current.setLength(0)
                }
                '|' -> {
                    if (current.isNotBlank()) segments += current.toString()
                    current.setLength(0)
                    if (index + 1 < command.length && command[index + 1] == '&') index++
                }
                '&' -> {
                    val previous = if (current.isEmpty()) ' ' else current.last()
                    val next = if (index + 1 < command.length) command[index + 1] else ' '
                    if (previous == '>' || previous == '<' || next == '>') {
                        current.append(c)
                    } else {
                        if (current.isNotBlank()) segments += current.toString()
                        current.setLength(0)
                        if (next == '&') index++
                    }
                }
                else -> current.append(c)
            }
            index++
        }
        if (current.isNotBlank()) segments += current.toString()
        return segments
    }

    private fun tokenize(segment: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var hasToken = false
        fun flush() {
            if (hasToken && current.isNotEmpty()) tokens += current.toString()
            current.setLength(0)
            hasToken = false
        }
        for (c in segment) {
            if (escaped) {
                current.append(c)
                hasToken = true
                escaped = false
                continue
            }
            if (c == '\\' && quote != '\'') {
                escaped = true
                hasToken = true
                continue
            }
            if (quote != null) {
                if (c == quote) {
                    quote = null
                } else {
                    current.append(c)
                    hasToken = true
                }
                continue
            }
            when {
                c == '\'' || c == '"' -> {
                    quote = c
                    hasToken = true
                }
                c.isWhitespace() -> flush()
                c == '<' || c == '>' -> {
                    flush()
                    tokens += c.toString()
                }
                else -> {
                    current.append(c)
                    hasToken = true
                }
            }
        }
        flush()
        return tokens
    }

    private fun scanRedirects(segment: String): RedirectScan {
        val cleaned = StringBuilder()
        val outputs = mutableListOf<String>()
        val inputs = mutableListOf<String>()
        var quote: Char? = null
        var index = 0
        while (index < segment.length) {
            val c = segment[index]
            if (quote != null) {
                cleaned.append(c)
                if (c == quote && (index == 0 || segment[index - 1] != '\\')) quote = null
                index++
                continue
            }
            if (c == '\'' || c == '"') {
                quote = c
                cleaned.append(c)
                index++
                continue
            }
            if (c == '>') {
                if (cleaned.endsWith("&")) cleaned.setLength(cleaned.length - 1)
                if (cleaned.isNotEmpty() && cleaned.last().isDigit() &&
                    (cleaned.length == 1 || cleaned[cleaned.length - 2].isWhitespace() ||
                        cleaned[cleaned.length - 2] in ";&|(")
                ) {
                    cleaned.setLength(cleaned.length - 1)
                }
                var next = index + 1
                if (next < segment.length && segment[next] == '>') next++
                var look = next
                while (look < segment.length && segment[look].isWhitespace()) look++
                if (look < segment.length && (segment[look] == '&' || segment[look] == '-')) {
                    if (segment[look] == '&') {
                        look++
                        while (look < segment.length && (segment[look].isDigit() || segment[look] == '-')) look++
                    } else {
                        look++
                    }
                    index = look
                    continue
                }
                if (next < segment.length && segment[next] == '|') next++
                val (target, after) = readRedirectTarget(segment, next)
                if (target.isNotBlank() && !isIgnoredTarget(target)) outputs += target
                index = after
                continue
            }
            if (c == '<') {
                var next = index + 1
                if (next < segment.length && segment[next] == '<') {
                    next++
                    if (next < segment.length && segment[next] == '<') next++
                    if (next < segment.length && segment[next] == '-') next++
                    val (target, after) = readRedirectTarget(segment, next)
                    if (target.isNotBlank()) inputs += target
                    index = after
                    continue
                }
                if (next < segment.length && segment[next] == '&') {
                    next++
                    while (next < segment.length && (segment[next].isDigit() || segment[next] == '-')) next++
                    index = next
                    continue
                }
                val (target, after) = readRedirectTarget(segment, next)
                if (target.isNotBlank() && !isIgnoredTarget(target)) inputs += target
                index = after
                continue
            }
            cleaned.append(c)
            index++
        }
        return RedirectScan(cleaned.toString(), outputs, inputs)
    }

    private fun readRedirectTarget(segment: String, start: Int): Pair<String, Int> {
        var index = start
        while (index < segment.length && segment[index].isWhitespace()) index++
        if (index >= segment.length) return "" to index
        val quote = segment[index]
        if (quote == '\'' || quote == '"') {
            val out = StringBuilder()
            index++
            while (index < segment.length) {
                val c = segment[index]
                if (c == quote && (quote == '\'' || index == 0 || segment[index - 1] != '\\')) {
                    index++
                    break
                }
                out.append(c)
                index++
            }
            return out.toString() to index
        }
        val out = StringBuilder()
        while (index < segment.length) {
            val c = segment[index]
            if (c.isWhitespace() || c == ';' || c == '|' || c == '&' || c == '<' || c == '>') break
            out.append(c)
            index++
        }
        return out.toString() to index
    }

    private fun isIgnoredTarget(target: String): Boolean {
        val value = target.trim().trim('"', '\'')
        return value.isBlank() || value == "-" ||
            value == "/dev/null" || value == "/dev/stdout" || value == "/dev/stderr" || value == "/dev/tty"
    }

    /**
     * The command of `bash -c`, `sh -lc`, `bash -o pipefail -c` and the other
     * combined short-flag spellings; null when the shell runs a script file.
     */
    private fun shellInlineCommand(args: List<String>): String? {
        var index = 0
        while (index < args.size) {
            val arg = args[index]
            if (arg == "--") return null
            if (arg == "-c") return args.getOrNull(index + 1)
            if (arg.startsWith("-") && !arg.startsWith("--") && arg.length > 1) {
                val flags = arg.substring(1)
                if (flags.contains('c')) return args.getOrNull(index + 1)
                // -o takes its option name as the next token (bash -o pipefail -c ...).
                if (flags.last() == 'o') {
                    index += 2
                    continue
                }
            }
            index++
        }
        return null
    }

    private fun commandStartIndex(tokens: List<String>): Int {
        var index = 0
        while (index < tokens.size) {
            val token = tokens[index]
            val lower = token.lowercase()
            if (ASSIGNMENT.matches(token)) {
                index++
                continue
            }
            if (lower in WRAPPER_COMMANDS) {
                index++
                while (index < tokens.size && tokens[index].startsWith("-")) {
                    val flag = tokens[index]
                    index++
                    if (flag in WRAPPER_VALUE_FLAGS && index < tokens.size) index++
                }
                continue
            }
            break
        }
        return index
    }

    companion object {
        fun canResume(store: AgentTaskStore, taskId: String, now: Long): Boolean {
            val existing = runCatching { store.read(taskId) }.getOrNull() ?: return false
            return restoredBudget(existing, now).canStart(now)
        }

        private fun restoredBudget(existing: JSONObject?, now: Long): AgentTaskBudget = AgentTaskBudget(
            startedAtMillis = existing?.optLong("startedAtMillis", now) ?: now,
            toolCalls = existing?.optInt("toolCalls", 0) ?: 0,
            compileAttempts = existing?.optInt("compileAttempts", 0) ?: 0,
            reportedCostUsd = existing?.optDouble("reportedCostUsd", Double.NaN)?.takeIf { it.isFinite() },
            generatedTokens = existing?.optLong("generatedTokens", 0L) ?: 0L,
        )

        const val RESULT_LIMIT = 4000
        val DIRECT_PATH_KEYS = listOf("path", "file_path", "filePath", "file", "filename", "filepath")
        val NESTED_PATH_KEYS = listOf("edits", "files", "changes", "operations")
        val PATCH_TEXT_KEYS = listOf("patch", "diff", "input")
        val COMMAND_KEYS = listOf("command", "cmd", "script", "commandLine", "command_line")
        val NESTED_COMMAND_KEYS = listOf("args", "arguments", "input", "parameters")
        val EDIT_TOOLS = setOf(
            "edit", "write", "apply_patch", "multi_edit", "create_file", "replace",
            "patch", "str_replace_editor", "str_replace", "edit_file", "write_file",
            "create", "delete_file", "delete",
        )
        val SHELL_TOOL_NAMES = setOf(
            "bash", "sh", "shell", "zsh", "dash", "run_shell", "bash_execute",
            "execute_bash", "run_command", "terminal", "exec",
        )
        val SHELL_NAMES = setOf("bash", "sh", "zsh", "dash")
        val BUILD_TOOL_NAMES = setOf("build", "compile", "gradle", "gradlew", "xcodebuild", "cmake", "ninja")
        val GRADLE_NAMES = setOf("gradle", "gradlew", "gradlew.bat")
        val DIRECT_BUILD_COMMANDS = setOf("xcodebuild", "ninja")
        val CARGO_BUILD_SUBCOMMANDS = setOf("build", "check", "test", "run")
        val PORTER_BUILD_SUBCOMMANDS = setOf("port", "rebuild-runtime", "host", "driver", "export-apk")
        val MAKE_VALUE_FLAGS = setOf("-C", "-f", "-I", "-o", "-W", "-l")
        val WRAPPER_COMMANDS = setOf("env", "sudo", "time", "nohup", "command", "exec", "builtin", "nice")
        val WRAPPER_VALUE_FLAGS = setOf("-u", "-C", "-S", "-g", "-h", "-p", "-n")
        val XARGS_VALUE_FLAGS = setOf("-I", "-n", "-L", "-P", "-d", "-E", "-s")
        val OBVIOUS_BUILD_OUTPUT_DIRS = setOf(
            "generated", "obj", "obj64", "cmakefiles",
        )
        val OBVIOUS_BUILD_OUTPUT_EXTENSIONS = setOf(
            "o", "obj", "lo", "la", "a", "d", "pyc", "pyo", "class", "log", "tmp",
        )
        val VERSIONED_SO = Regex(".*\\.so(\\.\\d+)*$")
        val ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")
        val PATCH_HEADER = Regex(
            "(?m)^\\*\\*\\* (?:Update|Add|Delete) File:\\s*(.+?)\\s*$|" +
                "(?m)^\\*\\*\\* Move to:\\s*(.+?)\\s*$|" +
                "(?m)^\\+\\+\\+\\s+(?:[ab]/)?([^\\t\\n]+?)\\s*$|" +
                "(?m)^---\\s+(?:[ab]/)?([^\\t\\n]+?)\\s*$"
        )
        val PATH_IN_SUMMARY = Regex("\"(?:path|file_path|filePath|file|filename)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val COMMAND_IN_SUMMARY = Regex("\"(?:command|cmd|script)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
        val PY_OPEN = Regex("open\\s*\\(\\s*(['\"])([^'\"]+)\\1\\s*(?:,\\s*(?:mode\\s*=\\s*)?(['\"])([^'\"]*)\\3)?")
        val PY_PATH_WRITE = Regex(
            "(?:Path|pathlib\\.Path)\\s*\\(\\s*(['\"])([^'\"]+)\\1\\s*\\)\\s*\\." +
                "\\s*(?:write_text|write_bytes|unlink|touch)\\b"
        )
        val PY_PATH_RENAME = Regex(
            "(?:Path|pathlib\\.Path)\\s*\\(\\s*(['\"])([^'\"]+)\\1\\s*\\)\\s*\\." +
                "\\s*(?:rename|replace)\\s*\\(\\s*(['\"])([^'\"]+)\\3\\s*\\)"
        )
        val PY_OS_REMOVE = Regex("(?:os\\.)?(?:remove|unlink)\\s*\\(\\s*(['\"])([^'\"]+)\\1")
        val PY_OS_RENAME = Regex(
            "(?:os\\.)?(?:rename|replace)\\s*\\(\\s*(['\"])([^'\"]+)\\1\\s*,\\s*(['\"])([^'\"]+)\\3"
        )
        val PY_SHUTIL = Regex(
            "(?:shutil\\.)?(copy2?|copyfile|move)\\s*\\(\\s*(['\"])([^'\"]+)\\2\\s*,\\s*(['\"])([^'\"]+)\\4"
        )
        val PYTHON_WRITE_HINT = Regex(
            "open\\s*\\(|write_text|write_bytes|os\\.(?:remove|unlink|rename|replace)|" +
                "shutil\\.(?:copy|copy2|copyfile|move)|Path\\s*\\("
        )
    }

    private fun bounded(value: String): Pair<String, Boolean> {
        if (value.length <= RESULT_LIMIT) return value to false
        val marker = "\n...[truncated]...\n"
        val head = (RESULT_LIMIT - marker.length) / 2
        return value.take(head) + marker + value.takeLast(RESULT_LIMIT - marker.length - head) to true
    }

    private fun Boolean?.orFalse(): Boolean = this == true

    private data class ShellEditScan(val paths: List<String>, val warnings: List<String>)

    private data class RedirectScan(val cleaned: String, val outputs: List<String>, val inputs: List<String>)

    private data class SourceChanges(val folded: List<String>, val untrackedNew: List<String>)
}
