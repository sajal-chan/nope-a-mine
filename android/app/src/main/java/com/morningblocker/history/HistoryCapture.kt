package com.morningblocker.history

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

internal class HistoryDelivery(
    private val journal: HistoryJournal,
    private val append: suspend (HistoryEvent) -> Boolean,
) {
    suspend fun drainBatch(): Int {
        val events = journal.pending(16)
        for (event in events) {
            append(event)
            journal.acknowledge(event.eventId)
        }
        return events.size
    }
}

/** Application lifetime worker. Observational attempts never write to the policy store. */
internal class HistoryCapture(journal: HistoryJournal, openStore: () -> HistoryStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val attempts = Channel<HistoryEvent>(capacity = 64)
    private val store by lazy(openStore)
    private val delivery = HistoryDelivery(journal) { store.append(it) }

    init {
        scope.launch {
            journal.pendingChanges.retryWhen { error, _ ->
                if (error !is Exception || error is CancellationException) return@retryWhen false
                reportHistoryFailure("Reading pending history", error)
                delay(MAX_RETRY_MILLIS)
                true
            }.collect { pending ->
                if (pending.isNotEmpty()) {
                    while (retry("Delivering session history", delivery::drainBatch) > 0) yield()
                }
            }
        }
        scope.launch {
            for (attempt in attempts) {
                retry("Writing blocked-app history") { store.append(attempt) }
            }
        }
    }

    fun recordAttempt(event: HistoryEvent) {
        if (attempts.trySend(event).isFailure) {
            Log.w("MorningBlockerHistory", "Blocked-app history queue is full")
        }
    }

    private suspend fun <T> retry(operation: String, work: suspend () -> T): T {
        var waitMillis = 250L
        while (true) {
            try {
                return work()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                reportHistoryFailure(operation, error)
                delay(waitMillis)
                waitMillis = (waitMillis * 2).coerceAtMost(MAX_RETRY_MILLIS)
            }
        }
    }

    private companion object {
        const val MAX_RETRY_MILLIS = 30_000L
    }
}

internal fun reportHistoryFailure(operation: String, error: Exception) {
    Log.e("MorningBlockerHistory", "$operation failed: ${error.javaClass.simpleName}")
}
