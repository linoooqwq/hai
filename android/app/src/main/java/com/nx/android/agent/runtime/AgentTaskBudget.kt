package com.nx.android.agent.runtime

/** Resource accounting for a resumable task; unavailable cost uses output tokens instead. */
data class AgentTaskBudget(
    val startedAtMillis: Long,
    val toolCalls: Int = 0,
    val compileAttempts: Int = 0,
    val reportedCostUsd: Double? = null,
    val generatedTokens: Long = 0,
) {
    fun canStart(
        nowMillis: Long,
        expectedDurationMillis: Long = 0,
        additionalToolCalls: Int = 0,
        additionalCompiles: Int = 0,
        additionalCostUsd: Double = 0.0,
        additionalGeneratedTokens: Long = 0,
    ): Boolean {
        if (nowMillis < startedAtMillis || expectedDurationMillis < 0 ||
            toolCalls < 0 || compileAttempts < 0 || generatedTokens < 0 ||
            additionalToolCalls < 0 || additionalCompiles < 0 ||
            additionalGeneratedTokens < 0 || !additionalCostUsd.isFinite() || additionalCostUsd < 0 ||
            (reportedCostUsd != null && (!reportedCostUsd.isFinite() || reportedCostUsd < 0))
        ) return false
        val elapsed = nowMillis - startedAtMillis
        if (elapsed >= WALL_MILLIS || expectedDurationMillis >= WALL_MILLIS - elapsed) return false
        if (toolCalls >= TOOL_CALLS || additionalToolCalls > TOOL_CALLS - toolCalls) return false
        if (compileAttempts >= COMPILES || additionalCompiles > COMPILES - compileAttempts) return false
        return if (reportedCostUsd == null) {
            generatedTokens < OUTPUT_TOKENS && additionalGeneratedTokens <= OUTPUT_TOKENS - generatedTokens
        } else {
            reportedCostUsd < COST_USD && additionalCostUsd <= COST_USD - reportedCostUsd
        }
    }

    companion object {
        const val WALL_MILLIS = 15 * 60 * 1000L
        const val TOOL_CALLS = 80
        const val COMPILES = 3
        const val COST_USD = 2.0
        const val OUTPUT_TOKENS = 20_000L
    }
}
