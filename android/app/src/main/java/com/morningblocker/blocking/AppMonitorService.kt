package com.morningblocker.blocking

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.morningblocker.MainApplication
import com.morningblocker.emergency.AndroidOverrideClock
import com.morningblocker.emergency.EnforcementVersion
import com.morningblocker.emergency.RuntimeCommand
import com.morningblocker.emergency.TrustedEmergencyCoordinator
import com.morningblocker.emergency.enforcementVersion
import com.morningblocker.emergency.trustedEmergencyCoordinator
import com.morningblocker.emergency.witnessSessionExit
import com.morningblocker.history.HistoryEntryTracker
import com.morningblocker.history.HistoryEvent
import com.morningblocker.history.PermissionObservation
import com.morningblocker.history.reportHistoryFailure
import com.morningblocker.scheduling.AndroidSessionClock
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.scheduling.RestrictionSession
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*

open class AppMonitorService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    // Keep window reads, status changes and presentation on the main looper without requiring
    // a JavaScript runtime or a separate coroutines-android dependency.
    private val mainDispatcher = object : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Looper.myLooper() != handler.looper
        override fun dispatch(context: CoroutineContext, block: Runnable) { handler.post(block) }
    }
    private val overrideClock by lazy { AndroidOverrideClock(this) }
    private val coordinator by lazy { createEmergencyCoordinator() }
    private val engine by lazy { RestrictionEngine(coordinator) }
    private var scope: CoroutineScope? = null
    private var evaluationJob: Job? = null
    private var generation = 0
    private var gate: ForegroundGate? = null
    private data class RememberedGrant(
        val session: RestrictionSession,
        val grant: EmergencyGrant,
        val version: EnforcementVersion,
        var expired: Boolean = false,
    )
    private var rememberedGrant: RememberedGrant? = null
    private var unresolved = false
    private val recoveryDelays = longArrayOf(100, 250, 500, 1_000)
    private var nextRecoveryDelay = 0
    private var serviceError: String? = null
    private var foregroundFailure: String? = null
    private val historyEntries = HistoryEntryTracker()
    private val refresh = Runnable { refreshForeground() }

    protected open fun readClock(): ClockReading = AndroidSessionClock().read()
    protected open fun policyDispatcher(): CoroutineDispatcher = Dispatchers.IO
    protected open fun createEmergencyCoordinator(): TrustedEmergencyCoordinator =
        trustedEmergencyCoordinator(this, ::readClock, overrideClock::read)
    protected open suspend fun evaluateRestriction(packageName: String?): RestrictionDecision = engine.evaluate(packageName)

    public override fun onServiceConnected() {
        super.onServiceConnected()
        cleanUp()
        gate = ForegroundGate(createSurface())
        scope = CoroutineScope(SupervisorJob() + mainDispatcher)
        unresolved = false
        nextRecoveryDelay = 0
        foregroundFailure = null
        serviceError = null
        synchronized(EnforcementStatus) {
            EnforcementStatus.connected = true
            EnforcementStatus.error = null
            recordPermissionObservation(PermissionObservation.CONNECTED)
        }
        Log.i("MorningBlocker", "Accessibility service connected")
        refreshForeground()
    }

    protected open fun createSurface(): BlockingSurface = BlockController(
        this,
        { performGlobalAction(GLOBAL_ACTION_HOME) },
        {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (error: RuntimeException) {
                EnforcementStatus.error = "Cannot open accessibility settings. Open Android Settings manually."
                Log.e("MorningBlocker", "Cannot open accessibility settings", error)
            }
        },
        { command, expected, version, visible, complete ->
            val activeScope = scope
            if (activeScope == null) {
                complete(Result.failure(IllegalStateException("Accessibility service disconnected")))
            } else {
                activeScope.launch {
                    val result = try {
                        withContext(policyDispatcher()) {
                            coordinator.overlayRuntime(command, expected, version, visible) {
                                if (!EnforcementStatus.connected) false to "Accessibility service disconnected"
                                else EnforcementStatus.error?.let { false to it } ?: (true to null)
                            }
                        }
                        Result.success(Unit)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                    complete(result)
                    refreshForeground()
                }
            }
        },
    )

    /** Inspect package metadata only, never node text or children. Ignore our own overlay window. */
    protected open fun readForeground(): ForegroundObservation {
        val foreground = windows.firstOrNull {
            it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.isFocused
        } ?: windows.firstOrNull {
            it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && it.isActive
        }
        val windowRoot = foreground?.root
        val root = windowRoot ?: rootInActiveWindow ?: return ForegroundObservation(null)
        return try {
            ForegroundObservation(
                root.packageName?.toString(),
                isApplicationWindow = windowRoot != null && foreground.type == AccessibilityWindowInfo.TYPE_APPLICATION,
            )
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    protected data class ForegroundObservation(val packageName: String?, val isApplicationWindow: Boolean = false)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event?.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return
        nextRecoveryDelay = 0
        refreshForeground()
    }

    private fun refreshForeground() {
        val current = gate ?: return
        val serviceScope = scope ?: return
        releaseExpiredBlock(current)
        val observed = observeForeground(current).packageName
        checkRememberedGrant(current, observed)
        // A slow DataStore operation must neither block Android callbacks nor overlap another
        // policy transaction. The periodic callback still checks navigation/expiry while it waits.
        if (evaluationJob?.isActive == true) {
            scheduleRefresh()
            return
        }
        val token = generation
        val startingVersion = enforcementVersion()
        val job = serviceScope.launch(start = CoroutineStart.LAZY) {
            try {
                val decision = withContext(policyDispatcher()) { evaluateRestriction(observed) }
                if (token != generation || gate !== current) return@launch
                releaseExpiredBlock(current)
                val latest = observeForeground(current)
                checkRememberedGrant(current, latest.packageName)
                if (latest.packageName != observed) {
                    unresolved = true
                    return@launch
                }
                val currentDecision = decisionIsCurrent(decision)
                val version = decision.version ?: startingVersion
                if (version != enforcementVersion()) {
                    unresolved = true
                    return@launch
                }
                if (!currentDecision) {
                    // A grant can end between the storage read and main-thread delivery.
                    if (decision is RestrictionDecision.Allowed && decision.grant != null) {
                        rememberedGrant = RememberedGrant(decision.session, decision.grant, version, expired = true)
                        checkRememberedGrant(current, latest.packageName)
                    }
                    unresolved = true
                    return@launch
                }
                rememberDecision(decision, version)
                if (foregroundFailure == null) clearServiceError()
                unresolved = !current.applyDecision(decision)
                EnforcementStatus.blocking = current.isBlocking
                if (foregroundFailure != null) reportError(foregroundFailure!!)
                observeHistory(decision, latest)
            } catch (error: CancellationException) {
                if (token == generation && gate === current) {
                    recoverKnownPresentation(current)
                    reportError("Blocking policy evaluation cancelled")
                }
                throw error
            } catch (error: Exception) {
                if (token == generation && gate === current) {
                    recoverKnownPresentation(current)
                    reportError("Blocking policy unavailable: ${error.javaClass.simpleName}")
                    Log.e("MorningBlocker", "Policy evaluation failed", error)
                }
            } finally {
                if (token == generation && gate === current) {
                    evaluationJob = null
                    scheduleRefresh()
                }
            }
        }
        evaluationJob = job
        job.start()
        if (job.isActive) scheduleRefresh()
    }

    private fun observeForeground(current: ForegroundGate): ForegroundObservation = try {
        val observation = readForeground()
        val observed = observation.packageName
        foregroundFailure = null
        if (observation.isApplicationWindow) historyEntries.noteForeground(observed)
        // The visible session already tells us which apps it can cover. Do not leave its
        // overlay on an unrelated app while persistence is pending. Unknown windows retain it.
        val shown = current.displayedBlock
        val unrelated = !observed.isNullOrBlank() && shown != null &&
            observed !in shown.session.policy.blockedPackages
        if (observed == "com.android.settings" || observed == packageName || unrelated) {
            current.close()
            EnforcementStatus.blocking = false
        }
        observation
    } catch (error: RuntimeException) {
        foregroundFailure = "Foreground detection unavailable: ${error.javaClass.simpleName}"
        reportError(foregroundFailure!!)
        Log.e("MorningBlocker", "Foreground detection failed", error)
        ForegroundObservation(null)
    }

    private fun observeHistory(decision: RestrictionDecision, observation: ForegroundObservation) {
        if (decision == RestrictionDecision.Inactive) {
            historyEntries.reset()
            return
        }
        val packageName = observation.packageName
        if (!observation.isApplicationWindow || packageName.isNullOrBlank()) return
        try {
            when (decision) {
                is RestrictionDecision.Blocked ->
                    historyEntries.observe(
                        decision.session.identity, decision.packageName, true, readClock().instant.toEpochMilli(),
                    )?.let(::recordHistoryAttempt)
                is RestrictionDecision.Allowed -> {
                    // An entry during a grant is already observed when enforcement resumes.
                    historyEntries.noteAllowedEntry(decision.session.identity, packageName)
                }
                RestrictionDecision.Inactive, is RestrictionDecision.UnknownForeground -> Unit
            }
        } catch (error: RuntimeException) {
            reportHistoryFailure("Recording blocked-app entry", error)
        }
    }

    internal open fun recordHistoryAttempt(event: HistoryEvent) {
        (application as? MainApplication)?.historyCapture?.recordAttempt(event)
    }

    private fun sessionIsCurrent(session: RestrictionSession): Boolean {
        val reading = readClock()
        val local = reading.instant.atZone(reading.zone).toLocalDateTime()
        return local.toLocalDate() == session.date &&
            !local.isBefore(session.window.startsAt) && local.isBefore(session.window.endsAt)
    }

    private fun decisionIsCurrent(decision: RestrictionDecision): Boolean = when (decision) {
        RestrictionDecision.Inactive -> true
        is RestrictionDecision.Allowed -> sessionIsCurrent(decision.session) &&
            (decision.grant == null || grantIsCurrent(decision.grant))
        is RestrictionDecision.Blocked -> sessionIsCurrent(decision.session)
        is RestrictionDecision.UnknownForeground -> sessionIsCurrent(decision.session)
    }

    private fun grantIsCurrent(grant: EmergencyGrant): Boolean = try {
        val now = overrideClock.read()
        if (now.bootCount == grant.clock.bootCount) {
            check(now.elapsedRealtimeMillis >= grant.clock.elapsedRealtimeMillis) { "Elapsed time regressed" }
            now.elapsedRealtimeMillis < grant.unlockUntilElapsedMillis
        } else false
    } catch (error: Exception) {
        reportError("Native emergency clock unavailable: ${error.javaClass.simpleName}")
        false
    }

    private fun rememberDecision(decision: RestrictionDecision, version: EnforcementVersion) {
        when (decision) {
            is RestrictionDecision.Allowed -> {
                if (decision.grant != null) rememberedGrant = RememberedGrant(decision.session, decision.grant, version)
                else if (rememberedGrant?.session?.identity != decision.session.identity) {
                    rememberedGrant = null
                }
            }
            RestrictionDecision.Inactive, is RestrictionDecision.Blocked -> rememberedGrant = null
            is RestrictionDecision.UnknownForeground -> Unit
        }
    }

    private fun checkRememberedGrant(current: ForegroundGate, foreground: String?) {
        val remembered = rememberedGrant ?: return
        if (remembered.version.sessionRevision != enforcementVersion().sessionRevision) {
            rememberedGrant = null
            return
        }
        val session = remembered.session
        val active = try {
            sessionIsCurrent(session)
        } catch (error: RuntimeException) {
            // Do not keep scheduling the remembered deadline when the clock cannot validate it.
            remembered.expired = true
            unresolved = true
            reportError("Native clock unavailable: ${error.javaClass.simpleName}")
            return
        }
        if (!active) {
            witnessSessionExit(session, remembered.version)
            rememberedGrant = null
            return
        }
        if (!remembered.expired && grantIsCurrent(remembered.grant)) return
        remembered.expired = true
        if (foreground != null && foreground != "com.android.settings" && foreground != packageName &&
            foreground in session.policy.blockedPackages) {
            unresolved = !current.applyDecision(RestrictionDecision.Blocked(foreground, session, remembered.version))
            EnforcementStatus.blocking = current.isBlocking
        }
    }

    private fun recoverKnownPresentation(current: ForegroundGate) {
        releaseExpiredBlock(current)
        val observed = observeForeground(current).packageName
        // A failed refresh cannot continue granting access from an earlier snapshot.
        rememberedGrant?.expired = true
        checkRememberedGrant(current, observed)
        EnforcementStatus.blocking = current.isBlocking
        unresolved = true
    }

    private fun releaseExpiredBlock(current: ForegroundGate) {
        val block = current.displayedBlock ?: return
        try {
            val newSession = block.version?.sessionRevision?.let { it != enforcementVersion().sessionRevision } == true
            val outside = !sessionIsCurrent(block.session)
            if (!newSession && outside) block.version?.let { witnessSessionExit(block.session, it) }
            if (newSession || outside) {
                current.close()
                EnforcementStatus.blocking = false
            }
        } catch (error: RuntimeException) {
            current.close()
            EnforcementStatus.blocking = false
            reportError("Native clock unavailable: ${error.javaClass.simpleName}")
        }
    }

    private fun reportError(message: String) {
        serviceError = message
        EnforcementStatus.error = message
    }

    private fun clearServiceError() {
        // Do not erase independent Home/settings/presentation errors on a healthy policy read.
        if (EnforcementStatus.error == serviceError) EnforcementStatus.error = null
        serviceError = null
    }

    private fun scheduleRefresh() {
        if (gate == null) return
        handler.removeCallbacks(refresh)
        val next = when {
            gate?.isBlocking == true -> 250L
            unresolved && nextRecoveryDelay < recoveryDelays.size -> recoveryDelays[nextRecoveryDelay++]
            else -> 1_000L
        }
        // Handler delays use uptime: they do not wake the phone from deep sleep. Each callback
        // re-reads wall time/zone; no elapsed-duration checkpoint authorizes morning access.
        val deadline = rememberedGrant?.takeUnless { it.expired }?.grant?.unlockUntilElapsedMillis
        val delay = if (deadline == null) next else minOf(next, (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1))
        handler.postDelayed(refresh, delay)
    }

    // onInterrupt stops feedback; it does not mean Android disabled/unbound this service.
    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }

    internal open fun recordPermissionObservation(observation: PermissionObservation) {
        recordAccessibilityObservation(this, observation)
    }

    private fun disconnect() {
        val wasConnected = scope != null
        cleanUp()
        if (!wasConnected) return
        synchronized(EnforcementStatus) {
            EnforcementStatus.connected = false
            val observed = try {
                observedAccessibility(this)
            } catch (error: RuntimeException) {
                reportHistoryFailure("Reading accessibility state after disconnect", error)
                PermissionObservation.DISCONNECTED
            }
            recordPermissionObservation(observed)
        }
    }

    private fun cleanUp() {
        generation++
        scope?.cancel()
        scope = null
        evaluationJob = null
        // Coroutine cancellation continuations also use this handler and must be allowed to
        // finish. Cancel only our timer; generation checks reject late policy results.
        handler.removeCallbacks(refresh)
        gate?.close()
        gate = null
        rememberedGrant = null
        historyEntries.reset()
        EnforcementStatus.blocking = false
    }
}
