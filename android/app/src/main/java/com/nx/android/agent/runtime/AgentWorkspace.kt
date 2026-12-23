package com.nx.android.agent.runtime

import com.nx.android.core.storage.AppPaths
import java.io.File
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The assistant's own working folder: the rendered conversations and the memory, the ones the
 * assistant writes for itself.
 *
 * The material the assistant works by (the working agreement, the skills, the agent definitions,
 * the knowledge we ship) is not here: it is planted on the device where the engine reads it, and
 * the tree it comes from is the App's.
 */
@Singleton
class AgentWorkspace internal constructor(
    val root: File,
    private val planter: AgentPlanter,
) {

    @Inject
    constructor(paths: AppPaths, planter: AgentPlanter) : this(paths.agentWorkspace, planter)

    private val memoryMd: File get() = File(root, "MEMORY.md")
    private val memoryRoot: File get() = File(root, "memory")
    private val pageState: File get() = File(root.parentFile?.parentFile, "page-state.json")

    fun ensure(): File {
        root.mkdirs()
        // the material has to be on the device before the engine starts: it reads its agreement,
        // its skills and its agent definitions when it comes up
        planter.plant()
        // the memory is the assistant's own: it writes that, we only read it
        if (!memoryMd.isFile) memoryMd.writeText("")
        return root
    }

    fun readMemory(): String = readMemory("")

    /** Load only the memory tiers relevant to this turn, never the whole memory tree. */
    fun readMemory(userText: String, maxChars: Int = 6_000): String {
        val files = mutableListOf(AgentMemoryLayer.GLOBAL to memoryMd)
        val titleId = titleId()
        if (AgentContext.needsDevice(userText)) {
            files += AgentMemoryLayer.DEVICE to File(memoryRoot, "device.md")
        }
        if (titleId.isNotBlank()) {
            files += AgentMemoryLayer.GAME to AgentContext.gameFile(root, titleId)
        }
        if (AgentContext.needsFault(userText)) {
            val faults = File(memoryRoot, "fault")
            if (faults.isDirectory) faults.listFiles { file -> file.extension == "md" }
                ?.sortedBy { it.name }
                ?.forEach { files += AgentMemoryLayer.FAULT to it }
        }
        files += AgentMemoryLayer.TEMPORARY to File(memoryRoot, "temporary.md")
        files += AgentMemoryLayer.TEMPORARY to File(root, "TASK_SUMMARY.md")
        return AgentContext.boundedLayers(files, maxChars)
    }

    fun saveTaskSummaryIfNeeded(tokens: Long, window: Long, text: String): Boolean {
        if (!AgentContext.nearLimit(tokens, window)) return false
        val file = File(root, "TASK_SUMMARY.md")
        file.parentFile?.mkdirs()
        file.writeText(AgentContext.taskSummary(text), Charsets.UTF_8)
        return true
    }

    fun cachedAnalysis(source: File): String? {
        val result = analysisResult(source)
        val stamp = analysisStamp(source)
        if (!result.isFile || !stamp.isFile) return null
        val current = runCatching { fingerprint(source) }.getOrNull() ?: return null
        val recorded = runCatching { stamp.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return null
        return if (recorded == current) runCatching { result.readText(Charsets.UTF_8) }.getOrNull() else null
    }

    fun cacheAnalysis(source: File, analysis: String) {
        val result = analysisResult(source)
        result.parentFile?.mkdirs()
        result.writeText(analysis, Charsets.UTF_8)
        analysisStamp(source).writeText(fingerprint(source), Charsets.UTF_8)
    }

    private fun titleId(): String {
        val text = runCatching { if (pageState.isFile) pageState.readText(Charsets.UTF_8) else "" }.getOrDefault("")
        return Regex("\"titleId\"\\s*:\\s*\"([0-9A-Fa-f]{16})\"")
            .find(text)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun analysisResult(source: File): File =
        File(File(root, "analysis"), "${safeFileName(source)}.md")

    private fun analysisStamp(source: File): File =
        File(File(root, "analysis"), "${safeFileName(source)}.sha256")

    private fun safeFileName(source: File): String =
        MessageDigest.getInstance("SHA-256")
            .digest(source.absolutePath.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun fingerprint(source: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count <= 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
