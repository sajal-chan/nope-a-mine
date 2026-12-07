package com.morningblocker.emergency

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.scheduling.MorningSchedule
import com.morningblocker.storage.BlockingPolicy
import com.morningblocker.storage.PolicyRepository
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

 @RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class TrustedEmergencyCoordinatorTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `inactive status and first setup use real policy and emergency stores`() = runBlocking {
        val job = SupervisorJob()
        try {
            val scope = CoroutineScope(Dispatchers.IO + job)
            val policy = PolicyRepository(PreferenceDataStoreFactory.create(scope = scope) {
                File(temporary.root, "policy.preferences_pb")
            })
            val emergency = PreferenceDataStoreFactory.create(scope = scope) {
                File(temporary.root, "emergency.preferences_pb")
            }
            var wall = ClockReading(Instant.parse("2026-12-07T06:00:00Z"), ZoneOffset.UTC)
            var elapsed = 1000L
            var boot = 7
            val coordinator = TrustedEmergencyCoordinator(policy, emergency, { wall }, { OverrideClock(elapsed, boot) }, Mutex())
            assertNull(coordinator.status())
            assertEquals(EmergencyPhase.INACTIVE, coordinator.phase())
            val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(8, 0), setOf(DayOfWeek.MONDAY))
            coordinator.save(BlockingPolicy(schedule, setOf("com.instagram.android")))
            assertEquals(EmergencyPhase.BLOCKING, coordinator.status()?.phase)
            assertEquals(EmergencyPhase.WAITING, coordinator.request()?.phase)
            elapsed += 60_000
            assertEquals(EmergencyPhase.OVERRIDE_ACTIVE, coordinator.confirm()?.phase)
            val edited = MorningSchedule(LocalTime.of(7, 0), LocalTime.of(9, 0), setOf(DayOfWeek.MONDAY))
            coordinator.save(BlockingPolicy(edited, setOf("com.reddit.frontpage")))
            assertEquals("2026-12-07", coordinator.status()?.sessionId)
            assertTrue(coordinator.status()!!.used)
            boot = 8
            elapsed = 1_000
            assertEquals(EmergencyPhase.BLOCKING, coordinator.status()?.phase)
            assertTrue(coordinator.status()!!.used)
            wall = ClockReading(Instant.parse("2026-12-07T08:00:00Z"), ZoneOffset.UTC)
            val inactive = coordinator.status()
            assertEquals(EmergencyPhase.INACTIVE, inactive?.phase)
            assertTrue(inactive!!.used)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun `policy read crossing morning start captures the newly active session`() = runBlocking {
        val job = SupervisorJob()
        try {
            val scope = CoroutineScope(Dispatchers.IO + job)
            val policy = PolicyRepository(PreferenceDataStoreFactory.create(scope = scope) {
                File(temporary.root, "cross-policy.preferences_pb")
            })
            val emergency = PreferenceDataStoreFactory.create(scope = scope) {
                File(temporary.root, "cross-emergency.preferences_pb")
            }
            val before = ClockReading(Instant.parse("2026-12-07T05:59:59Z"), ZoneOffset.UTC)
            val after = ClockReading(Instant.parse("2026-12-07T06:00:00Z"), ZoneOffset.UTC)
            val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(8, 0), setOf(DayOfWeek.MONDAY))
            policy.save(BlockingPolicy(schedule, setOf("com.instagram.android")), before)
            var reads = 0
            val coordinator = TrustedEmergencyCoordinator(
                policy, emergency, { if (reads++ == 0) before else after }, { OverrideClock(1_000, 7) }, Mutex(),
            )
            assertEquals(EmergencyPhase.BLOCKING, coordinator.phase())
            assertEquals("2026-12-07", coordinator.status()?.sessionId)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun `suspended policy read rechecks end and serializes concurrent save`() = runBlocking {
        val job = SupervisorJob()
        try {
            val scope = CoroutineScope(Dispatchers.IO + job)
            val raw = PreferenceDataStoreFactory.create(scope = scope) {
                File(temporary.root, "delayed-policy.preferences_pb")
            }
            val emergency = PreferenceDataStoreFactory.create(scope = scope) {
                File(temporary.root, "delayed-emergency.preferences_pb")
            }
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var pause = false
            val delayed = object : DataStore<Preferences> {
                override val data = raw.data
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    val result = raw.updateData(transform)
                    if (pause) {
                        pause = false
                        entered.complete(Unit)
                        release.await()
                    }
                    return result
                }
            }
            var wall = ClockReading(Instant.parse("2026-12-07T07:59:59Z"), ZoneOffset.UTC)
            val coordinator = TrustedEmergencyCoordinator(
                PolicyRepository(delayed), emergency, { wall }, { OverrideClock(1_000, 7) }, Mutex(),
            )
            val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(8, 0), setOf(DayOfWeek.MONDAY))
            val original = BlockingPolicy(schedule, setOf("com.instagram.android"))
            coordinator.save(original)
            pause = true
            withTimeout(10_000) {
                val status = async { coordinator.phase() }
                entered.await()
                val save = async { coordinator.save(original) }
                assertFalse(save.isCompleted)
                wall = ClockReading(Instant.parse("2026-12-07T08:00:00Z"), ZoneOffset.UTC)
                release.complete(Unit)
                assertEquals(EmergencyPhase.INACTIVE, status.await())
                save.await()
                Unit
            }
        } finally {
            job.cancelAndJoin()
        }
    }
}
