package com.morningblocker.emergency

import android.content.Context
import com.morningblocker.scheduling.AndroidSessionClock
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.scheduling.RestrictionSession
import com.morningblocker.scheduling.ScheduleRules
import com.morningblocker.scheduling.ScheduledSession
import com.morningblocker.storage.BlockingPolicy
import com.morningblocker.storage.PolicyConfiguration
import com.morningblocker.storage.PolicyRepository
import com.morningblocker.storage.policyRepository
import java.time.Duration
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val policyEmergencyLock = Mutex()
data class EnforcementVersion(val revision: Long = 0, val sessionRevision: Long = 0)

private val policyEmergencyVersion = AtomicReference(EnforcementVersion())
private val witnessedExits = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, Long>>()
internal fun witnessSessionExit(session: RestrictionSession, version: EnforcementVersion) {
    witnessedExits.add(session.identity to version.sessionRevision)
    advanceEnforcementRevision()
}
private var runtimeRevision = java.math.BigInteger.ZERO
@Synchronized internal fun nextRuntimeRevision(): String {
    runtimeRevision = runtimeRevision.add(java.math.BigInteger.ONE)
    return runtimeRevision.toString()
}
internal fun enforcementVersion(): EnforcementVersion = policyEmergencyVersion.get()

internal fun advanceEnforcementRevision() {
    policyEmergencyVersion.updateAndGet { it.copy(revision = it.revision + 1) }
}

internal fun advanceFrozenSessionRevision() {
    policyEmergencyVersion.updateAndGet { EnforcementVersion(it.revision + 1, it.sessionRevision + 1) }
}

data class EmergencyEnforcementSnapshot(
    val session: RestrictionSession?,
    val emergency: EmergencyState?,
    val clock: OverrideClock,
    val remainingMillis: Long,
    val version: EnforcementVersion,
)

data class RuntimeSnapshot(
    val configuration: PolicyConfiguration,
    val revision: String,
    val phase: EmergencyPhase,
    val available: Boolean,
    val reason: String?,
    val nextSession: ScheduledSession?,
    val sessionMillis: Long,
    val waitMillis: Long,
    val accessMillis: Long,
    val used: Boolean,
    val canRequest: Boolean,
    val canConfirm: Boolean,
    val canCancel: Boolean,
)

enum class RuntimeCommand { STATUS, REQUEST, CONFIRM, CANCEL }
class EnforcementUnavailableException(message: String) : IllegalStateException(message)

class TrustedEmergencyCoordinator internal constructor(
    private val policy: PolicyRepository,
    emergencyStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
    private val wallClock: () -> ClockReading,
    private val overrideClock: () -> OverrideClock,
    private val lock: Mutex = policyEmergencyLock,
) {
    private var lastEnforcementSample: EmergencyEnforcementSnapshot? = null
    private var lastConfiguration: PolicyConfiguration? = null
    private var lastReading: ClockReading? = null
    private val emergency = EmergencyRepository.trusted(emergencyStore, EmergencySampleProvider { sample() })

    suspend fun configuration(): PolicyConfiguration = lock.withLock { policy.configurationAt(wallClock()) }
    suspend fun save(policy: BlockingPolicy): PolicyConfiguration =
        lock.withLock { advanceEnforcementRevision(); this.policy.saveConfiguration(policy, wallClock()) }

    suspend fun status(): EmergencyState? = lock.withLock { drainWitnessedExits(); emergency.trustedStatus() }
    suspend fun phase(): EmergencyPhase = status()?.phase ?: EmergencyPhase.INACTIVE
    suspend fun request(): EmergencyState? = lock.withLock { drainWitnessedExits(); advanceEnforcementRevision(); emergency.trustedRequest() }
    suspend fun confirm(): EmergencyState? = lock.withLock { drainWitnessedExits(); advanceEnforcementRevision(); emergency.trustedConfirm() }
    suspend fun cancel(): EmergencyState? = lock.withLock { drainWitnessedExits(); advanceEnforcementRevision(); emergency.trustedCancel() }

    suspend fun enforcementSnapshot(): EmergencyEnforcementSnapshot = lock.withLock {
        drainWitnessedExits()
        val state = reconcileAfterIo(emergency.trustedStatus())
        requireNotNull(lastEnforcementSample).copy(emergency = state)
    }

    suspend fun runtime(command: RuntimeCommand, availability: () -> Pair<Boolean, String?>): RuntimeSnapshot =
        runtimeInternal(command, availability, null, null, { true })

    internal suspend fun overlayRuntime(
        command: RuntimeCommand,
        expected: EmergencyState,
        version: EnforcementVersion,
        visible: () -> Boolean,
        availability: () -> Pair<Boolean, String?>,
    ): RuntimeSnapshot = runtimeInternal(command, availability, expected, version, visible)

    private suspend fun runtimeInternal(
        command: RuntimeCommand,
        availability: () -> Pair<Boolean, String?>,
        expected: EmergencyState?,
        expectedVersion: EnforcementVersion?,
        visible: () -> Boolean,
    ): RuntimeSnapshot = lock.withLock {
        drainWitnessedExits()
        if (expectedVersion != null && expectedVersion != enforcementVersion())
            throw InvalidEmergencyTransitionException("Emergency action is no longer current")
        val requireAvailable = {
            val (available, reason) = availability()
            if (!available) throw EnforcementUnavailableException(reason ?: "Enforcement unavailable")
        }
        val availabilityGuard = { sample: EmergencySample, recovered: EmergencyState ->
            if (!visible() || (expected != null && !matchesOverlayAction(command, expected, sample, recovered))) {
                throw InvalidEmergencyTransitionException("Emergency action is no longer current")
            }
            requireAvailable()
        }
        if (command != RuntimeCommand.STATUS) requireAvailable()
        val state = reconcileAfterIo(when (command) {
            RuntimeCommand.STATUS -> emergency.trustedStatus()
            RuntimeCommand.REQUEST -> { advanceEnforcementRevision(); emergency.trustedRequest(availabilityGuard) }
            RuntimeCommand.CONFIRM -> { advanceEnforcementRevision(); emergency.trustedConfirm(availabilityGuard) }
            RuntimeCommand.CANCEL -> { advanceEnforcementRevision(); emergency.trustedCancel(availabilityGuard) }
        })
        val configuration = requireNotNull(lastConfiguration)
        val sample = requireNotNull(lastEnforcementSample)
        val local = requireNotNull(lastReading).let { it.instant.atZone(it.zone).toLocalDateTime() }
        val phase = state?.phase ?: EmergencyPhase.INACTIVE
        val frozen = configuration.frozenSession?.takeIf { !local.toLocalDate().isAfter(it.date) }
        val frozenNext = frozen?.let {
            ScheduleRules.nextSession(it.policy.schedule, local)?.takeIf { candidate ->
                !candidate.startsAt.toLocalDate().isAfter(it.date)
            }
        }
        val editableNext = configuration.policy?.takeIf { it.blockedPackages.isNotEmpty() }?.let {
            val effective = listOfNotNull(configuration.effectiveFrom, frozen?.date?.plusDays(1)).maxOrNull()
            val start = effective?.atStartOfDay()?.minusNanos(1)
            ScheduleRules.nextSession(it.schedule, if (start != null && start.isAfter(local)) start else local)
        }
        val next = listOfNotNull(frozenNext, editableNext).minByOrNull { it.startsAt }
        val now = sample.clock.elapsedRealtimeMillis
        val used = state?.used ?: false
        val (available, reason) = availability()
        val allowed = available && configuration.activeSession != null
        RuntimeSnapshot(
            configuration = configuration,
            revision = nextRuntimeRevision(),
            phase = phase,
            available = available,
            reason = reason,
            nextSession = next,
            sessionMillis = sample.remainingMillis,
            waitMillis = ((state?.readyAtElapsedMillis ?: now) - now).coerceAtLeast(0),
            accessMillis = ((state?.unlockUntilElapsedMillis ?: now) - now).coerceAtLeast(0),
            used = used,
            canRequest = allowed && phase == EmergencyPhase.BLOCKING && !used,
            canConfirm = allowed && phase == EmergencyPhase.READY_TO_UNLOCK && !used,
            canCancel = allowed && (phase == EmergencyPhase.WAITING || phase == EmergencyPhase.READY_TO_UNLOCK),
        )
    }

    // Storage can suspend after sampling. Reconcile against fresh clocks before either
    // enforcement or UI consumes the result; never replay commands or extend deadlines.
    private suspend fun reconcileAfterIo(initial: EmergencyState?): EmergencyState? {
        var state = initial
        var attempts = 0
        while (true) {
            if (drainWitnessedExits()) state = emergency.trustedStatus()
            val fresh = sample()
            if (witnessedExits.isNotEmpty()) {
                if (++attempts > 4) throw IOException("Emergency context did not stabilize")
                continue
            }
            if (fresh.sessionId != null && state?.sessionId != fresh.sessionId) {
                if (++attempts > 4) throw IOException("Emergency context did not stabilize")
                state = emergency.trustedStatus()
                continue
            }
            val saved = state ?: return null
            val advanced = EmergencyAccess.advance(saved, EmergencyContext(
                saved.sessionId, fresh.clock,
                if (fresh.sessionId == saved.sessionId) fresh.remainingMillis else 0,
            ))
            if (advanced.phase == saved.phase && advanced.bootCount == saved.bootCount &&
                advanced.unlockUntilElapsedMillis == saved.unlockUntilElapsedMillis) return advanced
            if (++attempts > 4) throw IOException("Emergency context did not stabilize")
            state = emergency.reconcileObserved(fresh)
        }
    }

    private suspend fun drainWitnessedExits(): Boolean {
        var drained = false
        while (true) {
            val exit = witnessedExits.peek() ?: return drained
            if (exit.second == enforcementVersion().sessionRevision) {
                val fresh = sample()
                if (fresh.sessionId == null || fresh.sessionId == exit.first) {
                    emergency.reconcileObserved(EmergencySample(exit.first, fresh.clock, 0))
                }
            }
            witnessedExits.poll()
            drained = true
        }
    }

    private fun matchesOverlayAction(
        command: RuntimeCommand,
        expected: EmergencyState,
        sample: EmergencySample,
        recovered: EmergencyState,
    ): Boolean {
        if (sample.sessionId != expected.sessionId || sample.clock.bootCount != expected.bootCount ||
            recovered.used != expected.used || recovered.readyAtElapsedMillis != expected.readyAtElapsedMillis) {
            return false
        }
        return when (command) {
            RuntimeCommand.STATUS -> true
            RuntimeCommand.REQUEST -> recovered.phase == EmergencyPhase.BLOCKING
            RuntimeCommand.CONFIRM -> recovered.phase == EmergencyPhase.READY_TO_UNLOCK
            RuntimeCommand.CANCEL -> recovered.phase == EmergencyPhase.WAITING || recovered.phase == EmergencyPhase.READY_TO_UNLOCK
        }
    }

    private suspend fun sample(): EmergencySample {
        var monotonic: OverrideClock? = null
        val (configuration, reading) = policy.configurationAtFresh(wallClock) {
            monotonic = overrideClock()
        }
        val local = reading.instant.atZone(reading.zone).toLocalDateTime()
        lastConfiguration = configuration
        lastReading = reading
        val session = configuration.activeSession
        val remaining = session?.let { Duration.between(local, it.window.endsAt).toMillis() } ?: 0L
        val clock = requireNotNull(monotonic)
        lastEnforcementSample = EmergencyEnforcementSnapshot(session, null, clock, remaining, enforcementVersion())
        return EmergencySample(session?.identity, clock, remaining, reading.instant.toEpochMilli())
    }

}

fun trustedEmergencyCoordinator(
    context: Context,
    wallClock: () -> ClockReading = AndroidSessionClock()::read,
    overrideClock: () -> OverrideClock = AndroidOverrideClock(context.applicationContext)::read,
): TrustedEmergencyCoordinator {
    val application = context.applicationContext
    return TrustedEmergencyCoordinator(
        policyRepository(application), emergencyDataStore(application),
        wallClock, overrideClock,
    )
}
