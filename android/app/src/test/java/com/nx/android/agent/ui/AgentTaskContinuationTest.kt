package com.nx.android.agent.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Continue's hand-off to send(): the running-turn race and the pending task id. */
class AgentTaskContinuationTest {

    @Test
    fun `continue is refused while a turn is running`() {
        val continuation = AgentTaskContinuation()
        assertFalse(continuation.claim("task-1", running = true))
        assertNull(continuation.pending)
        assertNull(continuation.take())
    }

    @Test
    fun `a turn that started before continue resumed keeps the running turn`() {
        val continuation = AgentTaskContinuation()
        assertTrue(continuation.claim("task-1", running = false))
        // The player's send started an ordinary turn before continue's main-thread
        // step: the second claim is refused instead of overwriting that turn.
        assertFalse(continuation.claim("task-2", running = true))
        // The earlier claim still belongs to the next send, once.
        assertEquals("task-1", continuation.take())
        assertNull(continuation.take())
    }

    @Test
    fun `the pending task id is passed to exactly one send`() {
        val continuation = AgentTaskContinuation()
        assertTrue(continuation.claim("task-7", running = false))
        assertEquals("task-7", continuation.pending)
        assertEquals("task-7", continuation.take())
        assertNull(continuation.pending)
        // A later ordinary message starts a new task, not a resume of task-7.
        assertNull(continuation.take())
    }

    @Test
    fun `a claim is dropped when send did not start a turn`() {
        val continuation = AgentTaskContinuation()
        assertTrue(continuation.claim("task-3", running = false))
        continuation.clearIfIdle(running = false)
        assertNull(continuation.pending)
        assertTrue(continuation.claim("task-4", running = false))
        continuation.clearIfIdle(running = true)
        assertEquals("task-4", continuation.take())
    }
}
