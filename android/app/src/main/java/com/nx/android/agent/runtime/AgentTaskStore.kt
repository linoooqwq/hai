package com.nx.android.agent.runtime

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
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
                if (path.isBlank() || expected.isBlank() || !matches(path, expected)) {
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
                    !step.optBoolean("verified", false) && !hasEvidenceForStep(state, step)
                ) reanalyze += index + 1
            }
        }
        return AgentTaskResumeCheck(conflicts.isEmpty(), conflicts, reanalyze)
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

    fun snapshot(id: String, path: String, state: JSONObject) {
        val normalized = normalizeSourcePath(path)
        validateWritablePath(normalized)
        val file = source(normalized)
        require(file.isFile)
        val originals = state.optJSONObject("originals") ?: JSONObject().also { state.put("originals", it) }
        require(!originals.has(normalized))
        val bytes = file.readBytes()
        val backup = File(taskDir(id), "original/${hash(normalized.toByteArray())}")
        check(backup.parentFile?.isDirectory == true || backup.parentFile?.mkdirs() == true)
        check(!backup.exists())
        writeAtomic(backup, bytes)
        originals.put(normalized, JSONObject().put("backup", backup.name).put("size", bytes.size).put("sha256", hash(bytes)))
        write(id, state)
    }

    fun verifyOriginal(id: String, path: String, state: JSONObject): Boolean {
        val normalized = runCatching { normalizeSourcePath(path) }.getOrNull() ?: path
        val originals = state.optJSONObject("originals") ?: return false
        val entry = originals.optJSONObject(path) ?: originals.optJSONObject(normalized) ?: return false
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

    fun restore(id: String, path: String, expectedCurrentHash: String, state: JSONObject): Boolean {
        val normalized = runCatching { normalizeSourcePath(path) }.getOrNull() ?: return false
        val file = runCatching { source(normalized) }.getOrNull() ?: return false
        val directory = taskDir(id)
        val lockFile = File(directory, ".restore.lock")
        check(directory.isDirectory || directory.mkdirs())
        FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                if (!file.isFile || hash(file.readBytes()) != expectedCurrentHash) return false
                if (!verifyOriginal(id, normalized, state)) return false
                val original = state.optJSONObject("originals")?.optJSONObject(normalized) ?: return false
                val backup = File(directory, "original/${original.getString("backup")}")
                val recoveryName = saveRecovery(directory, file.readBytes(), 0, expectedCurrentHash)
                val recoverySnapshots = state.optJSONArray("recoverySnapshots")
                    ?: JSONArray().also { state.put("recoverySnapshots", it) }
                recoverySnapshots.put(JSONObject().put("path", normalized).put("file", recoveryName)
                    .put("sha256", expectedCurrentHash))
                val temporary = File.createTempFile("restore-", ".tmp", file.parentFile)
                try {
                    Files.copy(backup.toPath(), temporary.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    if (hash(file.readBytes()) != expectedCurrentHash) return false
                    Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    temporary.delete()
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
                        val enforceExpected = entry.optBoolean("expectedRecorded", true)
                        if (!file.isFile || (enforceExpected && !expectedExists)) {
                            conflicts.put(path)
                            continue
                        }
                        val current = file.readBytes()
                        val currentHash = hash(current)
                        if (enforceExpected && currentHash != expectedHash) {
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
        for (index in 0 until evidence.length()) {
            val item = evidence.optJSONObject(index) ?: continue
            if (id.isBlank() || item.optString("stepId") == id) return true
        }
        return false
    }

    companion object {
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
