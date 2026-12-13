package com.morningblocker.blocking

import com.morningblocker.emergency.RuntimeSnapshot

object RuntimeSnapshotCodec {
    fun encode(snapshot: RuntimeSnapshot): Map<String, Any?> =
        ScheduleConfigurationCodec.encode(snapshot.configuration) + mapOf(
            "revision" to snapshot.revision,
            "phase" to snapshot.phase.name,
            "enforcement" to mapOf("available" to snapshot.available, "reason" to snapshot.reason),
            "nextSession" to snapshot.nextSession?.let {
                mapOf("startsAt" to it.startsAt.toString(), "endsAt" to it.endsAt.toString())
            },
            "remaining" to mapOf(
                "sessionMillis" to snapshot.sessionMillis.toDouble(),
                "waitMillis" to snapshot.waitMillis.toDouble(),
                "accessMillis" to snapshot.accessMillis.toDouble(),
            ),
            "used" to snapshot.used,
            "actions" to mapOf(
                "request" to snapshot.canRequest,
                "confirm" to snapshot.canConfirm,
                "cancel" to snapshot.canCancel,
            ),
        )
}
