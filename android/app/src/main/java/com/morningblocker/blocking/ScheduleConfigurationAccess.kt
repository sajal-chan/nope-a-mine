package com.morningblocker.blocking

import com.facebook.react.bridge.ReadableMap
import com.morningblocker.scheduling.AndroidSessionClock
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.storage.PolicyRepository
import com.morningblocker.emergency.policyEmergencyLock
import com.morningblocker.emergency.advanceEnforcementRevision
import com.morningblocker.emergency.nextRuntimeRevision
import kotlinx.coroutines.sync.withLock

class ScheduleConfigurationAccess(
    private val repository: PolicyRepository,
    private val clock: () -> ClockReading = AndroidSessionClock()::read,
) {
    suspend fun read(): Map<String, Any?> = policyEmergencyLock.withLock {
        ScheduleConfigurationCodec.encode(repository.configurationAt(clock()))
    }
    suspend fun save(input: ReadableMap?): Map<String, Any?> {
        val policy = ScheduleConfigurationCodec.decode(input)
        return policyEmergencyLock.withLock {
            advanceEnforcementRevision()
            ScheduleConfigurationCodec.encode(repository.saveConfiguration(policy, clock())) +
                ("revision" to nextRuntimeRevision())
        }
    }
}
