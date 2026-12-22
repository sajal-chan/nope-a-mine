package com.morningblocker.emergency

import androidx.datastore.core.DataStore
import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.*
import com.morningblocker.history.HistoryEvent
import com.morningblocker.history.HistoryEventType
import com.morningblocker.history.enqueue
import java.io.IOException

/** All commands, context sampling, recovery, and usage updates are serialized in one store. */
internal data class EmergencySample(
    val sessionId: String?,
    val clock: OverrideClock,
    val remainingMillis: Long,
    val observedAt: Long = System.currentTimeMillis(),
)

internal fun interface EmergencySampleProvider {
    suspend fun read(): EmergencySample
}

class InvalidEmergencyTransitionException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

class EmergencyRepository private constructor(
    private val store: DataStore<Preferences>,
    private val sample: EmergencySampleProvider,
) {
    constructor(store: DataStore<Preferences>, context: suspend () -> EmergencyContext) :
        this(store, EmergencySampleProvider {
            val current = context()
            EmergencySample(current.sessionId, current.clock, current.sessionRemainingMillis)
        })

    suspend fun status(): EmergencyState = requireNotNull(execute(Command.STATUS))
    suspend fun request(): EmergencyState = requireNotNull(execute(Command.REQUEST))
    suspend fun confirm(): EmergencyState = requireNotNull(execute(Command.CONFIRM))
    suspend fun cancel(): EmergencyState = requireNotNull(execute(Command.CANCEL))

    internal suspend fun trustedStatus(): EmergencyState? = execute(Command.STATUS)
    internal suspend fun trustedRequest(guard: (EmergencySample, EmergencyState) -> Unit = { _, _ -> }): EmergencyState? = execute(Command.REQUEST, guard)
    internal suspend fun trustedConfirm(guard: (EmergencySample, EmergencyState) -> Unit = { _, _ -> }): EmergencyState? = execute(Command.CONFIRM, guard)
    internal suspend fun trustedCancel(guard: (EmergencySample, EmergencyState) -> Unit = { _, _ -> }): EmergencyState? = execute(Command.CANCEL, guard)

    /** Persist a stricter context observed after a bridge operation's store transaction. */
    internal suspend fun reconcileObserved(observed: EmergencySample): EmergencyState? {
        val updated = store.edit { preferences ->
            val record = decode(preferences)
            val saved = record.state ?: return@edit
            if (observed.sessionId != null && observed.sessionId != saved.sessionId) return@edit
            val context = EmergencyContext(
                saved.sessionId, observed.clock,
                if (observed.sessionId == saved.sessionId) observed.remainingMillis else 0,
            )
            val next = EmergencyAccess.advance(saved, context)
            encode(preferences, next, record.usedSessions)
        }
        return decode(updated).state
    }

    private enum class Command { STATUS, REQUEST, CONFIRM, CANCEL }
    private data class Record(val state: EmergencyState?, val usedSessions: Set<String>)

    private suspend fun execute(command: Command, commandGuard: (EmergencySample, EmergencyState) -> Unit = { _, _ -> }): EmergencyState? {
        var currentCommand = command
        repeat(4) {
            var rejection: IllegalStateException? = null
            val updated = store.edit { preferences ->
                val record = decode(preferences)
                val current = sample.read()
                val sessionId = current.sessionId ?: record.state?.sessionId
                if (sessionId == null) {
                    if (currentCommand != Command.STATUS && currentCommand != Command.CANCEL) {
                        rejection = InvalidEmergencyTransitionException("No active morning restriction")
                    }
                    return@edit
                }
                val effective = EmergencyContext(
                    sessionId, current.clock,
                    if (current.sessionId == null) 0 else current.remainingMillis,
                )
                val saved = record.state?.takeIf { it.sessionId == sessionId }
                    ?: EmergencyState(
                        sessionId, current.clock.bootCount, current.clock.elapsedRealtimeMillis,
                        used = sessionId in record.usedSessions,
                    )
                val recovered = EmergencyAccess.advance(saved, effective)
                if (currentCommand != Command.STATUS) commandGuard(current, recovered)
                rejection = null
                val next = try {
                    when (currentCommand) {
                        Command.STATUS -> recovered
                        Command.REQUEST -> EmergencyAccess.request(recovered, effective)
                        Command.CONFIRM -> EmergencyAccess.confirm(recovered, effective)
                        Command.CANCEL -> EmergencyAccess.cancel(recovered, effective)
                    }
                } catch (error: IllegalStateException) {
                    rejection = InvalidEmergencyTransitionException(error.message ?: "Invalid emergency transition", error)
                    recovered
                }
                val used = if (next.used) record.usedSessions + next.sessionId else record.usedSessions
                encode(preferences, next, used)
                if (recovered.phase != next.phase) {
                    val eventType = when (currentCommand) {
                        Command.REQUEST -> HistoryEventType.EMERGENCY_REQUESTED
                        Command.CONFIRM -> HistoryEventType.EMERGENCY_COMPLETED
                        Command.CANCEL -> HistoryEventType.EMERGENCY_CANCELLED
                        Command.STATUS -> null
                    }
                    eventType?.let {
                        preferences.enqueue(HistoryEvent.observed(it, next.sessionId, current.observedAt))
                    }
                }
            }
            rejection?.let { throw it }
            val result = decode(updated).state ?: return null
            if (result.phase != EmergencyPhase.OVERRIDE_ACTIVE) return result
            val fresh = sample.read()
            val freshContext = EmergencyContext(
                result.sessionId, fresh.clock,
                if (fresh.sessionId == result.sessionId) fresh.remainingMillis else 0,
            )
            val checked = EmergencyAccess.advance(result, freshContext)
            if (fresh.sessionId == result.sessionId &&
                checked.phase == EmergencyPhase.OVERRIDE_ACTIVE &&
                checked.unlockUntilElapsedMillis == result.unlockUntilElapsedMillis) return checked
            // Preserve the stricter observation before sampling again. Another command may
            // have replaced this record while the post-write sample was being obtained.
            store.edit { preferences ->
                val record = decode(preferences)
                val saved = record.state
                if (saved != null && saved.sessionId == result.sessionId &&
                    saved.bootCount == result.bootCount && saved.phase == EmergencyPhase.OVERRIDE_ACTIVE &&
                    saved.unlockUntilElapsedMillis!! <= result.unlockUntilElapsedMillis!!) {
                    val observed = if (checked.phase != EmergencyPhase.OVERRIDE_ACTIVE) {
                        checked.copy(
                            lastElapsedMillis = if (checked.bootCount == saved.bootCount)
                                maxOf(checked.lastElapsedMillis, saved.lastElapsedMillis) else checked.lastElapsedMillis,
                        )
                    } else {
                        val elapsed = maxOf(saved.lastElapsedMillis, checked.lastElapsedMillis)
                        val deadline = minOf(saved.unlockUntilElapsedMillis, checked.unlockUntilElapsedMillis!!)
                        if (deadline <= elapsed) saved.copy(
                            lastElapsedMillis = elapsed,
                            phase = EmergencyPhase.BLOCKING,
                            unlockUntilElapsedMillis = null,
                        ) else saved.copy(lastElapsedMillis = elapsed, unlockUntilElapsedMillis = deadline)
                    }
                    encode(preferences, observed, record.usedSessions)
                }
            }
            currentCommand = Command.STATUS
        }
        throw IOException("Emergency context did not stabilize")
    }

    private fun decode(preferences: Preferences): Record {
        if (preferences.asMap().isEmpty()) return Record(null, emptySet())
        return try {
            val schema = requireNotNull(preferences[SCHEMA]) { "Missing emergency schema" }
            if (schema != CURRENT_SCHEMA) throw IOException("Unsupported emergency schema: $schema")
            val state = EmergencyState(
                sessionId = requireNotNull(preferences[SESSION]) { "Missing emergency session" },
                bootCount = requireNotNull(preferences[BOOT]) { "Missing boot identity" },
                lastElapsedMillis = requireNotNull(preferences[ELAPSED]) { "Missing elapsed anchor" },
                phase = EmergencyPhase.valueOf(requireNotNull(preferences[PHASE]) { "Missing phase" }),
                used = requireNotNull(preferences[USED]) { "Missing usage flag" },
                readyAtElapsedMillis = preferences[READY],
                unlockUntilElapsedMillis = preferences[UNTIL],
            )
            val used = requireNotNull(preferences[USED_SESSIONS]) { "Missing consumed-session ledger" }
            require(used.all { it.isNotBlank() }) { "Invalid consumed-session identity" }
            require(state.used == (state.sessionId in used)) { "Emergency usage flag and ledger disagree" }
            Record(state, used)
        } catch (error: RuntimeException) {
            throw CorruptionException("Saved emergency-access state is invalid", error)
        }
    }

    private fun encode(preferences: MutablePreferences, state: EmergencyState, usedSessions: Set<String>) {
        preferences[SCHEMA] = CURRENT_SCHEMA
        preferences[SESSION] = state.sessionId
        preferences[BOOT] = state.bootCount
        preferences[ELAPSED] = state.lastElapsedMillis
        preferences[PHASE] = state.phase.name
        preferences[USED] = state.used
        preferences[USED_SESSIONS] = usedSessions
        state.readyAtElapsedMillis?.let { preferences[READY] = it } ?: preferences.remove(READY)
        state.unlockUntilElapsedMillis?.let { preferences[UNTIL] = it } ?: preferences.remove(UNTIL)
    }

    companion object {
        internal fun trusted(store: DataStore<Preferences>, provider: EmergencySampleProvider): EmergencyRepository =
            EmergencyRepository(store, provider)
        const val CURRENT_SCHEMA = 1
        val SCHEMA = intPreferencesKey("override_schema")
        val SESSION = stringPreferencesKey("override_session")
        val BOOT = intPreferencesKey("override_boot_count")
        val ELAPSED = longPreferencesKey("override_last_elapsed")
        val PHASE = stringPreferencesKey("override_phase")
        val USED = booleanPreferencesKey("override_used")
        val READY = longPreferencesKey("override_ready_at")
        val UNTIL = longPreferencesKey("override_until")
        val USED_SESSIONS = stringSetPreferencesKey("override_used_sessions")
    }
}
