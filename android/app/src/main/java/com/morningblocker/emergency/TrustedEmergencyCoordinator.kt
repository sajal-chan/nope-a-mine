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
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val policyEmergencyLock = Mutex()
data class EnforcementVersion(val revision: Long = 0, val sessionRevision: Long = 0)

private val policyEmergencyVersion = AtomicReference(EnforcementVersion())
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

    suspend fun status(): EmergencyState? = lock.withLock { emergency.trustedStatus() }
    suspend fun phase(): EmergencyPhase = status()?.phase ?: EmergencyPhase.INACTIVE
    suspend fun request(): EmergencyState? = lock.withLock { advanceEnforcementRevision(); emergency.trustedRequest() }
    suspend fun confirm(): EmergencyState? = lock.withLock { advanceEnforcementRevision(); emergency.trustedConfirm() }
    suspend fun cancel(): EmergencyState? = lock.withLock { advanceEnforcementRevision(); emergency.trustedCancel() }

    suspend fun enforcementSnapshot(): EmergencyEnforcementSnapshot = lock.withLock {
        val state = emergency.trustedStatus()
        requireNotNull(lastEnforcementSample).copy(emergency = state)
    }

    suspend fun runtime(command: RuntimeCommand, availability: () -> Pair<Boolean, String?>): RuntimeSnapshot = lock.withLock {
        val availabilityGuard = {
            val status = availability()
            if (!status.first) throw EnforcementUnavailableException(status.second ?: "Enforcement unavailable")
        }
        if (command != RuntimeCommand.STATUS) availabilityGuard()
        val state = when (command) {
            RuntimeCommand.STATUS -> emergency.trustedStatus()
            RuntimeCommand.REQUEST -> { advanceEnforcementRevision(); emergency.trustedRequest(availabilityGuard) }
            RuntimeCommand.CONFIRM -> { advanceEnforcementRevision(); emergency.trustedConfirm(availabilityGuard) }
            RuntimeCommand.CANCEL -> { advanceEnforcementRevision(); emergency.trustedCancel(availabilityGuard) }
        }
        val configuration = requireNotNull(lastConfiguration)
        val sample = requireNotNull(lastEnforcementSample)
        val local = requireNotNull(lastReading).let { it.instant.atZone(it.zone).toLocalDateTime() }
        val phase = state?.phase ?: EmergencyPhase.INACTIVE
        val next = configuration.policy?.takeIf { it.blockedPackages.isNotEmpty() }?.let {
            val start = configuration.effectiveFrom?.atStartOfDay()?.minusNanos(1)
            ScheduleRules.nextSession(it.schedule, if (start != null && start.isAfter(local)) start else local)
        }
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
        return EmergencySample(session?.identity, clock, remaining)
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
