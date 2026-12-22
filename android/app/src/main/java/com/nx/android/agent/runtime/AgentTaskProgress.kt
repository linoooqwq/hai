package com.nx.android.agent.runtime

import org.json.JSONObject

data class AgentTaskStep(
    val number: Int,
    val description: String,
    val status: String,
    val result: String,
) {
    companion object {
        fun from(index: Int, value: JSONObject): AgentTaskStep = AgentTaskStep(
            number = index + 1,
            description = value.optString("description").ifBlank { value.optString("id") },
            status = value.optString("status", "pending"),
            result = value.optString("result"),
        )
    }
}

data class AgentTaskDetails(
    val summary: AgentTaskSummary,
    val steps: List<AgentTaskStep>,
    val canContinue: Boolean,
    val conflicts: List<String>,
    val reanalyzeSteps: List<Int>,
    val titleId: String,
    val game: String,
    val request: String,
)
