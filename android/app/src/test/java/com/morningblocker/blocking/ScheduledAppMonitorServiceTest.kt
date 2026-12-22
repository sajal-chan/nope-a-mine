package com.morningblocker.blocking

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.morningblocker.emergency.AndroidOverrideClock
import com.morningblocker.emergency.EmergencyPhase
import com.morningblocker.emergency.OverrideClock
import com.morningblocker.emergency.TrustedEmergencyCoordinator
import com.morningblocker.emergency.advanceFrozenSessionRevision
import com.morningblocker.history.HistoryEvent
import com.morningblocker.history.HistoryEventType
import com.morningblocker.history.PermissionObservation
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.scheduling.MorningSchedule
import com.morningblocker.scheduling.RestrictionSession
import com.morningblocker.scheduling.ScheduleRules
import com.morningblocker.storage.BlockingPolicy
import com.morningblocker.storage.PolicyRepository
import java.io.File
import java.io.IOException
import java.time.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class ScheduledAppMonitorServiceTest {
    @get:Rule val temporary = TemporaryFolder()

    class Service : AppMonitorService() {
        lateinit var storeDirectory: File
        private val storeJob = SupervisorJob()
        private val storeScope = CoroutineScope(Dispatchers.IO + storeJob)
        val repository by lazy {
            val store = PreferenceDataStoreFactory.create(scope = storeScope) {
                File(storeDirectory, "policy.preferences_pb")
            }
            PolicyRepository(store, ::advanceFrozenSessionRevision)
        }
        private val emergencyStore by lazy {
            PreferenceDataStoreFactory.create(scope = storeScope) { File(storeDirectory, "emergency.preferences_pb") }
        }

        override fun createEmergencyCoordinator() = coordinator()

        fun coordinator(clock: () -> OverrideClock = AndroidOverrideClock(this)::read) =
            TrustedEmergencyCoordinator(repository, emergencyStore, ::readClock, clock)

        suspend fun closeTestStores() = storeJob.cancelAndJoin()

        var foreground: String? = "com.instagram.android"
        @Volatile var now = reading("2026-11-02T07:00")
        var configured = true
        var selected = setOf("com.instagram.android")
        var shows = 0
        var hides = 0
        var reads = 0
        var evaluations = 0
        @Volatile var completed = 0
        @Volatile var policyOnMain = true
        @Volatile var lastDecision: RestrictionDecision? = null
        @Volatile var evaluationFailure: Exception? = null
        var cancelled = 0
        var failRead = false
        var churn = false
        var clockFails = false
        var policyFailure: Exception? = null
        var presentationSucceeds = true
        var useRealPolicy = false
        var grant: EmergencyGrant? = null
        var hold: CompletableDeferred<Unit>? = null
        var ignoreCancellation = false
        var displayed: RestrictionDecision.Blocked? = null
        var useRealSurface = false
        var realSurface: BlockController? = null
        internal val historyAttempts = mutableListOf<HistoryEvent>()
        internal val permissionObservations = mutableListOf<PermissionObservation>()

        internal override fun recordPermissionObservation(observation: PermissionObservation) {
            permissionObservations.add(observation)
        }

        var failHistory = false
        var testWindow: AccessibilityWindowInfo? = null

        override fun getWindows(): List<AccessibilityWindowInfo> = listOfNotNull(testWindow)

        internal override fun recordHistoryAttempt(event: HistoryEvent) {
            if (failHistory) throw IllegalStateException("History unavailable")
            historyAttempts.add(event)
        }

        override fun readClock(): ClockReading {
            if (clockFails) throw IllegalStateException("Clock unavailable")
            return now
        }
        override fun policyDispatcher(): CoroutineDispatcher = if (useRealPolicy) super.policyDispatcher() else Dispatchers.Unconfined
        override fun readForeground(): ForegroundObservation {
            reads++
            if (failRead) throw IllegalStateException("Window snapshot temporarily unavailable")
            if (testWindow != null) return super.readForeground()
            // Finite churn keeps a broken zero-delay implementation from hanging the test.
            val observed = if (churn && reads <= 40) {
                if (reads % 2 == 1) "com.instagram.android" else "com.google.android.youtube"
            } else foreground
            return ForegroundObservation(observed, isApplicationWindow = true)
        }
        override suspend fun evaluateRestriction(packageName: String?): RestrictionDecision {
            policyOnMain = Looper.myLooper() == Looper.getMainLooper()
            evaluations++
            try {
                val decision = if (useRealPolicy) super.evaluateRestriction(packageName) else fixtureDecision(packageName)
                val wait = hold
                if (ignoreCancellation) withContext(NonCancellable) { wait?.await() } else wait?.await()
                policyFailure?.let { throw it }
                lastDecision = decision
                return decision
            } catch (error: CancellationException) {
                cancelled++
                throw error
            } catch (error: Exception) {
                evaluationFailure = error
                throw error
            } finally { completed++ }
        }
        private fun fixtureDecision(packageName: String?): RestrictionDecision {
            val local = readClock().instant.atZone(now.zone).toLocalDateTime()
            val policy = BlockingPolicy(MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet()), selected)
            if (!configured || selected.isEmpty() || ScheduleRules.activeSession(policy.schedule, local) == null) return RestrictionDecision.Inactive
            val session = RestrictionSession(local.toLocalDate(), policy)
            return when {
                packageName.isNullOrBlank() -> RestrictionDecision.UnknownForeground(session)
                grant != null && packageName in selected -> RestrictionDecision.Allowed(session, grant)
                packageName in selected && packageName != "com.android.settings" && packageName != "com.morningblocker" -> RestrictionDecision.Blocked(packageName, session)
                else -> RestrictionDecision.Allowed(session)
            }
        }
        override fun createSurface(): BlockingSurface {
            if (useRealSurface) return super.createSurface().also { realSurface = it as BlockController }
            return object : BlockingSurface {
                override fun show(block: RestrictionDecision.Blocked): Boolean {
                    check(Looper.myLooper() == Looper.getMainLooper()) { "Overlay must be presented on main" }
                    displayed = block
                    shows++
                    return presentationSucceeds
                }
                override fun hide() { hides++ }
            }
        }
    }

    @Test fun `native lifecycle and settings distinguish disconnect disable and reconnect`() {
        val service = Robolectric.buildService(Service::class.java).create().get()
        val resolver = service.contentResolver
        val component = ComponentName(service, AppMonitorService::class.java).flattenToString()
        Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, component)
        service.onServiceConnected()
        service.onServiceConnected()
        service.onUnbind(Intent())
        service.onServiceConnected()
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        service.onUnbind(Intent())
        service.onDestroy()

        assertEquals(
            listOf(PermissionObservation.CONNECTED, PermissionObservation.CONNECTED, PermissionObservation.DISCONNECTED,
                PermissionObservation.CONNECTED, PermissionObservation.DISABLED),
            service.permissionObservations,
        )
        assertEquals(PermissionObservation.DISABLED, observedAccessibility(service))
        assertFalse(EnforcementStatus.connected)
    }

    @Test fun `service uses selected YouTube rather than a hardcoded Instagram gate`() = withService { service ->
        service.selected = setOf("com.google.android.youtube")
        service.onServiceConnected()
        assertFalse(EnforcementStatus.blocking)
        service.foreground = "com.google.android.youtube"
        event(service)
        assertTrue(EnforcementStatus.blocking)
        assertEquals("com.google.android.youtube", service.displayed!!.packageName)
    }

    @Test fun `unconfigured service does not block Instagram`() = withService { service ->
        service.configured = false
        service.onServiceConnected()
        assertFalse(EnforcementStatus.blocking)
        assertEquals(0, service.shows)
    }

    @Test fun `schedule starts while selected app remains foreground without any event or React context`() = withService { service ->
        service.now = reading("2026-11-02T05:59:59")
        service.onServiceConnected()
        assertFalse(EnforcementStatus.blocking)
        service.now = reading("2026-11-02T06:00")
        advance(1_000)
        assertTrue(EnforcementStatus.blocking)
        assertEquals(LocalDateTime.parse("2026-11-02T09:00"), service.displayed!!.session.window.endsAt)
    }

    @Test fun `exact end releases an already foreground app without any event`() = withService { service ->
        service.now = reading("2026-11-02T08:59:59")
        service.onServiceConnected()
        assertTrue(EnforcementStatus.blocking)
        service.now = reading("2026-11-02T09:00")
        advance(250)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(1, service.hides)
    }

    @Test fun `clock exit and reentry reevaluate without new window events`() = withService { service ->
        service.onServiceConnected()
        service.now = reading("2026-11-02T10:00")
        advance(1_000)
        assertFalse(EnforcementStatus.blocking)
        service.now = reading("2026-11-02T08:00")
        advance(1_000)
        assertTrue(EnforcementStatus.blocking)
    }

    @Test fun `timezone changes use fresh local hours`() = withService { service ->
        service.onServiceConnected()
        val original = service.now
        service.now = original.copy(zone = ZoneId.of("UTC"))
        advance(1_000)
        assertFalse(EnforcementStatus.blocking)
        service.now = original
        advance(1_000)
        assertTrue(EnforcementStatus.blocking)
    }

    @Test fun `unknown snapshots preserve an active block but not beyond the session end`() = withService { service ->
        service.onServiceConnected()
        service.foreground = null
        advance(250)
        assertTrue(EnforcementStatus.blocking)
        service.now = reading("2026-11-02T09:00")
        advance(1_000)
        assertFalse(EnforcementStatus.blocking)
    }

    @Test fun `foreground read exceptions cannot keep an overlay beyond its known end`() = withService { service ->
        service.onServiceConnected()
        service.failRead = true
        service.now = reading("2026-11-02T09:00")
        advance(1_000)
        assertFalse(EnforcementStatus.blocking)
        assertNotNull(EnforcementStatus.error)
    }

    @Test fun `late snapshot recovers without another accessibility event`() = withService { service ->
        service.foreground = null
        service.onServiceConnected()
        advance(100)
        assertEquals(0, service.shows)
        service.foreground = "com.instagram.android"
        advance(250)
        assertEquals(1, service.shows)
        assertTrue(EnforcementStatus.blocking)
    }

    @Test fun `transient presentation failure retries without another event`() = withService { service ->
        service.presentationSucceeds = false
        service.onServiceConnected()
        advance(100)
        assertFalse(EnforcementStatus.blocking)
        service.presentationSucceeds = true
        advance(250)
        assertTrue(EnforcementStatus.blocking)
    }

    @Test fun `foreground failure recovers and clears only its own error`() = withService { service ->
        service.failRead = true
        service.onServiceConnected()
        advance(100)
        assertNotNull(EnforcementStatus.error)
        service.failRead = false
        advance(250)
        assertTrue(EnforcementStatus.blocking)
        assertNull(EnforcementStatus.error)
        EnforcementStatus.error = "Home action unavailable"
        advance(250)
        assertEquals("Home action unavailable", EnforcementStatus.error)
    }

    @Test fun `storage failure reports unavailable and recovers without another event`() = withService { service ->
        service.policyFailure = IOException("Store unavailable")
        service.onServiceConnected()
        assertFalse(EnforcementStatus.blocking)
        assertTrue(EnforcementStatus.error.orEmpty().contains("policy", ignoreCase = true))
        service.policyFailure = null
        advance(1_000)
        assertTrue(EnforcementStatus.blocking)
        assertNull(EnforcementStatus.error)
    }

    @Test fun `clock failure is reported and a stale overlay is released`() = withService { service ->
        service.onServiceConnected()
        service.clockFails = true
        advance(1_000)
        assertFalse(EnforcementStatus.blocking)
        assertNotNull(EnforcementStatus.error)
        service.clockFails = false
        advance(1_000)
        assertTrue(EnforcementStatus.blocking)
    }

    @Test fun `idle and unresolved monitoring retain a bounded cadence for schedule changes`() = withService { service ->
        service.foreground = null
        service.onServiceConnected()
        advance(10_000)
        val reads = service.reads
        assertTrue(reads in 10..60)
        advance(2_000)
        assertTrue(service.reads > reads)
        assertTrue(service.reads - reads <= 8)
    }

    @Test fun `navigation removes block without an event while schedule monitoring continues`() = withService { service ->
        service.onServiceConnected()
        service.foreground = "com.android.settings"
        advance(250)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(1, service.hides)
        val reads = service.reads
        advance(2_000)
        assertTrue(service.reads > reads)
    }

    @Test fun `slow policy work does not overlap or block accessibility callbacks`() = withService { service ->
        val wait = CompletableDeferred<Unit>()
        service.hold = wait
        service.onServiceConnected()
        repeat(20) { event(service) }
        advance(1_000)
        assertEquals(1, service.evaluations)
        assertFalse(EnforcementStatus.blocking)
        service.hold = null
        wait.complete(Unit)
        advance(0)
        assertTrue(EnforcementStatus.blocking)
    }

    @Test fun `navigation during a slow read discards the obsolete block even without an event`() = withService { service ->
        val wait = CompletableDeferred<Unit>()
        service.hold = wait
        service.onServiceConnected()
        service.foreground = "com.android.settings"
        service.hold = null
        wait.complete(Unit)
        advance(1_000)
        assertEquals(0, service.shows)
        assertFalse(EnforcementStatus.blocking)
    }

    @Test fun `an obsolete policy response cannot show a block after its end`() = withService { service ->
        val wait = CompletableDeferred<Unit>()
        service.hold = wait
        service.onServiceConnected()
        service.now = reading("2026-11-02T09:00")
        service.hold = null
        wait.complete(Unit)
        advance(1_000)
        assertEquals(0, service.shows)
        assertFalse(EnforcementStatus.blocking)
    }

    @Test fun `visible block expires even while a subsequent policy read is suspended`() = withService { service ->
        service.onServiceConnected()
        service.hold = CompletableDeferred()
        event(service)
        service.now = reading("2026-11-02T09:00")
        advance(250)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(1, service.hides)
    }

    @Test fun `grant expiration restores the block at its deadline while storage is suspended`() = withService { service ->
        service.onServiceConnected()
        service.grant = grantFor(1_200)
        event(service)
        assertFalse(EnforcementStatus.blocking)

        service.hold = CompletableDeferred()
        val completed = service.completed
        advance(1_199)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(completed, service.completed)
        advance(1)
        assertTrue(EnforcementStatus.blocking)
        assertEquals("com.instagram.android", service.displayed?.packageName)
        assertEquals(completed, service.completed)
    }

    @Test fun `a grant that expires during evaluation cannot dismiss an existing block`() = withService { service ->
        service.onServiceConnected()
        service.grant = grantFor(100)
        val result = CompletableDeferred<Unit>()
        service.hold = result
        event(service)

        advance(100)
        service.hold = null
        result.complete(Unit)
        advance(0)
        assertTrue(EnforcementStatus.blocking)
        assertEquals(0, service.hides)
    }

    @Test fun `an old boot grant cannot dismiss the current overlay`() = withService { service ->
        service.onServiceConnected()
        service.grant = grantFor(1_000)
        val result = CompletableDeferred<Unit>()
        service.hold = result
        event(service)

        Settings.Global.putInt(service.contentResolver, Settings.Global.BOOT_COUNT, BOOT_COUNT + 1)
        service.hold = null
        result.complete(Unit)
        advance(0)
        assertTrue(EnforcementStatus.blocking)
        assertEquals(0, service.hides)
    }

    @Test fun `a command during evaluation invalidates a queued block`() = withService { service ->
        val result = CompletableDeferred<Unit>()
        service.hold = result
        service.onServiceConnected()

        var elapsed = 1_000L
        val coordinator = service.coordinator { OverrideClock(elapsed, BOOT_COUNT) }
        val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet())
        runBlocking {
            coordinator.save(BlockingPolicy(schedule, service.selected))
            coordinator.request()
            elapsed += 60_000
            coordinator.confirm()
        }
        service.grant = grantFor(1_000)
        service.hold = null
        result.complete(Unit)
        advance(0)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(0, service.shows)
    }

    @Test fun `a captured rollover invalidates a queued grant even after wall clock rollback`() = withService { service ->
        val coordinator = service.coordinator()
        val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet())
        runBlocking { coordinator.save(BlockingPolicy(schedule, service.selected)) }
        service.onServiceConnected()
        val result = CompletableDeferred<Unit>()
        service.grant = grantFor(1_000)
        service.hold = result
        event(service)

        service.now = reading("2026-11-03T07:00")
        val current = runBlocking { coordinator.configuration() }
        assertEquals("2026-11-03", current.activeSession?.identity)
        service.now = reading("2026-11-02T07:00")
        service.hold = null
        result.complete(Unit)
        advance(0)
        assertTrue(EnforcementStatus.blocking)
        assertEquals(0, service.hides)
    }

    @Test fun `grant expiration during navigation leaves Settings reachable`() = withService { service ->
        service.grant = grantFor(100)
        service.onServiceConnected()
        service.hold = CompletableDeferred()
        service.foreground = "com.android.settings"

        advance(100)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(0, service.shows)
    }

    @Test fun `a storage failure suspends remembered permission while keeping Settings reachable`() = withService { service ->
        service.grant = grantFor(10_000)
        service.onServiceConnected()
        assertFalse(EnforcementStatus.blocking)

        service.policyFailure = IOException("Store unavailable")
        event(service)
        assertTrue(EnforcementStatus.blocking)
        assertNotNull(EnforcementStatus.error)

        service.foreground = "com.android.settings"
        event(service)
        assertFalse(EnforcementStatus.blocking)
    }

    @Test fun `unavailable wall clock at grant expiry keeps callbacks bounded while storage waits`() = withService { service ->
        service.grant = grantFor(100)
        service.onServiceConnected()
        service.hold = CompletableDeferred()
        event(service)
        service.clockFails = true

        val reads = service.reads
        advance(1_000)
        assertTrue("Repeated foreground reads: ${service.reads - reads}", service.reads - reads <= 8)
        assertTrue(EnforcementStatus.error.orEmpty().contains("clock", ignoreCase = true))

        service.clockFails = false
        advance(1_000)
        assertTrue(EnforcementStatus.blocking)
    }

    @Test fun `settings stays usable even while policy work is suspended`() = withService { service ->
        service.onServiceConnected()
        service.hold = CompletableDeferred()
        event(service)
        service.foreground = "com.android.settings"
        event(service)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(1, service.hides)
    }

    @Test fun `unrelated apps are uncovered immediately while policy work is suspended`() = withService { service ->
        service.onServiceConnected()
        service.hold = CompletableDeferred()
        event(service)
        service.foreground = "org.example.maps"
        event(service)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(1, service.hides)
    }

    @Test fun `unstable foreground snapshots use backoff rather than a busy retry loop`() = withService { service ->
        service.churn = true
        service.onServiceConnected()
        advance(1_000)
        assertTrue("Foreground churn must not cause an immediate retry loop: ${service.reads} reads", service.reads <= 16)
        assertEquals(0, service.shows)
    }

    @Test fun `unbinding cancels policy work and all periodic callbacks`() = withService { service ->
        val wait = CompletableDeferred<Unit>()
        service.hold = wait
        service.onServiceConnected()
        service.onUnbind(Intent())
        val reads = service.reads
        wait.complete(Unit)
        advance(10_000)
        assertEquals(1, service.cancelled)
        assertEquals(reads, service.reads)
        assertEquals(0, service.shows)
        assertFalse(EnforcementStatus.connected)
    }

    @Test fun `noncooperative old results cannot affect a new service connection`() = withService { service ->
        val wait = CompletableDeferred<Unit>()
        service.hold = wait
        service.ignoreCancellation = true
        service.onServiceConnected()
        service.configured = false
        service.hold = null
        service.ignoreCancellation = false
        service.onServiceConnected()
        wait.complete(Unit)
        advance(1_000)
        assertEquals(0, service.shows)
        assertTrue(EnforcementStatus.connected)
        assertFalse(EnforcementStatus.blocking)
        assertNull(EnforcementStatus.error)
    }

    @Test fun `interrupting feedback does not disable scheduled enforcement`() = withService { service ->
        service.onServiceConnected()
        service.onInterrupt()
        assertTrue(EnforcementStatus.connected)
        assertTrue(EnforcementStatus.blocking)
        assertEquals(0, service.hides)
    }

    @Test fun `window events update selected app metadata without duplicate overlays`() = withService { service ->
        service.selected = setOf("com.instagram.android", "com.google.android.youtube")
        service.onServiceConnected()
        repeat(3) { event(service) }
        assertEquals(1, service.shows)
        service.foreground = "com.google.android.youtube"
        event(service)
        assertEquals("com.google.android.youtube", service.displayed!!.packageName)
        assertEquals(0, service.hides)
        service.onUnbind(Intent())
        assertFalse(EnforcementStatus.connected)
        assertFalse(EnforcementStatus.blocking)
        assertEquals(1, service.hides)
    }

    @Test fun `production evaluator reads persisted frozen policy and pending edits`() = withService { service ->
        service.useRealPolicy = true
        service.foreground = "com.google.android.youtube"
        val repository = service.repository
        val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet())
        runBlocking { repository.save(BlockingPolicy(schedule, setOf("com.google.android.youtube")), reading("2026-11-02T05:00")) }
        service.onServiceConnected()
        awaitResult { service.completed >= 1 }
        assertNull(service.evaluationFailure?.stackTraceToString(), service.evaluationFailure)
        assertTrue(EnforcementStatus.blocking)
        assertFalse("Persisted policy must be read off main", service.policyOnMain)
        assertEquals("com.google.android.youtube", service.displayed!!.packageName)
        runBlocking { repository.save(BlockingPolicy(schedule, setOf("com.reddit.frontpage")), service.now) }
        service.now = reading("2026-11-02T08:30")
        val completed = service.completed
        event(service)
        awaitResult { service.completed > completed }
        assertTrue(EnforcementStatus.blocking)
        assertEquals(setOf("com.google.android.youtube"), (service.lastDecision as RestrictionDecision.Blocked).session.policy.blockedPackages)
        assertEquals("com.google.android.youtube", service.displayed!!.packageName)
    }

    @Test fun `production evaluator has no continuous fallback when configuration is absent`() = withService { service ->
        service.useRealPolicy = true
        service.onServiceConnected()
        awaitResult { service.completed >= 1 }
        assertEquals(0, service.shows)
        assertFalse("Persisted policy must be read off main", service.policyOnMain)
        assertFalse(EnforcementStatus.blocking)
        assertNull(service.evaluationFailure?.stackTraceToString(), service.evaluationFailure)
        assertNull(EnforcementStatus.error)
    }

    @Test fun `reconnection recovers an expired persisted grant without restoring its allowance`() = withService { service ->
        service.useRealPolicy = true
        val coordinator = service.coordinator()
        val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet())
        runBlocking {
            coordinator.save(BlockingPolicy(schedule, service.selected))
            coordinator.request()
        }
        advance(60_000)
        runBlocking { requireNotNull(coordinator.confirm()) }
        service.onServiceConnected()
        awaitResult { service.completed >= 1 }
        assertNull(service.evaluationFailure?.stackTraceToString(), service.evaluationFailure)
        assertNotNull((service.lastDecision as RestrictionDecision.Allowed).grant)
        assertFalse(EnforcementStatus.blocking)

        service.onUnbind(Intent())
        advance(600_000)
        val completed = service.completed
        service.onServiceConnected()
        awaitResult { service.completed > completed }
        assertTrue(EnforcementStatus.blocking)
        val status = runBlocking { requireNotNull(coordinator.status()) }
        assertTrue(status.used)
        assertNull(status.unlockUntilElapsedMillis)
    }

    @Test fun `observed window exit during suspended evaluation ends grant after reentry`() = withService { service ->
        service.useRealPolicy = true
        val coordinator = service.coordinator()
        val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet())
        runBlocking { coordinator.save(BlockingPolicy(schedule, service.selected)); coordinator.request() }
        advance(60_000)
        runBlocking { coordinator.confirm() }
        service.onServiceConnected()
        awaitResult { service.completed >= 1 }
        assertFalse(EnforcementStatus.blocking)
        val hold = CompletableDeferred<Unit>()
        service.hold = hold
        event(service)
        service.now = reading("2026-11-02T09:00")
        advance(1_000)
        service.now = reading("2026-11-02T07:00")
        service.hold = null
        hold.complete(Unit)
        awaitResult { service.completed >= 2 }
        val status = runBlocking { requireNotNull(coordinator.status()) }
        assertEquals(EmergencyPhase.BLOCKING, status.phase)
        assertTrue(status.used)
    }

    @Test fun `observed window exit during suspended evaluation cancels wait after reentry`() = withService { service ->
        service.useRealPolicy = true
        val coordinator = service.coordinator()
        val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet())
        runBlocking { coordinator.save(BlockingPolicy(schedule, service.selected)); coordinator.request() }
        service.onServiceConnected()
        awaitResult { service.completed >= 1 }
        assertTrue(EnforcementStatus.blocking)
        val hold = CompletableDeferred<Unit>()
        service.hold = hold
        event(service)
        service.now = reading("2026-11-02T09:00")
        advance(250)
        service.now = reading("2026-11-02T07:00")
        service.hold = null
        hold.complete(Unit)
        awaitResult { service.completed >= 2 }
        assertEquals(EmergencyPhase.BLOCKING, runBlocking { coordinator.phase() })
    }

    @Test fun `native overlay requests waits and confirms through the live service`() = withService { service ->
        service.useRealPolicy = true
        service.useRealSurface = true
        val schedule = MorningSchedule(LocalTime.of(6, 0), LocalTime.of(9, 0), DayOfWeek.values().toSet())
        runBlocking { service.coordinator().save(BlockingPolicy(schedule, service.selected)) }
        service.onServiceConnected()
        awaitResult { service.realSurface?.overlay != null }
        val surface = service.realSurface!!
        surface.overlay!!.findViewWithTag<Button>("emergency-request").performClick()
        awaitResult { runBlocking { service.coordinator().phase() } == EmergencyPhase.WAITING }
        awaitResult { surface.overlay?.findViewWithTag<Button>("emergency-cancel")?.visibility == View.VISIBLE }
        assertTrue(EnforcementStatus.blocking)
        advance(59_000)
        assertEquals(EmergencyPhase.WAITING, runBlocking { service.coordinator().phase() })
        assertEquals(View.GONE, surface.overlay!!.findViewWithTag<Button>("emergency-confirm").visibility)
        advance(1_000)
        assertEquals(EmergencyPhase.READY_TO_UNLOCK, runBlocking { service.coordinator().phase() })
        // A pre-boundary read may still be completing on the I/O dispatcher. Let the
        // service reach its next periodic refresh without moving the phase assertions.
        awaitResult(advanceMillis = 250) {
            surface.overlay?.findViewWithTag<Button>("emergency-confirm")?.visibility == View.VISIBLE
        }
        assertTrue(EnforcementStatus.blocking)
        surface.overlay!!.findViewWithTag<Button>("emergency-confirm").performClick()
        awaitResult { !EnforcementStatus.blocking }
        assertNull(surface.overlay)
        assertEquals(EmergencyPhase.OVERRIDE_ACTIVE, runBlocking { service.coordinator().phase() })
    }

    @Test fun `duplicate events and unknown foreground preserve one attempt until a known departure`() = withService { service ->
        service.onServiceConnected()
        assertTrue(EnforcementStatus.blocking)
        event(service)
        advance(500)
        service.foreground = null
        event(service)
        service.foreground = "com.instagram.android"
        event(service)
        assertEquals(1, service.historyAttempts.size)

        service.foreground = "org.example.maps"
        event(service)
        service.foreground = "com.instagram.android"
        event(service)
        assertEquals(2, service.historyAttempts.size)
        assertTrue(service.historyAttempts.all {
            it.type == HistoryEventType.APP_ENTRY_ATTEMPT && it.packageName == "com.instagram.android"
        })
        assertNotEquals(service.historyAttempts[0].eventId, service.historyAttempts[1].eventId)
    }

    @Test fun `history failure leaves blocking active`() = withService { service ->
        service.failHistory = true
        service.onServiceConnected()
        assertTrue(EnforcementStatus.blocking)
        assertNull(EnforcementStatus.error)
    }

    @Test fun `system windows are not evidence that a selected app was reopened`() = withService { service ->
        service.testWindow = applicationWindow("com.instagram.android", AccessibilityWindowInfo.TYPE_APPLICATION)
        service.onServiceConnected()
        service.testWindow = applicationWindow("com.android.systemui", AccessibilityWindowInfo.TYPE_SYSTEM)
        event(service)
        service.testWindow = applicationWindow("com.instagram.android", AccessibilityWindowInfo.TYPE_APPLICATION)
        event(service)
        assertEquals(1, service.historyAttempts.size)
    }

    @Test fun `override expiry without re entry does not count another attempt`() = withService { service ->
        service.grant = grantFor(1_000)
        service.onServiceConnected()
        assertFalse(EnforcementStatus.blocking)
        service.grant = null
        event(service)
        assertTrue(EnforcementStatus.blocking)
        assertTrue(service.historyAttempts.isEmpty())
    }

    private fun event(service: Service) {
        @Suppress("DEPRECATION")
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED))
    }

    @Suppress("DEPRECATION")
    private fun applicationWindow(packageName: String, type: Int): AccessibilityWindowInfo =
        AccessibilityWindowInfo.obtain().also { window ->
            shadowOf(window).apply {
                setType(type)
                setFocused(true)
                setRoot(AccessibilityNodeInfo.obtain().apply { this.packageName = packageName })
            }
        }
    private fun advance(milliseconds: Long) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds)) }
    private fun awaitResult(advanceMillis: Long = 0, done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!done() && System.nanoTime() < deadline) { advance(advanceMillis); Thread.sleep(10) }
        advance(0)
        assertTrue("Native evaluation did not complete", done())
    }
    private fun withService(test: (Service) -> Unit) {
        val controller = Robolectric.buildService(Service::class.java).create()
        val service = controller.get()
        try {
            service.storeDirectory = temporary.newFolder()
            Settings.Global.putInt(service.contentResolver, Settings.Global.BOOT_COUNT, BOOT_COUNT)
            test(service)
        } finally {
            controller.destroy()
            runBlocking { service.closeTestStores() }
        }
    }
    companion object {
        private const val BOOT_COUNT = 7

        private fun grantFor(duration: Long): EmergencyGrant {
            val now = SystemClock.elapsedRealtime()
            return EmergencyGrant(OverrideClock(now, BOOT_COUNT), now + duration)
        }

        private fun reading(local: String): ClockReading {
            val zone = ZoneId.of("Asia/Kolkata")
            return ClockReading(LocalDateTime.parse(local).atZone(zone).toInstant(), zone)
        }
    }
}
