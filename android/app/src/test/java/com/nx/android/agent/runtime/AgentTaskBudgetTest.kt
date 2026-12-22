package com.nx.android.agent.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentTaskBudgetTest {
    @Test
    fun `each exhausted limit stops work`() {
        assertFalse(AgentTaskBudget(0).canStart(AgentTaskBudget.WALL_MILLIS))
        assertFalse(AgentTaskBudget(0, toolCalls = 80).canStart(0))
        assertFalse(AgentTaskBudget(0, compileAttempts = 3).canStart(0))
        assertFalse(AgentTaskBudget(0, reportedCostUsd = 2.0).canStart(0))
        assertFalse(AgentTaskBudget(0, generatedTokens = 20_000).canStart(0))
    }

    @Test
    fun `prospective work must fit remaining resources`() {
        val budget = AgentTaskBudget(0, toolCalls = 79, compileAttempts = 2, generatedTokens = 19_999)
        assertTrue(budget.canStart(1, additionalToolCalls = 1, additionalCompiles = 1, additionalGeneratedTokens = 1))
        assertFalse(budget.canStart(1, expectedDurationMillis = AgentTaskBudget.WALL_MILLIS - 1))
        assertFalse(budget.canStart(1, additionalToolCalls = 2))
        assertFalse(budget.canStart(1, additionalCompiles = 2))
        assertFalse(budget.canStart(1, additionalGeneratedTokens = 2))
        assertFalse(AgentTaskBudget(0, reportedCostUsd = 1.5).canStart(1, additionalCostUsd = 0.6))
    }

    @Test
    fun `unknown cost uses output tokens and invalid accounting fails closed`() {
        assertFalse(AgentTaskBudget(0, generatedTokens = 20_000).canStart(1))
        assertTrue(AgentTaskBudget(0, reportedCostUsd = 0.5, generatedTokens = 20_000).canStart(1))
        assertFalse(AgentTaskBudget(100).canStart(99))
        assertFalse(AgentTaskBudget(0, reportedCostUsd = Double.NaN).canStart(1))
        assertFalse(AgentTaskBudget(0).canStart(1, additionalCostUsd = Double.NaN))
    }
}
