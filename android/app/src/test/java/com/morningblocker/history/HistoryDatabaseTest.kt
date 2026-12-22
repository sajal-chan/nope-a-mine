package com.morningblocker.history

import android.app.Application
import android.database.sqlite.SQLiteDatabase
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
