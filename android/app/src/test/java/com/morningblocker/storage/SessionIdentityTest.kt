package com.morningblocker.storage

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.*
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import com.morningblocker.scheduling.MorningSchedule
import com.morningblocker.scheduling.RestrictionSession
import com.morningblocker.scheduling.ClockReading
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.ZoneId
import java.time.Instant
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class SessionIdentityTest {
    @get:Rule val temporary = TemporaryFolder()
    private val jobs = mutableListOf<Job>()
    private fun open(file: File): Pair<PolicyRepository, Job> {
        val job = SupervisorJob().also(jobs::add)
        return PolicyRepository(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + job), produceFile = { file },
        )) to job
    }
    @After fun close() = runBlocking { jobs.forEach { it.cancelAndJoin() } }
    private fun at(value: String) = LocalDateTime.parse(value)
    private fun reading(value: String) = ClockReading(at(value).toInstant(ZoneOffset.UTC), ZoneOffset.UTC)
    private fun RestrictionSession.identity(): String {
        return identity
    }
    private fun policy(packageName: String) = BlockingPolicy(
        MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet()), setOf(packageName),
    )

    @Test fun `captured identity survives edits reopen and rollback but rotates on later capture`() = runBlocking<Unit> {
        val file = File(temporary.root, "identity.preferences_pb")
        val (first, job) = open(file)
        assertNull(first.activeSessionAt(at("2026-11-02T07:00")))
        first.save(policy("com.instagram.android"), at("2026-11-02T05:00"))
        val captured = first.activeSessionAt(at("2026-11-02T07:00"))!!.identity()
        first.save(policy("com.reddit.frontpage"), at("2026-11-02T07:00"))
        assertEquals(captured, first.activeSessionAt(at("2026-11-02T07:30"))!!.identity())
        job.cancelAndJoin()
        val (reopened) = open(file)
        assertEquals(captured, reopened.activeSessionAt(at("2026-11-01T07:00"))!!.identity())
        assertEquals(captured, reopened.activeSessionAt(at("2026-11-02T07:00"))!!.identity())
        assertNotEquals(captured, reopened.activeSessionAt(at("2026-11-03T07:00"))!!.identity())
    }

    @Test fun `legacy captured session migrates identity without changing frozen or pending policy`() = runBlocking<Unit> {
        val file = File(temporary.root, "legacy.preferences_pb")
        val job = SupervisorJob().also(jobs::add)
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job), produceFile = { file })
        store.edit {
            it[intPreferencesKey("policy_schema")] = 1
            it[stringPreferencesKey("schedule_start")] = "07:00"
            it[stringPreferencesKey("schedule_end")] = "10:00"
            it[stringSetPreferencesKey("schedule_days")] = DayOfWeek.values().map { day -> day.name }.toSet()
            it[stringSetPreferencesKey("blocked_packages")] = setOf("com.reddit.frontpage")
            it[stringPreferencesKey("policy_effective_from")] = "2026-11-03"
            it[stringPreferencesKey("session_date")] = "2026-11-02"
            it[stringPreferencesKey("session_schedule_start")] = "06:00"
            it[stringPreferencesKey("session_schedule_end")] = "09:00"
            it[stringSetPreferencesKey("session_schedule_days")] = DayOfWeek.values().map { day -> day.name }.toSet()
            it[stringSetPreferencesKey("session_blocked_packages")] = setOf("com.instagram.android")
        }
        val repository = PolicyRepository(store)
        val view = repository.configurationAt(reading("2026-11-02T07:30"))
        assertEquals("2026-11-02", view.activeSession!!.identity())
        assertEquals(setOf("com.instagram.android"), view.activeSession!!.policy.blockedPackages)
        assertEquals(setOf("com.reddit.frontpage"), view.policy!!.blockedPackages)
        assertEquals(LocalDate.parse("2026-11-03"), view.effectiveFrom)
        job.cancelAndJoin()
        assertEquals("2026-11-02", open(file).first.activeSessionAt(at("2026-11-01T07:00"))!!.identity())
    }

    @Test fun `partial and future identity metadata fail without overwriting policy`() = runBlocking<Unit> {
        for (future in listOf(false, true)) {
            val file = File(temporary.root, "bad-$future.preferences_pb")
            val job = SupervisorJob().also(jobs::add)
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job), produceFile = { file })
            val repository = PolicyRepository(store)
            repository.save(policy("com.instagram.android"), at("2026-11-02T07:00"))
            store.edit {
                it[intPreferencesKey("session_identity_version")] = if (future) 99 else 1
                if (future) it[stringPreferencesKey("session_identity")] = "2026-11-02"
                else it.remove(stringPreferencesKey("session_identity"))
            }
            val before = store.data.first().asMap()
            try {
                repository.configurationAt(reading("2026-11-02T07:00"))
                fail("Invalid identity metadata must fail")
            } catch (expected: IOException) {
                if (!future) assertTrue(expected is CorruptionException)
            }
            assertEquals(before, store.data.first().asMap())
        }
    }

    @Test fun `concurrent capture and save share one frozen identity`() = runBlocking<Unit> {
        val repository = open(File(temporary.root, "race.preferences_pb")).first
        repository.save(policy("com.instagram.android"), at("2026-11-02T05:00"))
        val captured = async { repository.activeSessionAt(at("2026-11-02T07:00"))!! }
        val save = async { repository.save(policy("com.reddit.frontpage"), at("2026-11-02T07:00")) }
        val session = captured.await()
        save.await()
        assertEquals(session.identity(), repository.activeSessionAt(at("2026-11-02T07:30"))!!.identity())
        assertEquals(setOf("com.instagram.android"), session.policy.blockedPackages)
    }

    @Test fun `invalid identity metadata never replaces the saved snapshot`() = runBlocking<Unit> {
        for (variant in listOf("missing-version", "blank", "mismatch", "wrong-type")) {
            val file = File(temporary.root, "$variant.preferences_pb")
            val job = SupervisorJob().also(jobs::add)
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job), produceFile = { file })
            val repository = PolicyRepository(store)
            repository.save(policy("com.instagram.android"), at("2026-11-02T07:00"))
            store.edit {
                when (variant) {
                    "missing-version" -> it.remove(intPreferencesKey("session_identity_version"))
                    "blank" -> it[stringPreferencesKey("session_identity")] = ""
                    "mismatch" -> it[stringPreferencesKey("session_identity")] = "2026-11-01"
                    "wrong-type" -> {
                        it.remove(intPreferencesKey("session_identity_version"))
                        it[stringPreferencesKey("session_identity_version")] = "1"
                    }
                }
            }
            val before = store.data.first().asMap()
            try { repository.configurationAt(reading("2026-11-02T07:00")); fail("Expected corruption for $variant") }
            catch (expected: CorruptionException) { }
            assertEquals(before, store.data.first().asMap())
        }
    }

    @Test fun `zone change to previous date retains captured identity`() = runBlocking<Unit> {
        val repository = open(File(temporary.root, "zone.preferences_pb")).first
        val instant = Instant.parse("2026-11-02T08:00:00Z")
        repository.save(policy("com.instagram.android"), ClockReading(instant, ZoneOffset.UTC))
        val captured = repository.activeSessionAt(ClockReading(instant, ZoneOffset.UTC))!!
        val rollback = ClockReading(Instant.parse("2026-11-02T07:00:00Z"), ZoneId.of("Pacific/Honolulu"))
        // Hawaii's prior local day at 07:00 is reached at 17:00 UTC on that day.
        val previousDay = rollback.copy(instant = Instant.parse("2026-11-01T17:00:00Z"))
        assertEquals(captured.identity(), repository.activeSessionAt(previousDay)!!.identity())
    }

    @Test fun `interrupted identity migration leaves legacy data unchanged`() = runBlocking<Unit> {
        val file = File(temporary.root, "interrupted.preferences_pb")
        val job = SupervisorJob().also(jobs::add)
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job), produceFile = { file })
        val repository = PolicyRepository(store)
        repository.save(policy("com.instagram.android"), at("2026-11-02T07:00"))
        store.edit { it.remove(intPreferencesKey("session_identity_version")); it.remove(stringPreferencesKey("session_identity")) }
        val before = store.data.first().asMap()
        val interrupted = object : DataStore<Preferences> {
            override val data = store.data
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                store.updateData { current -> transform(current); throw IOException("Interrupted migration") }
        }
        try { PolicyRepository(interrupted).configurationAt(reading("2026-11-02T07:00")); fail("Expected interruption") }
        catch (expected: IOException) { assertEquals("Interrupted migration", expected.message) }
        assertEquals(before, store.data.first().asMap())
        assertEquals("2026-11-02", repository.activeSessionAt(at("2026-11-02T07:00"))!!.identity())
    }
}
