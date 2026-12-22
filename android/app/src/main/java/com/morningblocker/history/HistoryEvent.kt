package com.morningblocker.history

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

// Room stores these names. Keep them stable across versions.
internal enum class HistoryEventType {
    SESSION_STARTED,
    SESSION_COMPLETED,
    APP_ENTRY_ATTEMPT,
    EMERGENCY_REQUESTED,
    EMERGENCY_COMPLETED,
    EMERGENCY_CANCELLED,
    PERMISSION_INTERRUPTED,
    PERMISSION_DISABLED,
    PERMISSION_RECOVERED,
}

@Entity(
    tableName = "history_events",
    indices = [Index(value = ["occurredAtEpochMillis", "eventId"], orders = [Index.Order.DESC, Index.Order.DESC])],
)
internal data class HistoryEvent(
    @PrimaryKey val eventId: String,
    val type: HistoryEventType,
    val sessionId: String?,
    val occurredAtEpochMillis: Long,
    val observedAtEpochMillis: Long,
    val packageName: String?,
) {
    companion object {
        fun sessionStarted(sessionId: String, occurredAt: Long, observedAt: Long) =
            sessionTransition(HistoryEventType.SESSION_STARTED, sessionId, occurredAt, observedAt)

        fun sessionCompleted(sessionId: String, occurredAt: Long, observedAt: Long) =
            sessionTransition(HistoryEventType.SESSION_COMPLETED, sessionId, occurredAt, observedAt)

        fun observed(
            type: HistoryEventType,
            sessionId: String?,
            observedAt: Long,
            packageName: String? = null,
        ): HistoryEvent {
            require(type != HistoryEventType.SESSION_STARTED && type != HistoryEventType.SESSION_COMPLETED)
            require(sessionId != null || type in setOf(
                HistoryEventType.PERMISSION_INTERRUPTED,
                HistoryEventType.PERMISSION_DISABLED,
                HistoryEventType.PERMISSION_RECOVERED,
            ))
            require(type != HistoryEventType.APP_ENTRY_ATTEMPT || !packageName.isNullOrBlank())
            return HistoryEvent("observation:${UUID.randomUUID()}", type, sessionId, observedAt, observedAt, packageName)
        }

        private fun sessionTransition(
            type: HistoryEventType,
            sessionId: String,
            occurredAt: Long,
            observedAt: Long,
        ): HistoryEvent {
            require(sessionId.isNotBlank())
            return HistoryEvent("session:${type.name}:$sessionId", type, sessionId, occurredAt, observedAt, null)
        }
    }
}

/** Call serially with distinct foreground evidence, including observed non-target apps. */
internal class HistoryEntryTracker {
    private var lastForeground: Pair<String, String>? = null

    fun noteForeground(packageName: String?) {
        if (!packageName.isNullOrBlank() && lastForeground?.second != packageName) reset()
    }

    fun noteAllowedEntry(sessionId: String, packageName: String) {
        lastForeground = sessionId to packageName
    }

    fun reset() {
        lastForeground = null
    }

    fun observe(sessionId: String, packageName: String, selected: Boolean, observedAt: Long): HistoryEvent? {
        val foreground = sessionId to packageName
        if (lastForeground == foreground) return null
        lastForeground = foreground
        if (!selected) return null
        return HistoryEvent.observed(HistoryEventType.APP_ENTRY_ATTEMPT, sessionId, observedAt, packageName)
    }
}
