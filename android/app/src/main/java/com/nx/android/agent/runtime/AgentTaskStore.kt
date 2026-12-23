package com.nx.android.agent.runtime

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

class AgentTaskStore(private val workspace: File, private val sourceRoot: File) {
    private fun taskDir(id: String): File {
        require(id.matches(Regex("[A-Za-z0-9_-]+")))
        return File(workspace, "tasks/$id")
    }

    private fun unexpandedPath(path: String): String {
        var value = path.trim()
        for (prefix in listOf("\$NX2A_REPO/", "\${NX2A_REPO}/")) {
            if (value.startsWith(prefix)) value = value.removePrefix(prefix)
        }
        return value
    }

    private fun source(path: String): File {
        require(path.isNotBlank())
        val root = sourceRoot.canonicalFile
        val raw = unexpandedPath(path)
        require(raw.isNotBlank())
        val candidate = File(raw)
        val file = (if (candidate.isAbsolute) candidate else File(root, raw)).canonicalFile
        require(file.toPath().startsWith(root.toPath()) && file != root)
        return file
    }

    fun normalizeSourcePath(path: String): String {
        val root = sourceRoot.canonicalFile
        val file = source(path)
        return root.toPath().relativize(file.toPath()).toString().replace('\\', '/')
    }

    private fun validateWritablePath(path: String) {
        val segments = path.replace('\\', '/').lowercase().split('/')
        require(segments.none { it in setOf(".gamedump", "gamedump", "saves", "save", "settings", "keys") })
        require(!segments.last().endsWith(".keys") && segments.last() != "settings.json")
    }

    fun read(id: String): JSONObject = JSONObject(File(taskDir(id), "state.json").readText())

    fun list(): List<AgentTaskSummary> = taskRoot().listFiles()
        ?.asSequence()
        ?.filter { it.isDirectory && File(it, "state.json").isFile }
        ?.mapNotNull { directory ->
            runCatching {
                val state = JSONObject(File(directory, "state.json").readText())
                AgentTaskSummary(
                    id = directory.name,
                    request = state.optString("request"),
                    status = state.optString("status", "unknown"),
                    currentStep = state.optInt("currentStep", 0),
                    totalSteps = state.optJSONArray("steps")?.length() ?: 0,
                    updatedAtMillis = state.optLong("updatedAtMillis", 0L),
                    titleId = state.optString("titleId"),
                )
            }.getOrNull()
        }
        ?.sortedByDescending { it.updatedAtMillis }
        ?.toList()
        ?: emptyList()

    fun inspect(id: String): AgentTaskDetails {
        val state = read(id)
        val summary = list().first { it.id == id }
        val steps = state.optJSONArray("steps")?.let { array ->
            (0 until array.length()).map { index -> AgentTaskStep.from(index, array.getJSONObject(index)) }
        } ?: emptyList()
        val check = resumeCheck(id)
        return AgentTaskDetails(summary, steps, check.canContinue, check.conflicts, check.reanalyzeSteps,
            state.optString("titleId"), state.optString("game"), state.optString("request"))
    }

    fun resumeCheck(id: String, request: String? = null, titleId: String? = null): AgentTaskResumeCheck {
        val state = runCatching { read(id) }.getOrElse {
            return AgentTaskResumeCheck(false, listOf("Task state is unreadable"), emptyList())
        }
        val conflicts = mutableListOf<String>()
        if (request != null && request != state.optString("request")) conflicts += "Task request does not match"
        if (titleId != null && titleId.isNotBlank() && titleId != state.optString("titleId")) {
            conflicts += "Game title ID does not match"
        }
        val originals = state.optJSONObject("originals")
        if (originals != null) {
            for (path in originals.keys()) {
                if (!verifyOriginal(id, path, state)) conflicts += "Original backup is invalid: $path"
            }
        }
        val changed = state.optJSONArray("changedPaths")
        if (changed != null) {
            for (index in 0 until changed.length()) {
                val entry = changed.opt(index)
                val path = if (entry is JSONObject) entry.optString("path") else entry?.toString().orEmpty()
                val expected = if (entry is JSONObject) entry.optString("sha256") else ""
                val exists = if (entry is JSONObject) entry.optBoolean("exists", true) else true
                if (path.isBlank() || (exists && (expected.isBlank() || !matches(path, expected))) ||
                    (!exists && runCatching { source(path).exists() }.getOrDefault(true))) {
                    conflicts += "Changed file conflicts: ${path.ifBlank { "unknown" }}"
                }
            }
        }
        if (state.optInt("schemaVersion", 0) < 2 && state.optInt("toolCalls", 0) > 0) {
            conflicts += "This task predates verified edit snapshots; continuation needs re-analysis"
        }
        val reanalyze = mutableListOf<Int>()
        val steps = state.optJSONArray("steps")
        if (steps != null) {
            for (index in 0 until steps.length()) {
                val step = steps.optJSONObject(index) ?: continue
                if (step.optString("status") in setOf("done", "skipped") &&
                    !hasEvidenceForStep(state, step)) reanalyze += index + 1
            }
        }
        return AgentTaskResumeCheck(conflicts.isEmpty(), conflicts, reanalyze)
    }

    fun prepareResume(id: String, titleId: String? = null): AgentTaskResumeCheck {
        val check = resumeCheck(id, titleId = titleId)
        if (!check.canContinue || check.reanalyzeSteps.isEmpty()) return check
        val state = read(id)
        val steps = state.optJSONArray("steps") ?: return check
        for (number in check.reanalyzeSteps) {
            val step = steps.getJSONObject(number - 1)
            if (step.optString("status") != "pending") step.put("previousStatus", step.optString("status"))
            step.put("status", "pending").put("verified", false)
        }
        state.put("updatedAtMillis", System.currentTimeMillis())
        write(id, state)
        return check
    }

    fun write(id: String, state: JSONObject) {
        val directory = taskDir(id)
        check(directory.isDirectory || directory.mkdirs())
        val temporary = File.createTempFile("state-", ".tmp", directory)
        try {
            temporary.writeText(state.toString(2))
            Files.move(temporary.toPath(), File(directory, "state.json").toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    fun snapshot(id: String, path: String, state: JSONObject, preEdit: Boolean = false) {
        val normalized = normalizeSourcePath(path)
        validateWritablePath(normalized)
        val file = source(normalized)
        val originals = state.optJSONObject("originals") ?: JSONObject().also { state.put("originals", it) }
        require(!originals.has(normalized))
        val entry = JSONObject()
            .put("preEdit", preEdit)
            .put("capture", if (preEdit) "pre-edit" else "tool-started")
        if (!file.exists()) {
            originals.put(normalized, entry.put("existed", false).put("size", 0).put("sha256", ""))
            write(id, state)
            return
        }
        require(file.isFile)
        val bytes = file.readBytes()
        val backup = File(taskDir(id), "original/${hash(normalized.toByteArray())}")
        check(backup.parentFile?.isDirectory == true || backup.parentFile?.mkdirs() == true)
        check(!backup.exists())
        writeAtomic(backup, bytes)
        originals.put(normalized, entry.put("backup", backup.name).put("size", bytes.size).put("sha256", hash(bytes)))
        write(id, state)
    }

    fun verifyOriginal(id: String, path: String, state: JSONObject): Boolean {
        val normalized = runCatching { normalizeSourcePath(path) }.getOrNull() ?: path
        val originals = state.optJSONObject("originals") ?: return false
        val entry = originals.optJSONObject(path) ?: originals.optJSONObject(normalized) ?: return false
        if (!entry.optBoolean("existed", true)) return true
        val name = entry.optString("backup")
        if (!name.matches(Regex("[0-9a-f]{64}"))) return false
        val backup = File(taskDir(id), "original/$name")
        return backup.isFile && backup.length() == entry.optLong("size", -1) &&
            hash(backup.readBytes()) == entry.optString("sha256")
    }

    fun matches(path: String, expectedHash: String): Boolean = runCatching {
        val file = source(path)
        file.isFile && hash(file.readBytes()) == expectedHash
    }.getOrDefault(false)

    fun currentHash(path: String): String? = runCatching {
        val file = source(path)
        if (file.isFile) hash(file.readBytes()) else null
    }.getOrNull()

    fun isExistingDirectory(path: String): Boolean = runCatching { source(path).isDirectory }.getOrDefault(false)

    fun readSourceText(path: String): String? = runCatching {
        val file = source(path)
        if (!file.isFile || file.length() > 2_000_000L) null else file.readText()
    }.getOrNull()

    /**
     * A cheap manifest of the source tree: relative path -> "mtime_ns:size".
     *
     * The task turn uses it as a build-time fallback: a change an edit heuristic
     * missed still shows up as a different signature before the build. Build and
     * VCS output folders and the assistant's own workspace are skipped.
     */
    fun sourceManifest(): Map<String, String> {
        val root = runCatching { sourceRoot.canonicalFile }.getOrNull() ?: return emptyMap()
        if (!root.isDirectory) return emptyMap()
        val workspaceRoot = runCatching { workspace.canonicalFile }.getOrNull()
        if (workspaceRoot == root) return emptyMap()
        val out = LinkedHashMap<String, String>()
        val pending = ArrayDeque<File>()
        pending.add(root)
        while (pending.isNotEmpty() && out.size < MANIFEST_LIMIT) {
            val directory = pending.removeLast()
            val children = directory.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    if (child.name in MANIFEST_IGNORED_DIRS) continue
                    if (workspaceRoot != null &&
                        runCatching { child.canonicalFile == workspaceRoot }.getOrDefault(false)
                    ) continue
                    pending.add(child)
                } else if (child.isFile) {
                    val relative = runCatching {
                        root.toPath().relativize(child.toPath()).toString().replace('\\', '/')
                    }.getOrNull() ?: continue
                    val modified = runCatching {
                        Files.getLastModifiedTime(child.toPath()).to(TimeUnit.NANOSECONDS)
                    }.getOrNull() ?: continue
                    out[relative] = "$modified:${child.length()}"
                }
            }
        }
        return out
    }

    /** The normalized path when it is inside the source tree and safe to track, else null. */
    fun trackableSourcePath(path: String): String? = runCatching {
        val normalized = normalizeSourcePath(path)
        validateWritablePath(normalized)
        normalized
    }.getOrNull()

    fun recordChangedPath(id: String, path: String, state: JSONObject) {
        val normalized = normalizeSourcePath(path)
        val file = source(normalized)
        val exists = file.isFile
        val digest = if (exists) hash(file.readBytes()) else ""
        val changed = state.optJSONArray("changedPaths") ?: JSONArray().also { state.put("changedPaths", it) }
        for (index in changed.length() - 1 downTo 0) {
            if (changed.optJSONObject(index)?.optString("path") == normalized) changed.remove(index)
        }
        changed.put(JSONObject().put("path", normalized).put("sha256", digest).put("exists", exists))
        write(id, state.put("updatedAtMillis", System.currentTimeMillis()))
    }

    fun restore(id: String, path: String, expectedCurrentHash: String, state: JSONObject): Boolean {
        val normalized = runCatching { normalizeSourcePath(path) }.getOrNull() ?: return false
        val file = runCatching { source(normalized) }.getOrNull() ?: return false
        val directory = taskDir(id)
        val lockFile = File(directory, ".restore.lock")
        check(directory.isDirectory || directory.mkdirs())
        FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                if (expectedCurrentHash.isNotBlank() && (!file.isFile || hash(file.readBytes()) != expectedCurrentHash)) return false
                if (expectedCurrentHash.isBlank() && file.exists()) return false
                if (!verifyOriginal(id, normalized, state)) return false
                val original = state.optJSONObject("originals")?.optJSONObject(normalized) ?: return false
                // Tool-start snapshots arrive after execution has begun; they are not a
                // guaranteed pre-edit copy and must never be restored as the original file.
                if (!original.optBoolean("preEdit", false)) return false
                val recoveryName = if (file.isFile) saveRecovery(directory, file.readBytes(), 0, expectedCurrentHash) else ""
                val recoverySnapshots = state.optJSONArray("recoverySnapshots")
                    ?: JSONArray().also { state.put("recoverySnapshots", it) }
                if (file.isFile) recoverySnapshots.put(JSONObject().put("path", normalized).put("file", recoveryName)
                    .put("sha256", expectedCurrentHash))
                if (original.optBoolean("existed", true)) {
                    val backup = File(directory, "original/${original.getString("backup")}")
                    val temporary = File.createTempFile("restore-", ".tmp", file.parentFile)
                    try {
                        Files.copy(backup.toPath(), temporary.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    } finally {
                        temporary.delete()
                    }
                } else if (file.exists() && !file.delete()) return false
                val changed = state.optJSONArray("changedPaths")
                for (index in (changed?.length() ?: 0) - 1 downTo 0) {
                    if (changed?.optJSONObject(index)?.optString("path") == normalized) changed.remove(index)
                }
                write(id, state.put("updatedAtMillis", System.currentTimeMillis()))
                return true
            }
        }
    }

    fun beginAttempt(id: String, attemptNo: Int, files: Collection<String>, state: JSONObject): Boolean {
        require(attemptNo > 0)
        val directory = taskDir(id)
        check(directory.isDirectory || directory.mkdirs())
        val lockFile = File(directory, ".restore.lock")
        return FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use lockUse@{
                val attempts = state.optJSONObject("attempts") ?: JSONObject().also { state.put("attempts", it) }
                val key = attemptNo.toString()
                val attempt = attempts.optJSONObject(key) ?: JSONObject()
                    .put("attempt", attemptNo)
                    .put("startedAtMillis", System.currentTimeMillis())
                    .put("status", "pending")
                    .put("files", JSONObject())
                attempts.put(key, attempt)
                if (attempt.optString("status") in setOf("restored", "restore-conflict", "succeeded", "failed")) {
                    return@lockUse false
                }
                val entries = attempt.optJSONObject("files") ?: JSONObject().also { attempt.put("files", it) }
                val attemptDir = File(directory, "attempts/$attemptNo")
                for (raw in files) {
                    val path = normalizeSourcePath(raw)
                    validateWritablePath(path)
                    val file = source(path)
                    val existing = entries.optJSONObject(path)
                    if (existing != null) {
                        if (existing.optBoolean("existed") && !verifyAttemptBackup(attemptDir, existing)) {
                            return@lockUse false
                        }
                        if (file.isFile) {
                            val bytes = file.readBytes()
                            existing.put("expectedExists", true)
                                .put("expectedSha256", hash(bytes))
                                .put("expectedSize", bytes.size)
                                .put("expectedRecorded", true)
                        } else {
                            existing.put("expectedExists", false).put("expectedSha256", "")
                                .put("expectedRecorded", true)
                        }
                    } else if (file.exists() && !file.isFile) {
                        return@lockUse false
                    } else if (file.isFile) {
                        val bytes = file.readBytes()
                        val digest = hash(bytes)
                        val backup = File(attemptDir, hash(path.toByteArray()))
                        check(backup.parentFile?.isDirectory == true || backup.parentFile?.mkdirs() == true)
                        check(!backup.exists())
                        writeAtomic(backup, bytes)
                        entries.put(path, JSONObject()
                            .put("existed", true)
                            .put("backup", backup.name)
                            .put("size", bytes.size)
                            .put("sha256", digest)
                            .put("expectedExists", true)
                            .put("expectedSha256", digest)
                            .put("expectedRecorded", false))
                    } else {
                        entries.put(path, JSONObject()
                            .put("existed", false)
                            .put("size", 0)
                            .put("sha256", "")
                            .put("expectedExists", false)
                            .put("expectedSha256", "")
                            .put("expectedRecorded", false))
                    }
                }
                val created = JSONArray()
                for (path in entries.keys()) {
                    if (!entries.getJSONObject(path).optBoolean("existed")) created.put(path)
                }
                attempt.put("createdPaths", created).put("updatedAtMillis", System.currentTimeMillis())
                state.put("updatedAtMillis", System.currentTimeMillis())
                write(id, state)
                true
            }
        }
    }

    fun restoreAttempt(id: String, attemptNo: Int, state: JSONObject): Boolean {
        val directory = taskDir(id)
        val lockFile = File(directory, ".restore.lock")
        check(directory.isDirectory || directory.mkdirs())
        return FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use lockUse@{
                val attempts = state.optJSONObject("attempts") ?: return@lockUse false
                val attempt = attempts.optJSONObject(attemptNo.toString()) ?: return@lockUse false
                val entries = attempt.optJSONObject("files") ?: JSONObject()
                val attemptDir = File(directory, "attempts/$attemptNo")
                val conflicts = JSONArray()
                val restoredPaths = JSONArray()
                val recoverySnapshots = state.optJSONArray("recoverySnapshots")
                    ?: JSONArray().also { state.put("recoverySnapshots", it) }
                for (path in entries.keys().asSequence().sorted()) {
                    val entry = entries.optJSONObject(path) ?: continue
                    val file = runCatching { source(path) }.getOrNull()
                    if (file == null) {
                        conflicts.put(path)
                        continue
                    }
                    val existed = entry.optBoolean("existed")
                    val expectedExists = entry.optBoolean("expectedExists", existed)
                    val expectedHash = entry.optString("expectedSha256")
                    if (expectedHash.isBlank() && expectedExists) {
                        conflicts.put(path)
                        continue
                    }
                    if (existed) {
                        if (!file.isFile) {
                            conflicts.put(path)
                            continue
                        }
                        val current = file.readBytes()
                        val currentHash = hash(current)
                        val enforceExpected = entry.optBoolean("expectedRecorded", true)
                        if ((enforceExpected && currentHash != expectedHash) ||
                            !verifyAttemptBackup(attemptDir, entry)
                        ) {
                            conflicts.put(path)
                            continue
                        }
                        val backup = File(attemptDir, entry.getString("backup"))
                        val recoveryName = saveRecovery(directory, current, attemptNo, currentHash)
                        recoverySnapshots.put(JSONObject().put("path", path).put("file", recoveryName)
                            .put("sha256", currentHash).put("attempt", attemptNo))
                        val temporary = File.createTempFile("restore-attempt-", ".tmp", file.parentFile)
                        try {
                            Files.copy(backup.toPath(), temporary.toPath(), StandardCopyOption.REPLACE_EXISTING)
                            if (!file.isFile || hash(file.readBytes()) != currentHash) {
                                conflicts.put(path)
                                continue
                            }
                            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        } catch (_: Exception) {
                            conflicts.put(path)
                            continue
                        } finally {
                            temporary.delete()
                        }
                        if (!file.isFile || hash(file.readBytes()) != entry.optString("sha256")) {
                            conflicts.put(path)
                            continue
                        }
                        restoredPaths.put(path)
                    } else {
                        if (!file.exists()) {
                            restoredPaths.put(path)
                            continue
                        }
                        // A new file is deleted only when its content still matches the
                        // attempt output. An unrefreshed beginAttempt entry has no
                        // attempt-time hash (expectedRecorded=false), so there is nothing
                        // to compare against: refuse the deletion and report the conflict.
                        if (!file.isFile || !entry.optBoolean("expectedRecorded", false) ||
                            !expectedExists || expectedHash.isBlank()
                        ) {
                            conflicts.put(path)
                            continue
                        }
                        val current = file.readBytes()
                        val currentHash = hash(current)
                        if (currentHash != expectedHash) {
                            conflicts.put(path)
                            continue
                        }
                        val recoveryName = saveRecovery(directory, current, attemptNo, currentHash)
                        recoverySnapshots.put(JSONObject().put("path", path).put("file", recoveryName)
                            .put("sha256", currentHash).put("attempt", attemptNo))
                        if (!file.delete()) {
                            conflicts.put(path)
                            continue
                        }
                        restoredPaths.put(path)
                    }
                }
                attempt.put("restoreConflicts", conflicts)
                attempt.put("restoredPaths", restoredPaths)
                attempt.put("status", if (conflicts.length() == 0) "restored" else "restore-conflict")
                attempt.put("restoredAtMillis", System.currentTimeMillis())
                state.put("updatedAtMillis", System.currentTimeMillis())
                write(id, state)
                conflicts.length() == 0
            }
        }
    }

    private fun verifyAttemptBackup(directory: File, entry: JSONObject): Boolean {
        val name = entry.optString("backup")
        if (!name.matches(Regex("[0-9a-f]{64}"))) return false
        val backup = File(directory, name)
        return backup.isFile && backup.length() == entry.optLong("size", -1) &&
            hash(backup.readBytes()) == entry.optString("sha256")
    }

    private fun saveRecovery(directory: File, bytes: ByteArray, attemptNo: Int, expectedHash: String): String {
        val recovery = File(directory, "recovery").also { check(it.isDirectory || it.mkdirs()) }
        val base = "${System.currentTimeMillis()}-$attemptNo-$expectedHash"
        var candidate = File(recovery, base)
        var suffix = 1
        while (candidate.exists()) {
            candidate = File(recovery, "$base-${suffix++}")
        }
        writeAtomic(candidate, bytes)
        return candidate.name
    }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val parent = requireNotNull(target.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val temporary = File.createTempFile("snapshot-", ".tmp", parent)
        try {
            temporary.writeBytes(bytes)
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }

    private fun taskRoot(): File = File(workspace, "tasks")

    private fun hasEvidenceForStep(state: JSONObject, step: JSONObject): Boolean {
        val evidence = state.optJSONArray("buildEvidence") ?: return false
        val id = step.optString("id")
        if (id.isBlank()) return false
        for (index in 0 until evidence.length()) {
            val item = evidence.optJSONObject(index) ?: continue
            val stepId = item.optString("stepId")
            val legacy = !item.has("status") && !item.has("artifacts")
            if (legacy) {
                // Older evidence entries carry only attempt/toolCallId/summary. Keep them
                // compatible (the build tool call id is also the step id) instead of silently
                // resetting completed steps on resume.
                if (stepId == id || item.optString("toolCallId") == id) return true
                continue
            }
            if (stepId != id) continue
            if (item.optString("status") != "succeeded") continue
            val artifacts = item.optJSONArray("artifacts") ?: continue
            if (artifacts.length() == 0) continue
            val valid = (0 until artifacts.length()).all { artifactIndex ->
                val artifact = artifacts.optJSONObject(artifactIndex)
                val path = artifact?.optString("path").orEmpty()
                val digest = artifact?.optString("sha256").orEmpty()
                path.isNotBlank() && digest.isNotBlank() && matches(path, digest)
            }
            if (valid) return true
        }
        return false
    }

    companion object {
        private const val MANIFEST_LIMIT = 50_000
        private val MANIFEST_IGNORED_DIRS = setOf(
            ".git", ".gradle", ".cache", "build", "__pycache__", "node_modules",
            ".gamedump", "gamedump", ".idea", "dist", "out",
        )

        fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

data class AgentTaskSummary(
    val id: String,
    val request: String,
    val status: String,
    val currentStep: Int,
    val totalSteps: Int,
    val updatedAtMillis: Long,
    val titleId: String,
)

data class AgentTaskResumeCheck(
    val canContinue: Boolean,
    val conflicts: List<String>,
    val reanalyzeSteps: List<Int>,
)
