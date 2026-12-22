package com.morningblocker.history

import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.ReadableType
import com.morningblocker.blocking.SupportedApps

internal class HistoryReadAccess(private val store: HistoryStore) {
    suspend fun read(limit: Double, before: ReadableMap?): Map<String, Any?> {
        require(limit in 1.0..50.0 && limit % 1 == 0.0) { "History page size must be an integer between 1 and 50" }
        val cursor = before?.let(::readCursor)
        val page = store.recent(limit.toInt(), cursor)
        return mapOf(
            "events" to page.events.map { event ->
                mapOf(
                    "eventId" to event.eventId,
                    "type" to event.type.name,
                    "sessionId" to event.sessionId,
                    "occurredAtEpochMillis" to event.occurredAtEpochMillis.toDouble(),
                    "observedAtEpochMillis" to event.observedAtEpochMillis.toDouble(),
                    "packageName" to event.packageName,
                    "appLabel" to event.packageName?.let(SupportedApps.labels::get),
                )
            },
            "next" to page.next?.let {
                mapOf(
                    "occurredAtEpochMillis" to it.occurredAtEpochMillis.toDouble(),
                    "eventId" to it.eventId,
                )
            },
        )
    }

    private fun readCursor(before: ReadableMap): HistoryCursor {
        require(before.hasKey("occurredAtEpochMillis") && before.getType("occurredAtEpochMillis") == ReadableType.Number &&
            before.hasKey("eventId") && before.getType("eventId") == ReadableType.String) { "Invalid history cursor" }
        val time = before.getDouble("occurredAtEpochMillis")
        val id = before.getString("eventId")
        require(time in -MAX_DATE_MILLIS..MAX_DATE_MILLIS && time % 1 == 0.0 && !id.isNullOrBlank()) {
            "Invalid history cursor"
        }
        return HistoryCursor(time.toLong(), id)
    }

    private companion object {
        const val MAX_DATE_MILLIS = 8_640_000_000_000_000.0
    }
}
