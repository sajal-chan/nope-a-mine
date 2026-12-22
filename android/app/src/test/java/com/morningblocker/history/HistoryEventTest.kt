package com.morningblocker.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryEventTest {
    @Test
    fun delayedCompletionKeepsScheduledOccurrenceAndStableSessionIdentity() {
        val first = HistoryEvent.sessionCompleted("session-1", 1_000, 1_500)
        val retry = HistoryEvent.sessionCompleted("session-1", 1_000, 1_900)
        val nextSession = HistoryEvent.sessionCompleted("session-2", 1_000, 1_500)
        val start = HistoryEvent.sessionStarted("session-1", 700, 800)

        assertEquals(HistoryEventType.SESSION_COMPLETED, first.type)
        assertEquals("session-1", first.sessionId)
        assertEquals(1_000L, first.occurredAtEpochMillis)
        assertEquals(1_500L, first.observedAtEpochMillis)
        assertEquals(first.eventId, retry.eventId)
        assertNotEquals(first.eventId, nextSession.eventId)
        assertNotEquals(first.eventId, start.eventId)
    }

    @Test
    fun pollingCountsOneEntryUntilAnotherForegroundPackageIsObserved() {
        val entries = HistoryEntryTracker()
        val instagram = "com.instagram.android"
        val first = requireNotNull(entries.observe("session-1", instagram, true, 1_000))
        assertNull(entries.observe("session-1", instagram, true, 1_500))
        assertNull(entries.observe("session-1", "com.example.other", false, 1_600))
        val reentry = requireNotNull(entries.observe("session-1", instagram, true, 500))

        assertEquals(HistoryEventType.APP_ENTRY_ATTEMPT, first.type)
        assertEquals(instagram, first.packageName)
        assertEquals("session-1", reentry.sessionId)
        assertEquals(500L, reentry.occurredAtEpochMillis)
        assertEquals(500L, reentry.observedAtEpochMillis)
        assertNotEquals(first.eventId, reentry.eventId)
    }

    @Test
    fun newSessionCanObserveAnAppThatWasAlreadyForeground() {
        val entries = HistoryEntryTracker()
        val instagram = "com.instagram.android"
        val previous = requireNotNull(entries.observe("session-1", instagram, true, 500))
        val current = requireNotNull(entries.observe("session-2", instagram, true, 500))
        assertNotEquals(previous.eventId, current.eventId)
        assertEquals("session-2", current.sessionId)
    }

    @Test
    fun separatePermissionInterruptionsCanShareTheSameClockTime() {
        val first = HistoryEvent.observed(HistoryEventType.PERMISSION_INTERRUPTED, null, 500)
        val second = HistoryEvent.observed(HistoryEventType.PERMISSION_INTERRUPTED, null, 500)
        assertNull(first.sessionId)
        assertNotEquals(first.eventId, second.eventId)
    }
}
