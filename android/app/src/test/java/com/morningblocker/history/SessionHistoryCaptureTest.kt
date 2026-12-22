package com.morningblocker.history

import android.app.Application
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.scheduling.MorningSchedule
import com.morningblocker.storage.BlockingPolicy
import com.morningblocker.storage.PolicyRepository
import java.io.File
import java.io.IOException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SessionHistoryCaptureTest {
    @get:Rule val temporary = TemporaryFolder()
    private val file get() = File(temporary.root, "policy.preferences_pb")
    private val policy = BlockingPolicy(
        MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), setOf(DayOfWeek.MONDAY)),
        setOf("com.instagram.android"),
    )

    @Test
    fun inWindowSetupAndDelayedRecoveryJournalEachObservedTransitionOnce() = runBlocking {
        val start = reading("2026-11-02T07:00:00Z")
        val recovery = reading("2026-11-09T07:00:00Z")
        withPolicyStore { store ->
            val repository = PolicyRepository(store)
            assertNotNull(repository.saveConfiguration(policy, start).activeSession)
            repository.activeSessionAt(start)
            val event = HistoryJournal(store).pending(10).single()
            assertEquals(HistoryEventType.SESSION_STARTED, event.type)
            assertEquals(start.instant.toEpochMilli(), event.occurredAtEpochMillis)
        }
        withPolicyStore { store ->
            val repository = PolicyRepository(store)
            repository.activeSessionAt(recovery)
            repository.activeSessionAt(recovery)
            val events = HistoryJournal(store).pending(10)
            assertEquals(3, events.size)
            val ended = events.single { it.type == HistoryEventType.SESSION_COMPLETED }
            assertEquals("2026-11-02", ended.sessionId)
            assertEquals(Instant.parse("2026-11-02T09:00:00Z").toEpochMilli(), ended.occurredAtEpochMillis)
            assertEquals(recovery.instant.toEpochMilli(), ended.observedAtEpochMillis)
            val rolledBack = reading("2026-11-02T08:00:00Z")
            repository.activeSessionAt(rolledBack)
            repository.activeSessionAt(recovery)
            assertEquals(events, HistoryJournal(store).pending(10))
        }
    }

    @Test
    fun permissionObservationsSurviveReopenAndUseObservationTimes() = runBlocking {
        withPolicyStore { store ->
            val journal = HistoryJournal(store)
            journal.observePermission(PermissionObservation.CONNECTED, 100)
            assertTrue(journal.pending(10).isEmpty())
        }
        withPolicyStore { store ->
            val journal = HistoryJournal(store)
            journal.observePermission(PermissionObservation.DISABLED, 500)
            journal.observePermission(PermissionObservation.DISABLED, 510)
            journal.observePermission(PermissionObservation.DISCONNECTED, 600)
        }
        withPolicyStore { store ->
            val journal = HistoryJournal(store)
            journal.observePermission(PermissionObservation.CONNECTED, 700)
            journal.observePermission(PermissionObservation.CONNECTED, 710)
            val events = journal.pending(10)
            assertEquals(
                setOf(HistoryEventType.PERMISSION_DISABLED, HistoryEventType.PERMISSION_INTERRUPTED, HistoryEventType.PERMISSION_RECOVERED),
                events.map { it.type }.toSet(),
            )
            assertEquals(3, events.size)
            assertEquals(setOf(500L, 600L, 700L), events.map { it.observedAtEpochMillis }.toSet())
            assertTrue(events.all { it.occurredAtEpochMillis == it.observedAtEpochMillis && it.sessionId == null })
        }
    }

    @Test
    fun accessibilityHistoryBeforeSetupAllowsFirstScheduleToBeSaved() = runBlocking {
        val whenConfigured = reading("2026-11-02T07:00:00Z")
        withPolicyStore { store ->
            HistoryJournal(store).observePermission(PermissionObservation.DISABLED, 500)
        }
        withPolicyStore { store ->
            val repository = PolicyRepository(store)
            assertNull(repository.load())
            assertNull(repository.configurationAt(whenConfigured).activeSession)
            assertNotNull(repository.saveConfiguration(policy, whenConfigured).activeSession)
            val eventTypes = HistoryJournal(store).pending(10).map { it.type }.toSet()
            assertEquals(setOf(HistoryEventType.PERMISSION_DISABLED, HistoryEventType.SESSION_STARTED), eventTypes)
        }
    }

    @Test
    fun permissionHistoryDoesNotHidePartialScheduleData() = runBlocking {
        withPolicyStore { store ->
            HistoryJournal(store).observePermission(PermissionObservation.DISABLED, 500)
            store.edit { it[stringPreferencesKey("schedule_start")] = "06:00" }
            try {
                PolicyRepository(store).load()
                fail("Expected incomplete schedule data to be rejected")
            } catch (error: CorruptionException) {
                assertEquals("Missing policy schema", error.cause?.message)
            }
        }
    }

    @Test
    fun anUnobservedElapsedWindowHasNoInventedHistory() = runBlocking {
        withPolicyStore { store ->
            val repository = PolicyRepository(store)
            repository.save(policy, reading("2026-11-02T05:00:00Z"))
            assertNull(repository.activeSessionAt(reading("2026-11-02T10:00:00Z")))
            assertTrue(HistoryJournal(store).pending(10).isEmpty())
        }
    }

    @Test
    fun failedInsertAndFailedAcknowledgmentBothRetryAcrossReopen() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val databaseName = "session-delivery-test.db"
        try {
            withPolicyStore { store ->
                val repository = PolicyRepository(store)
                val inWindow = reading("2026-11-02T07:00:00Z")
                repository.save(policy, inWindow)
                val journal = HistoryJournal(store)
                val failing = HistoryDelivery(journal) { throw IOException("Room unavailable") }
                expectIoFailure { failing.drainBatch() }
                assertEquals(1, journal.pending(10).size)
                assertNotNull(repository.activeSessionAt(inWindow))
            }
            withPolicyStore { store ->
                val database = HistoryDatabase.open(context, databaseName)
                try {
                    val failingAck = object : DataStore<Preferences> by store {
                        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                            throw IOException("Acknowledgment unavailable")
                    }
                    val history = database.store()
                    val delivery = HistoryDelivery(HistoryJournal(failingAck), history::append)
                    expectIoFailure { delivery.drainBatch() }
                    assertEquals(listOf(history.recent(10).events.single()), HistoryJournal(store).pending(10))
                } finally {
                    database.close()
                }
            }
            withPolicyStore { store ->
                val database = HistoryDatabase.open(context, databaseName)
                try {
                    val journal = HistoryJournal(store)
                    val history = database.store()
                    assertEquals(1, HistoryDelivery(journal, history::append).drainBatch())
                    assertTrue(journal.pending(10).isEmpty())
                    assertEquals(1, history.recent(10).events.size)
                } finally {
                    database.close()
                }
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    private suspend fun withPolicyStore(test: suspend (DataStore<Preferences>) -> Unit) {
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO)) { file }
        try {
            test(store)
        } finally {
            job.cancelAndJoin()
        }
    }

    private suspend fun expectIoFailure(action: suspend () -> Unit) {
        try {
            action()
            fail("Expected a storage failure")
        } catch (_: IOException) {
            // The caller can retry the unchanged intent.
        }
    }

    private fun reading(instant: String) = ClockReading(Instant.parse(instant), ZoneOffset.UTC)
}
