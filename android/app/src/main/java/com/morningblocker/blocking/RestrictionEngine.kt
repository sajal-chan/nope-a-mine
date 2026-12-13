package com.morningblocker.blocking

import com.morningblocker.emergency.policyEmergencyLock
import com.morningblocker.emergency.TrustedEmergencyCoordinator
import com.morningblocker.emergency.EmergencyPhase
import com.morningblocker.emergency.EmergencyState
import com.morningblocker.emergency.EnforcementVersion
import com.morningblocker.emergency.OverrideClock
import kotlinx.coroutines.sync.withLock

import com.morningblocker.scheduling.AndroidSessionClock
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.scheduling.RestrictionSession
import com.morningblocker.storage.PolicyRepository

sealed interface RestrictionDecision {
    val version: EnforcementVersion? get() = null

    data object Inactive : RestrictionDecision
    data class Allowed(
        val session: RestrictionSession,
        val grant: EmergencyGrant? = null,
        override val version: EnforcementVersion? = null,
    ) : RestrictionDecision
    data class Blocked(
        val packageName: String,
        val session: RestrictionSession,
        override val version: EnforcementVersion? = null,
        val emergency: EmergencyState? = null,
        val emergencyClock: OverrideClock? = null,
    ) : RestrictionDecision {
        internal val waitSeconds: Long
            get() {
                val readyAt = emergency?.readyAtElapsedMillis ?: return 0
                val elapsed = emergencyClock?.elapsedRealtimeMillis ?: return 0
                return ((readyAt - elapsed).coerceAtLeast(0) + 999) / 1000
            }
    }
    data class UnknownForeground(
        val session: RestrictionSession,
        override val version: EnforcementVersion? = null,
    ) : RestrictionDecision
}

data class EmergencyGrant(val clock: OverrideClock, val unlockUntilElapsedMillis: Long)

/**
 * Evaluates one foreground snapshot using fresh local time and the persisted effective session.
 * UnknownForeground must not dismiss an existing overlay; Inactive may dismiss it even when
 * foreground detection is unavailable. IO, corruption, clock and cancellation failures propagate
 * so the service can report enforcement unavailability rather than treating them as inactivity.
 */
class RestrictionEngine private constructor(
    private val repository: PolicyRepository?,
    private val coordinator: TrustedEmergencyCoordinator?,
    private val clock: () -> ClockReading,
) {
    constructor(repository: PolicyRepository, clock: () -> ClockReading = AndroidSessionClock()::read) :
        this(repository, null, clock)
    constructor(coordinator: TrustedEmergencyCoordinator) : this(null, coordinator, AndroidSessionClock()::read)

    suspend fun evaluate(packageName: String?): RestrictionDecision {
        val snapshot = coordinator?.enforcementSnapshot()
        val session = if (snapshot != null) snapshot.session else
            policyEmergencyLock.withLock { requireNotNull(repository).activeSessionAt(clock()) }
        if (session == null) return RestrictionDecision.Inactive
        val version = snapshot?.version
        if (packageName.isNullOrBlank()) return RestrictionDecision.UnknownForeground(session, version)
        // Settings/revocation and our own configuration interface must remain available.
        if (packageName == "com.android.settings" || packageName == "com.morningblocker") {
            return RestrictionDecision.Allowed(session, version = version)
        }
        val state = snapshot?.emergency
        if (packageName in session.policy.blockedPackages && state != null && state.phase == EmergencyPhase.OVERRIDE_ACTIVE &&
            state.sessionId == session.identity && state.bootCount == snapshot.clock.bootCount &&
            snapshot.clock.elapsedRealtimeMillis >= state.lastElapsedMillis &&
            snapshot.clock.elapsedRealtimeMillis < requireNotNull(state.unlockUntilElapsedMillis) &&
            snapshot.remainingMillis > 0) {
            val remaining = minOf(state.unlockUntilElapsedMillis - snapshot.clock.elapsedRealtimeMillis, snapshot.remainingMillis)
            val deadline = snapshot.clock.elapsedRealtimeMillis + remaining
            return RestrictionDecision.Allowed(session, EmergencyGrant(snapshot.clock, deadline), version)
        }
        return if (packageName in session.policy.blockedPackages) {
            RestrictionDecision.Blocked(packageName, session, version, state, snapshot?.clock)
        } else {
            RestrictionDecision.Allowed(session, version = version)
        }
    }
}
