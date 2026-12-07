package com.morningblocker.emergency

import android.content.Context
import com.morningblocker.scheduling.AndroidSessionClock
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.storage.BlockingPolicy
import com.morningblocker.storage.PolicyConfiguration
import com.morningblocker.storage.PolicyRepository
import com.morningblocker.storage.policyRepository
import java.time.Duration
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val policyEmergencyLock = Mutex()

class TrustedEmergencyCoordinator internal constructor(
    private val policy: PolicyRepository,
    emergencyStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>,
    private val wallClock: () -> ClockReading,
    private val overrideClock: () -> OverrideClock,
    private val lock: Mutex = policyEmergencyLock,
) {
    private val emergency = EmergencyRepository.trusted(emergencyStore, EmergencySampleProvider { sample() })

    suspend fun configuration(): PolicyConfiguration = lock.withLock { policy.configurationAt(wallClock()) }
    suspend fun save(policy: BlockingPolicy): PolicyConfiguration =
        lock.withLock { this.policy.saveConfiguration(policy, wallClock()) }

    suspend fun status(): EmergencyState? = lock.withLock { emergency.trustedStatus() }
    suspend fun phase(): EmergencyPhase = status()?.phase ?: EmergencyPhase.INACTIVE
    suspend fun request(): EmergencyState? = lock.withLock { emergency.trustedRequest() }
    suspend fun confirm(): EmergencyState? = lock.withLock { emergency.trustedConfirm() }
    suspend fun cancel(): EmergencyState? = lock.withLock { emergency.trustedCancel() }

    private suspend fun sample(): EmergencySample {
        var monotonic: OverrideClock? = null
        val (configuration, reading) = policy.configurationAtFresh(wallClock) {
            monotonic = overrideClock()
        }
        val local = reading.instant.atZone(reading.zone).toLocalDateTime()
        val session = configuration.activeSession
        val remaining = session?.let { Duration.between(local, it.window.endsAt).toMillis() } ?: 0L
        return EmergencySample(session?.identity, requireNotNull(monotonic), remaining)
    }

}

fun trustedEmergencyCoordinator(context: Context): TrustedEmergencyCoordinator {
    val application = context.applicationContext
    return TrustedEmergencyCoordinator(
        policyRepository(application), emergencyDataStore(application),
        AndroidSessionClock()::read, AndroidOverrideClock(application)::read,
    )
}
