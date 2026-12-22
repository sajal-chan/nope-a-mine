package com.morningblocker.history

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.facebook.react.bridge.JavaOnlyMap
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class HistoryDatabaseTest {
    private val context = RuntimeEnvironment.getApplication()
    private val databaseName = "history-test.db"

    @After
    fun deleteDatabase() {
        context.deleteDatabase(databaseName)
    }

    @Test
    fun retriesAfterReopenPreserveTheOriginalEvent() = runBlocking {
        val original = HistoryEvent.sessionCompleted("session-1", 100, 500)
        withHistory { history ->
            assertTrue(history.append(original))
        }
        withHistory { history ->
            assertEquals(false, history.append(original.copy(observedAtEpochMillis = 800)))
            assertEquals(listOf(original), history.recent(10).events)
        }
    }

    @Test
    fun pagesAreBoundedAndOrderedByOccurrenceThenIdentityAcrossReopen() = runBlocking {
        val older = HistoryEvent.sessionStarted("session-0", 10, 999)
        val first = HistoryEvent.sessionCompleted("session-1", 100, 150)
        val second = HistoryEvent.sessionCompleted("session-2", 100, 100)
        val cursor = withHistory { history ->
            listOf(older, first, second).forEach { history.append(it) }
            val page = history.recent(1)
            assertEquals(listOf(second), page.events)
            requireNotNull(page.next)
        }
        withHistory { history ->
            val remaining = history.recent(2, cursor)
            assertEquals(listOf(first, older), remaining.events)
            assertNull(remaining.next)
            expectFailure<IllegalArgumentException> { history.recent(0) }
            expectFailure<IllegalArgumentException> { history.recent(51) }
        }
    }

    @Test
    fun historyBridgeKeepsTiesInOrderAndBoundsEachPage() = runBlocking {
        withHistory { history ->
            val entries = (1..54).map { index ->
                HistoryEvent(
                    "attempt:" + index.toString().padStart(2, '0'),
                    HistoryEventType.APP_ENTRY_ATTEMPT,
                    "2026-12-22",
                    100,
                    200,
                    "com.instagram.android",
                )
            }
            entries.forEach { history.append(it) }
            val access = HistoryReadAccess(history)
            val first = access.read(50.0, null)
            val events = first["events"] as List<*>
            assertEquals(50, events.size)
            assertEquals(
                mapOf(
                    "eventId" to "attempt:54", "type" to "APP_ENTRY_ATTEMPT",
                    "sessionId" to "2026-12-22", "occurredAtEpochMillis" to 100.0,
                    "observedAtEpochMillis" to 200.0, "packageName" to "com.instagram.android",
                    "appLabel" to "Instagram",
                ),
                events.first(),
            )
            assertEquals(mapOf("occurredAtEpochMillis" to 100.0, "eventId" to "attempt:05"), first["next"])
            val next = access.read(50.0, JavaOnlyMap.of("occurredAtEpochMillis", 100.0, "eventId", "attempt:05"))
            assertEquals(listOf("attempt:04", "attempt:03", "attempt:02", "attempt:01"),
                (next["events"] as List<*>).map { (it as Map<*, *>)["eventId"] })
            assertNull(next["next"])
        }
    }

    @Test
    fun historyBridgeRejectsInvalidInputAndPropagatesRoomReadFailures() = runBlocking {
        withHistory { history ->
            val access = HistoryReadAccess(history)
            assertEquals(mapOf("events" to emptyList<Any>(), "next" to null), access.read(20.0, null))
            expectFailure<IllegalArgumentException> { access.read(0.0, null) }
            expectFailure<IllegalArgumentException> { access.read(51.0, null) }
            expectFailure<IllegalArgumentException> { access.read(5.5, null) }
            expectFailure<IllegalArgumentException> { access.read(1.0, JavaOnlyMap.of("eventId", "partial")) }
            expectFailure<IllegalArgumentException> {
                access.read(1.0, JavaOnlyMap.of("occurredAtEpochMillis", Double.NaN, "eventId", "bad"))
            }
        }
        setDatabaseVersion(2)
        withHistory { history ->
            expectFailure<IllegalStateException> { HistoryReadAccess(history).read(20.0, null) }
        }
    }

    @Test
    fun unsupportedSchemaVersionReportsFailureAndPreservesStoredRows() = runBlocking {
        val original = HistoryEvent.sessionStarted("session-1", 100, 100)
        withHistory { history ->
            history.append(original)
        }
        setDatabaseVersion(2)
        withHistory { history ->
            expectFailure<IllegalStateException> { history.recent(10) }
            expectFailure<IllegalStateException> {
                history.append(HistoryEvent.sessionStarted("session-2", 200, 200))
            }
        }
        setDatabaseVersion(1)
        withHistory { history ->
            assertEquals(listOf(original), history.recent(10).events)
        }
    }

    private suspend fun <T> withHistory(action: suspend (HistoryStore) -> T): T {
        val database = HistoryDatabase.open(context, databaseName)
        try {
            return action(database.store())
        } finally {
            database.close()
        }
    }

    private fun setDatabaseVersion(version: Int) {
        SQLiteDatabase.openDatabase(
            context.getDatabasePath(databaseName).path,
            null,
            SQLiteDatabase.OPEN_READWRITE,
        ).use { it.version = version }
    }

    private suspend inline fun <reified T : Exception> expectFailure(action: () -> Unit) {
        try {
            action()
        } catch (failure: Exception) {
            if (failure is T) return
            throw failure
        }
        throw AssertionError("Expected ${T::class.simpleName}")
    }
}
