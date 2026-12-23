package com.nx.android.agent.runtime

import java.io.File

/** The memory tiers the assistant can load for a turn. */
enum class AgentMemoryLayer(val label: String) {
    GLOBAL("global"),
    DEVICE("device"),
    GAME("game"),
    FAULT("fault"),
    TEMPORARY("temporary"),
}

object AgentContext {
    private val deviceWords = setOf(
        "device", "gpu", "driver", "vulkan", "memory", "ram", "android", "system",
        "\u6027\u80fd", "\u663e\u5361", "\u9a71\u52a8", "\u8bbe\u5907", "\u5185\u5b58", "\u5e27\u7387", "\u9ed1\u5c4f",
    )
    private val faultWords = setOf(
        "crash", "error", "failed", "failure", "black", "screen", "freeze", "hang",
        "stutter", "log", "\u95ea\u9000", "\u62a5\u9519", "\u5931\u8d25", "\u9ed1\u5c4f", "\u5361\u987f", "\u5d29\u6e83", "\u65e5\u5fd7",
    )

    fun needsDevice(userText: String): Boolean = containsAny(userText, deviceWords)

    fun needsFault(userText: String): Boolean = containsAny(userText, faultWords)

    fun containsAny(text: String, words: Set<String>): Boolean {
        val normalized = text.lowercase()
        return words.any { word ->
            val lower = word.lowercase()
            // ASCII words match on word boundaries ("ram" must not hit "program");
            // Chinese words have no word boundaries and stay substring matches.
            if (lower.all { it.code < 128 }) {
                // Common inflections ("crash" -> "crashed"/"crashes") stay matched
                // without letting a short word hit the middle of another word.
                Regex("\\b${Regex.escape(lower)}(?:s|es|ed|d|ing)?\\b").containsMatchIn(normalized)
            } else {
                normalized.contains(lower)
            }
        }
    }

    fun boundedLayers(files: List<Pair<AgentMemoryLayer, File>>, maxChars: Int): String {
        var remaining = maxChars.coerceAtLeast(0)
        val blocks = mutableListOf<String>()
        for ((layer, file) in files) {
            if (remaining <= 0 || !file.isFile) continue
            val text = runCatching { file.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            if (text.isEmpty()) continue
            val block = "[${layer.label}]\n$text".take(remaining)
            blocks += block
            remaining -= block.length + 1
        }
        return blocks.joinToString("\n")
    }

    fun nearLimit(tokens: Long, window: Long, threshold: Double = 0.85): Boolean {
        // An out-of-range threshold is a configuration mistake: fail closed
        // (assume the limit is near) instead of silently disabling the summary.
        if (threshold.isNaN() || threshold <= 0.0 || threshold > 1.0) return true
        return window > 0 && tokens >= (window * threshold).toLong()
    }

    /** A compact local summary that does not require another model request. */
    fun taskSummary(text: String, maxChars: Int = 1200): String {
        val limit = maxChars.coerceAtLeast(0)
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val tail = lines.takeLast(8)
        val headings = lines.filter { it.startsWith("#") || it.startsWith("[") }
        // The tail is the newest evidence: reserve its budget first, then let
        // the headings fill only what is left.
        val chosenTail = mutableListOf<String>()
        for (line in tail.asReversed()) {
            if (line in chosenTail) continue
            val candidate = (listOf(line) + chosenTail).joinToString("\n")
            if (candidate.length > limit) break
            chosenTail.add(0, line)
        }
        if (chosenTail.isEmpty() && tail.isNotEmpty() && limit > 0) {
            chosenTail += tail.last().take(limit)
        }
        val chosenHead = mutableListOf<String>()
        for (line in headings) {
            if (line in chosenTail || line in chosenHead) continue
            val candidate = (chosenHead + line + chosenTail).joinToString("\n")
            // A long heading must not crowd out the shorter ones after it.
            if (candidate.length > limit) continue
            chosenHead += line
        }
        return (chosenHead + chosenTail).joinToString("\n").take(limit)
    }

    private fun safeName(value: String): String =
        value.trim().replace(Regex("[^A-Za-z0-9._-]+"), "_").take(120)

    fun gameFile(root: File, titleId: String): File =
        File(File(root, "memory/game"), "${safeName(titleId)}.md")
}
