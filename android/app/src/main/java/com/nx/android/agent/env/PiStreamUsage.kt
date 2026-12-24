package com.nx.android.agent.env

import com.nx.android.agent.AgentEvent
import org.json.JSONObject

/**
 * Usage numbers one parsed pi line reported.
 *
 * [seen] is the context occupancy the call saw (input + cacheRead + output),
 * [messageOutput] the generated output of a message that just ended, and
 * [endOutput] the whole turn's output reported at `turn_end`.
 */
internal data class PiUsage(
    val seen: Long = 0L,
    val messageOutput: Long = 0L,
    val endOutput: Long = 0L,
) {
    companion object {
        /** `message_update`: the running context occupancy. */
        fun ofMessageUpdate(usage: JSONObject): PiUsage = PiUsage(seen = seenOf(usage))

        /** `message_end`: the message's final occupancy and its generated output. */
        fun ofMessageEnd(usage: JSONObject): PiUsage =
            PiUsage(seen = seenOf(usage), messageOutput = usage.optLong("output"))

        /** `turn_end`: the whole turn's final occupancy and output. */
        fun ofTurnEnd(usage: JSONObject): PiUsage =
            PiUsage(seen = seenOf(usage), endOutput = usage.optLong("output"))

        private fun seenOf(usage: JSONObject): Long =
            usage.optLong("input") + usage.optLong("cacheRead") + usage.optLong("output")
    }
}

/**
 * Pure streaming-usage ledger for one engine turn.
 *
 * App turns charge generated output to the task budget; background turns report
 * occupancy only (their generated tokens belong to the follow-up message). The
 * demuxer owns one ledger per turn; [observe] only updates that ledger and
 * returns the streaming event, so the accounting is testable without a pi process.
 */
internal class PiStreamUsage(private val chargeOutput: Boolean) {
    var context: Long = 0L
        private set
    var output: Long = 0L
        private set
    var endOutput: Long = 0L
        private set

    val tokens: Long get() = if (output > 0L) output else endOutput

    fun reset() {
        context = 0L
        output = 0L
        endOutput = 0L
    }

    /**
     * Fold one line's usage into the ledger and return the event to stream.
     * Null when neither the context occupancy nor the charged output changed.
     *
     * Occupancy is the larger of the history's [sessionTokens] and the [PiUsage.seen]
     * this turn reported: both already count the whole conversation, so adding them
     * would double the session; taking the max keeps it monotonic.
     */
    fun observe(usage: PiUsage, sessionTokens: Long, window: Long): AgentEvent.UsageUpdated? {
        if (usage.messageOutput > 0L) output += usage.messageOutput
        if (usage.endOutput > 0L) endOutput = usage.endOutput
        val contextGrew = usage.seen > context
        if (contextGrew) context = usage.seen
        if (!contextGrew && !(chargeOutput && usage.messageOutput > 0L)) return null
        return AgentEvent.UsageUpdated(
            maxOf(sessionTokens, context),
            window,
            if (chargeOutput) output else 0L,
        )
    }
}
