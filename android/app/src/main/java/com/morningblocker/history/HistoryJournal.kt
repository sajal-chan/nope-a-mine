package com.morningblocker.history

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.morningblocker.scheduling.ClockReading
import com.morningblocker.scheduling.RestrictionSession
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONObject

private const val EVENT_PREFIX = "history_pending:"
private const val PERMISSION_EVENT_PREFIX = "permission:"
private val observedSession = stringPreferencesKey("history_observed_session")
private val completedSession = stringPreferencesKey("history_completed_session")
private val lastPermissionObservation = stringPreferencesKey("history_permission_observation")

internal enum class PermissionObservation { CONNECTED, DISCONNECTED, DISABLED }

internal fun Preferences.isEmptyApartFromPermissionHistory(): Boolean =
    asMap().keys.all { it == lastPermissionObservation || it.name.startsWith(EVENT_PREFIX + PERMISSION_EVENT_PREFIX) }

/** Called in the policy transaction while the previous frozen session is still available. */
internal fun recordSessionHistory(
    preferences: MutablePreferences,
    previous: RestrictionSession?,
    resolved: RestrictionSession?,
    now: ClockReading,
) {
    val local = now.instant.atZone(now.zone).toLocalDateTime()
    val observedAt = now.instant.toEpochMilli()
    if (previous != null && preferences[observedSession] == previous.identity &&
        preferences[completedSession] != previous.identity && !local.isBefore(previous.window.endsAt)
    ) {
        val endsAt = previous.window.endsAt.atZone(now.zone).toInstant().toEpochMilli()
        preferences.enqueue(HistoryEvent.sessionCompleted(previous.identity, endsAt, observedAt))
        preferences[completedSession] = previous.identity
    }
    if (resolved != null && preferences[observedSession] != resolved.identity &&
        !local.isBefore(resolved.window.startsAt) && local.isBefore(resolved.window.endsAt)
    ) {
        // The first in-window observation is the earliest activation we can attest to.
        preferences.enqueue(HistoryEvent.sessionStarted(resolved.identity, observedAt, observedAt))
        preferences[observedSession] = resolved.identity
    }
}

/** Delivers committed history intents from one owning DataStore. */
internal class HistoryJournal(private val store: DataStore<Preferences>) {
    val pendingChanges = store.data.map { preferences ->
        preferences.asMap().keys.filter { it.name.startsWith(EVENT_PREFIX) }.toSet()
    }.distinctUntilChanged()

    suspend fun pending(limit: Int): List<HistoryEvent> =
        store.data.first().asMap().asSequence()
            .filter { it.key.name.startsWith(EVENT_PREFIX) }
            .take(limit)
            .map { (key, value) -> decodeEvent(key.name.removePrefix(EVENT_PREFIX), value as String) }
            .toList()

    suspend fun observePermission(observation: PermissionObservation, observedAt: Long) {
        store.edit { preferences ->
            val previous = preferences[lastPermissionObservation]
            if (previous == observation.name) return@edit
            val eventType = when (observation) {
                PermissionObservation.CONNECTED -> previous?.let { HistoryEventType.PERMISSION_RECOVERED }
                PermissionObservation.DISCONNECTED -> HistoryEventType.PERMISSION_INTERRUPTED
                PermissionObservation.DISABLED -> HistoryEventType.PERMISSION_DISABLED
            }
            eventType?.let {
                val event = HistoryEvent.observed(it, null, observedAt)
                preferences.enqueue(event.copy(eventId = PERMISSION_EVENT_PREFIX + event.eventId))
            }
            preferences[lastPermissionObservation] = observation.name
        }
    }

    suspend fun acknowledge(eventId: String) {
        store.edit { it.remove(eventKey(eventId)) }
    }
}

private fun eventKey(eventId: String) = stringPreferencesKey(EVENT_PREFIX + eventId)

internal fun MutablePreferences.enqueue(event: HistoryEvent) {
    val key = eventKey(event.eventId)
    if (contains(key)) return
    this[key] = JSONObject()
        .put("type", event.type.name)
        .put("sessionId", event.sessionId)
        .put("occurredAt", event.occurredAtEpochMillis)
        .put("observedAt", event.observedAtEpochMillis)
        .put("packageName", event.packageName)
        .toString()
}

private fun decodeEvent(eventId: String, value: String): HistoryEvent {
    val data = JSONObject(value)
    return HistoryEvent(
        eventId,
        HistoryEventType.valueOf(data.getString("type")),
        if (data.has("sessionId")) data.getString("sessionId") else null,
        data.getLong("occurredAt"),
        data.getLong("observedAt"),
        if (data.has("packageName")) data.getString("packageName") else null,
    )
}
