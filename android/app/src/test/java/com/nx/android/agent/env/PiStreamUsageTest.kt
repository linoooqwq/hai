package com.nx.android.agent.env

import com.nx.android.agent.AgentEvent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PiStreamUsageTest {
    private fun usage(input: Long, cacheRead: Long, output: Long) =
        JSONObject().put("input", input).put("cacheRead", cacheRead).put("output", output)

    @Test
    fun `message_end updates output even when the context reading did not grow`() {
        val ledger = PiStreamUsage(chargeOutput = true)
        val update = ledger.observe(PiUsage.ofMessageUpdate(usage(100, 50, 10)), 0, 1000)
        assertEquals(AgentEvent.UsageUpdated(160, 1000, 0), update)
        assertEquals(0L, ledger.output)

        val end = ledger.observe(PiUsage.ofMessageEnd(usage(125, 25, 10)), 0, 1000)
        assertEquals(AgentEvent.UsageUpdated(160, 1000, 10), end)
        assertEquals(10L, ledger.output)
        assertEquals(10L, ledger.tokens)

        val next = ledger.observe(PiUsage.ofMessageEnd(usage(100, 50, 25)), 0, 1000)
        assertEquals(AgentEvent.UsageUpdated(175, 1000, 35), next)
        assertEquals(35L, ledger.output)
    }

    @Test
    fun `occupancy never drops below the session history tokens`() {
        val ledger = PiStreamUsage(chargeOutput = true)
        val event = ledger.observe(PiUsage.ofMessageEnd(usage(100, 50, 10)), 500, 1000)
        assertEquals(AgentEvent.UsageUpdated(500, 1000, 10), event)
    }

    @Test
    fun `turn_end provides the output fallback when no message output arrived`() {
        val ledger = PiStreamUsage(chargeOutput = true)
        val event = ledger.observe(PiUsage.ofTurnEnd(usage(100, 50, 500)), 0, 1000)
        assertEquals(AgentEvent.UsageUpdated(650, 1000, 0), event)
        assertEquals(0L, ledger.output)
        assertEquals(500L, ledger.tokens)
    }

    @Test
    fun `background turns report occupancy without charging generated tokens`() {
        val ledger = PiStreamUsage(chargeOutput = false)
        val event = ledger.observe(PiUsage.ofMessageEnd(usage(5, 0, 10)), 0, 1000)
        assertEquals(AgentEvent.UsageUpdated(15, 1000, 0), event)
        assertEquals(10L, ledger.tokens)
        assertNull(ledger.observe(PiUsage.ofMessageUpdate(usage(5, 0, 10)), 0, 1000))
        ledger.reset()
        assertEquals(0L, ledger.tokens)
    }
}
