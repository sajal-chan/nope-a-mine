package com.morningblocker.emergency

import android.content.Context
import com.morningblocker.scheduling.AndroidSessionClock
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.scheduling.RestrictionSession
import com.morningblocker.storage.BlockingPolicy
import com.morningblocker.storage.PolicyConfiguration
import com.morningblocker.storage.PolicyRepository
import com.morningblocker.storage.policyRepository
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val policyEmergencyLock = Mutex()
private val policyEmergencyRevision = AtomicLong()
internal fun enforcementRevision(): Long = policyEmergencyRevision.get()
internal fun advanceEnforcementRevision() { policyEmergencyRevision.incrementAndGet() }

data class EmergencyEnforcementSnapshot(
    val session: RestrictionSession?,
    val emergency: EmergencyState?,
    val clock: OverrideClock,
    val remainingMillis: Long,
)

class TrustedEmergencyCoordinator internal constructor(
    private val policy: PolicyRepository,
    emergencyStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
    private val wallClock: () -> ClockReading,
    private val overrideClock: () -> OverrideClock,
    private val lock: Mutex = policyEmergencyLock,
) {
    private var lastEnforcementSample: EmergencyEnforcementSnapshot? = null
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

    private suspend fun sample(): EmergencySample {
        var monotonic: OverrideClock? = null
        val (configuration, reading) = policy.configurationAtFresh(wallClock) {
            monotonic = overrideClock()
        }
        val local = reading.instant.atZone(reading.zone).toLocalDateTime()
        val session = configuration.activeSession
        val remaining = session?.let { Duration.between(local, it.window.endsAt).toMillis() } ?: 0L
        val clock = requireNotNull(monotonic)
        lastEnforcementSample = EmergencyEnforcementSnapshot(session, null, clock, remaining)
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
