package com.morningblocker.emergency

import android.app.Application
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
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

    @Test fun `enforcement recovery clears a wait when the window ends during persistence`() = runBlocking {
        val files = Fixture()
        try {
            val barrier = PolicyBarrier(files.emergency)
            val coordinator = files.coordinator(emergencyStore = barrier)
            coordinator.save(files.instagram)
            coordinator.request()
            barrier.pauseNextRead = true
            withTimeout(10_000) {
                val result = async { coordinator.enforcementSnapshot() }
                barrier.entered.await()
                files.moveWall("2026-12-07T08:00:00Z")
                barrier.release.complete(Unit)
                val snapshot = result.await()
                assertNull(snapshot.session)
                assertEquals(EmergencyPhase.INACTIVE, snapshot.emergency?.phase)
            }
            files.moveWall("2026-12-07T06:01:00Z")
            assertEquals(EmergencyPhase.BLOCKING, coordinator.phase())
        } finally { files.close() }
    }

    @Test fun `reopening stores preserves every emergency phase and fixed deadlines`() = runBlocking {
        val files = Fixture()
        try {
            var coordinator = files.coordinator()
            coordinator.save(files.instagram)
            files.reopen()
            coordinator = files.coordinator()
            assertEquals(EmergencyPhase.BLOCKING, coordinator.phase())
            val waiting = requireNotNull(coordinator.request())
            files.reopen()
            coordinator = files.coordinator()
            assertEquals(waiting.readyAtElapsedMillis, coordinator.status()?.readyAtElapsedMillis)
            files.elapsed += 60_000
            files.reopen()
            coordinator = files.coordinator()
            assertEquals(EmergencyPhase.READY_TO_UNLOCK, coordinator.phase())
            val active = requireNotNull(coordinator.confirm())
            files.elapsed += 1_000
            files.reopen()
            coordinator = files.coordinator()
            assertEquals(active.unlockUntilElapsedMillis, coordinator.status()?.unlockUntilElapsedMillis)
            assertTrue(requireNotNull(coordinator.status()).used)
        } finally { files.close() }
    }

    @Test fun `new boot clears pending and active access while retaining completed use until next session`() = runBlocking {
        val files = Fixture()
        try {
            var coordinator = files.coordinator()
            coordinator.save(files.instagram)
            coordinator.request()
            files.boot++
            files.elapsed = 100
            files.reopen()
            coordinator = files.coordinator()
            assertEquals(EmergencyPhase.BLOCKING, coordinator.phase())
            coordinator.request()
            files.elapsed += 60_000
            coordinator.confirm()
            files.boot++
            files.elapsed = 100
            files.reopen()
            coordinator = files.coordinator()
            val recovered = requireNotNull(coordinator.status())
            assertEquals(EmergencyPhase.BLOCKING, recovered.phase)
            assertTrue(recovered.used)
            assertNull(recovered.unlockUntilElapsedMillis)
            files.moveWall("2026-12-08T06:01:00Z")
            assertFalse(requireNotNull(coordinator.status()).used)
        } finally { files.close() }
    }

    @Test fun `zone change exits and reenters frozen window without reviving pending access`() = runBlocking {
        val files = Fixture()
        try {
            val coordinator = files.coordinator()
            coordinator.save(files.instagram)
            coordinator.request()
            files.zone = ZoneOffset.ofHours(3)
            assertEquals(EmergencyPhase.INACTIVE, coordinator.enforcementSnapshot().emergency?.phase)
            files.zone = ZoneOffset.UTC
            assertEquals(EmergencyPhase.BLOCKING, coordinator.enforcementSnapshot().emergency?.phase)
        } finally { files.close() }
    }

    @Test fun `witness survives storage failure and stale witness cannot clear a later session`() = runBlocking {
        val files = Fixture()
        try {
            var fail = false
            val store = object : DataStore<Preferences> {
                override val data = files.emergency.data
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
                    if (fail) throw IOException("unavailable")
                    return files.emergency.updateData(transform)
                }
            }
            val coordinator = files.coordinator(emergencyStore = store)
            coordinator.save(files.instagram)
            coordinator.request()
            val snapshot = coordinator.enforcementSnapshot()
            witnessSessionExit(requireNotNull(snapshot.session), snapshot.version)
            fail = true
            expectFailure<IOException> { coordinator.status() }
            fail = false
            assertEquals(EmergencyPhase.BLOCKING, coordinator.phase())
            val old = coordinator.enforcementSnapshot()
            witnessSessionExit(requireNotNull(old.session), old.version)
            advanceFrozenSessionRevision()
            files.moveWall("2026-12-08T06:01:00Z")
            coordinator.request()
            assertEquals(EmergencyPhase.WAITING, coordinator.phase())
        } finally { files.close() }
    }

    @Test fun `runtime status refreshes readiness after emergency persistence suspends`() = runBlocking {
        val files = Fixture()
        try {
            val barrier = PolicyBarrier(files.emergency)
            val coordinator = files.coordinator(emergencyStore = barrier)
            coordinator.save(files.instagram)
            coordinator.request()
            barrier.pauseNextRead = true
            withTimeout(10_000) {
                val result = async { coordinator.runtime(RuntimeCommand.STATUS) { true to null } }
                barrier.entered.await()
                files.elapsed += 60_000
                barrier.release.complete(Unit)
                val snapshot = result.await()
                assertEquals(EmergencyPhase.READY_TO_UNLOCK, snapshot.phase)
                assertTrue(snapshot.canConfirm)
                assertEquals(0L, snapshot.waitMillis)
            }
        } finally { files.close() }
    }

    @Test fun `runtime status refreshes ended session after emergency persistence suspends`() = runBlocking {
        val files = Fixture()
        try {
            val barrier = PolicyBarrier(files.emergency)
            val coordinator = files.coordinator(emergencyStore = barrier)
            coordinator.save(files.instagram)
            coordinator.request()
            barrier.pauseNextRead = true
            withTimeout(10_000) {
                val result = async { coordinator.runtime(RuntimeCommand.STATUS) { true to null } }
                barrier.entered.await()
                files.moveWall("2026-12-07T08:00:00Z")
                barrier.release.complete(Unit)
                val snapshot = result.await()
                assertEquals(EmergencyPhase.INACTIVE, snapshot.phase)
                assertNull(snapshot.configuration.activeSession)
                assertFalse(snapshot.canRequest)
            }
            files.moveWall("2026-12-07T06:01:00Z")
            assertEquals(EmergencyPhase.BLOCKING, coordinator.phase())
        } finally { files.close() }
    }

    @Test fun `next session honors frozen window after clock rollback and deferred edit`() = runBlocking {
        val files = Fixture()
        try {
            val coordinator = files.coordinator()
            coordinator.save(files.instagram)
            coordinator.save(BlockingPolicy(MorningSchedule(
                LocalTime.of(10, 0), LocalTime.of(11, 0), DayOfWeek.values().toSet(),
            ), setOf("com.instagram.android")))
            files.moveWall("2026-12-07T05:00:00Z")
            val snapshot = coordinator.runtime(RuntimeCommand.STATUS) { true to null }
            assertEquals("2026-12-07T06:00", snapshot.nextSession?.startsAt.toString())
            assertEquals("2026-12-07T08:00", snapshot.nextSession?.endsAt.toString())
        } finally { files.close() }
    }

    @Test fun `invalid transition has a distinct error from internal state failure`() = runBlocking {
        val files = Fixture()
        try {
            val coordinator = files.coordinator()
            val transition = try {
                coordinator.encodedRuntime(RuntimeCommand.REQUEST) { true to null }
                throw AssertionError("Expected a rejected transition")
            } catch (error: IllegalStateException) { error }
            assertEquals("InvalidEmergencyTransitionException", transition.javaClass.simpleName)

            val brokenPolicy = object : DataStore<Preferences> {
                override val data = files.policy.data
                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                    throw IllegalStateException("Storage unavailable")
            }
            val failure = try {
                files.coordinator(brokenPolicy).encodedRuntime(RuntimeCommand.REQUEST) { true to null }
                throw AssertionError("Expected a storage failure")
            } catch (error: IllegalStateException) { error }
            assertEquals(IllegalStateException::class.java, failure.javaClass)
        } finally {
            files.close()
        }
    }

    @Test fun `request reports committed state if enforcement disconnects after commit`() = runBlocking {
        val files = Fixture()
        try {
            val coordinator = files.coordinator()
            coordinator.save(files.instagram)
            var checks = 0
            val result = coordinator.encodedRuntime(RuntimeCommand.REQUEST) {
                checks++
                if (checks <= 2) true to null else false to "Disconnected"
            }
            assertEquals("WAITING", result["phase"])
            assertEquals(false, (result["enforcement"] as Map<*, *>)["available"])
            assertEquals(EmergencyPhase.WAITING, coordinator.phase())
        } finally {
            files.close()
        }
    }

    @Test fun `request rejects when enforcement disappears during policy IO`() = runBlocking {
        val files = Fixture()
        try {
            val barrier = PolicyBarrier(files.policy)
            val coordinator = files.coordinator(barrier)
            coordinator.save(files.instagram)
            var available = true
            barrier.pauseNextRead = true
            withTimeout(10_000) {
                val request = async {
                    expectFailure<IllegalStateException> {
                        coordinator.encodedRuntime(RuntimeCommand.REQUEST) { available to if (available) null else "Disconnected" }
                    }
                }
                barrier.entered.await()
                available = false
                barrier.release.complete(Unit)
                request.await()
            }
            assertEquals(EmergencyPhase.BLOCKING, coordinator.phase())
        } finally {
            files.close()
        }
    }

    @Test fun `runtime snapshots and commands preserve native deadlines and ordering`() = runBlocking {
        val files = Fixture()
        try {
            val coordinator = files.coordinator()
            val unavailable = coordinator.encodedRuntime(RuntimeCommand.STATUS) { false to "Service disconnected" }
            assertEquals("INACTIVE", unavailable["phase"])
            assertEquals(false, (unavailable["enforcement"] as Map<*, *>)["available"])
            expectFailure<IllegalStateException> { coordinator.encodedRuntime(RuntimeCommand.REQUEST) { false to "Service disconnected" } }
            coordinator.save(files.instagram)
            val blocking = coordinator.encodedRuntime(RuntimeCommand.STATUS) { true to null }
            assertEquals("BLOCKING", blocking["phase"])
            assertTrue((blocking["revision"] as String).toBigInteger() > (unavailable["revision"] as String).toBigInteger())
            val waiting = coordinator.encodedRuntime(RuntimeCommand.REQUEST) { true to null }
            assertEquals("WAITING", waiting["phase"])
            assertEquals(60_000.0, (waiting["remaining"] as Map<*, *>)["waitMillis"])
            val duplicate = coordinator.encodedRuntime(RuntimeCommand.REQUEST) { true to null }
            assertEquals(60_000.0, (duplicate["remaining"] as Map<*, *>)["waitMillis"])
            val cancelled = coordinator.encodedRuntime(RuntimeCommand.CANCEL) { true to null }
            assertEquals("BLOCKING", cancelled["phase"])
            assertEquals(false, cancelled["used"])
            assertEquals("WAITING", coordinator.encodedRuntime(RuntimeCommand.REQUEST) { true to null }["phase"])
            expectFailure<IllegalStateException> { coordinator.encodedRuntime(RuntimeCommand.CONFIRM) { true to null } }
            files.elapsed += 60_000
            val ready = coordinator.encodedRuntime(RuntimeCommand.STATUS) { true to null }
            assertEquals("READY_TO_UNLOCK", ready["phase"])
            assertEquals(true, (ready["actions"] as Map<*, *>)["confirm"])
            val active = coordinator.encodedRuntime(RuntimeCommand.CONFIRM) { true to null }
            assertEquals("OVERRIDE_ACTIVE", active["phase"])
            assertEquals(300_000.0, (active["remaining"] as Map<*, *>)["accessMillis"])
            assertEquals(true, active["used"])
            files.elapsed += 1_000
            val duplicateConfirm = coordinator.encodedRuntime(RuntimeCommand.CONFIRM) { true to null }
            assertEquals(299_000.0, (duplicateConfirm["remaining"] as Map<*, *>)["accessMillis"])
            files.elapsed += 298_999
            assertEquals(1.0, (coordinator.encodedRuntime(RuntimeCommand.STATUS) { true to null }["remaining"] as Map<*, *>)["accessMillis"])
            files.elapsed++
            assertEquals("BLOCKING", coordinator.encodedRuntime(RuntimeCommand.STATUS) { true to null }["phase"])
            expectFailure<IllegalStateException> { coordinator.encodedRuntime(RuntimeCommand.REQUEST) { true to null } }
        } finally {
            files.close()
        }
    }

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
                val save = async(start = CoroutineStart.UNDISPATCHED) { coordinator.save(original) }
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

    @Test fun `suspended confirmation cannot grant for yesterday after rollover`() = runBlocking {
        val files = Fixture()
        try {
            val barrier = PolicyBarrier(files.policy)
            val coordinator = files.coordinator(barrier)
            coordinator.save(files.instagram)
            coordinator.request()
            files.elapsed = 61_000
            barrier.pauseNextRead = true
            withTimeout(10_000) {
                val confirmation = async {
                    expectFailure<IllegalStateException> { coordinator.confirm() }
                }
                barrier.entered.await()
                files.moveWall("2026-12-08T06:01:00Z")
                barrier.release.complete(Unit)
                confirmation.await()
            }
            val current = requireNotNull(coordinator.status())
            assertEquals("2026-12-08", current.sessionId)
            assertEquals(EmergencyPhase.BLOCKING, current.phase)
            assertFalse(current.used)
        } finally {
            files.close()
        }
    }

    @Test fun `reopening both stores and clock reentry retain consumed access`() = runBlocking {
        val files = Fixture()
        try {
            val first = files.coordinator()
            first.save(files.instagram)
            first.request()
            files.elapsed = 61_000
            assertEquals(EmergencyPhase.OVERRIDE_ACTIVE, first.confirm()?.phase)
            files.moveWall("2026-12-07T08:00:00Z")
            assertEquals(EmergencyPhase.INACTIVE, first.phase())

            files.reopen()
            files.moveWall("2026-12-06T06:01:00Z")
            val reopened = files.coordinator()
            val recovered = requireNotNull(reopened.status())
            assertEquals("2026-12-07", recovered.sessionId)
            assertEquals(EmergencyPhase.BLOCKING, recovered.phase)
            assertTrue(recovered.used)
            expectFailure<IllegalStateException> { reopened.request() }
        } finally {
            files.close()
        }
    }

    @Test fun `cancelled confirmation during policy IO releases the lock and keeps the wait`() = runBlocking {
        val files = Fixture()
        try {
            val barrier = PolicyBarrier(files.policy)
            val coordinator = files.coordinator(barrier)
            coordinator.save(files.instagram)
            val waiting = requireNotNull(coordinator.request())
            files.elapsed = 61_000
            barrier.pauseNextRead = true
            withTimeout(10_000) {
                val confirmation = async { coordinator.confirm() }
                barrier.entered.await()
                confirmation.cancelAndJoin()

                val recovered = requireNotNull(coordinator.status())
                assertEquals(EmergencyPhase.READY_TO_UNLOCK, recovered.phase)
                assertEquals(waiting.readyAtElapsedMillis, recovered.readyAtElapsedMillis)
                assertFalse(recovered.used)
                assertEquals(EmergencyPhase.BLOCKING, coordinator.cancel()?.phase)
                assertEquals(EmergencyPhase.WAITING, coordinator.request()?.phase)
            }
        } finally {
            files.close()
        }
    }

    @Test fun `policy corruption and write failure leave emergency state intact`() = runBlocking {
        val files = Fixture()
        try {
            val coordinator = files.coordinator()
            coordinator.save(files.instagram)
            coordinator.request()
            files.elapsed = 61_000
            val emergencyBefore = files.emergency.data.first().asMap()
            val versionKey = intPreferencesKey("session_identity_version")
            files.policy.edit { it.remove(versionKey) }

            expectFailure<CorruptionException> { coordinator.confirm() }
            assertEquals(emergencyBefore, files.emergency.data.first().asMap())
            files.policy.edit { it[versionKey] = 1 }

            val unavailablePolicy = object : DataStore<Preferences> {
                override val data = files.policy.data

                override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                    files.policy.updateData { current ->
                        transform(current)
                        throw IOException("Policy write failed")
                    }
            }
            expectFailure<IOException> { files.coordinator(unavailablePolicy).confirm() }
            assertEquals(emergencyBefore, files.emergency.data.first().asMap())
            assertEquals(EmergencyPhase.OVERRIDE_ACTIVE, coordinator.confirm()?.phase)
        } finally {
            files.close()
        }
    }

    private class PolicyBarrier(private val store: DataStore<Preferences>) : DataStore<Preferences> {
        override val data = store.data
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var pauseNextRead = false

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val updated = store.updateData(transform)
            if (pauseNextRead) {
                pauseNextRead = false
                entered.complete(Unit)
                release.await()
            }
            return updated
        }
    }

    @Test fun `old overlay request cannot restart a cancelled newer request`() = runBlocking {
        val files = Fixture()
        try {
            val coordinator = files.coordinator()
            coordinator.save(files.instagram)
            val observed = coordinator.enforcementSnapshot()
            coordinator.request()
            coordinator.cancel()
            try {
                coordinator.overlayRuntime(RuntimeCommand.REQUEST, observed.emergency!!, observed.version, { true }) { true to null }
                fail("A stale request must not restart the wait")
            } catch (_: InvalidEmergencyTransitionException) { }
            assertEquals(EmergencyPhase.BLOCKING, coordinator.phase())
        } finally { files.close() }
    }

    private inner class Fixture {
        private var job = SupervisorJob()
        private val lock = Mutex()
        var policy = open("policy")
            private set
        var emergency = open("emergency")
            private set
        private var wall = reading("2026-12-07T06:01:00Z")
        var elapsed = 1_000L
        var boot = 7
        var zone = ZoneOffset.UTC
        val instagram = BlockingPolicy(
            MorningSchedule(LocalTime.of(6, 0), LocalTime.of(8, 0), DayOfWeek.values().toSet()),
            setOf("com.instagram.android"),
        )

        fun coordinator(policyStore: DataStore<Preferences> = policy, emergencyStore: DataStore<Preferences> = emergency) = TrustedEmergencyCoordinator(
            PolicyRepository(policyStore), emergencyStore, { wall.copy(zone = zone) }, { OverrideClock(elapsed, boot) }, lock,
        )

        fun moveWall(instant: String) {
            wall = reading(instant)
        }

        suspend fun reopen() {
            close()
            job = SupervisorJob()
            policy = open("policy")
            emergency = open("emergency")
        }

        suspend fun close() = job.cancelAndJoin()

        private fun open(name: String) =
            PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) {
                File(temporary.root, "$name.preferences_pb")
            }

        private fun reading(instant: String) = ClockReading(Instant.parse(instant), ZoneOffset.UTC)
    }

    private suspend fun TrustedEmergencyCoordinator.encodedRuntime(
        command: RuntimeCommand,
        availability: () -> Pair<Boolean, String?>,
    ): Map<String, Any?> = com.morningblocker.blocking.RuntimeSnapshotCodec.encode(runtime(command, availability))

    private suspend inline fun <reified T : Throwable> expectFailure(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected ${T::class.simpleName}")
        } catch (error: Throwable) {
            if (error !is T) throw error
        }
    }
}
