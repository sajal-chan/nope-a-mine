package com.morningblocker.history

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [HistoryEvent::class], version = 1, exportSchema = true)
internal abstract class HistoryDatabase : RoomDatabase() {
    protected abstract fun historyDao(): HistoryDao

    fun store() = HistoryStore(historyDao())

    companion object {
        fun open(context: Context, name: String = "morning-blocker-history.db"): HistoryDatabase =
            Room.databaseBuilder<HistoryDatabase>(context.applicationContext, name).build()
    }
}

@Dao
internal interface HistoryDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(event: HistoryEvent): Long

    @Query(
        """
        SELECT * FROM history_events
        ORDER BY occurredAtEpochMillis DESC, eventId DESC
        LIMIT :limit
        """,
    )
    suspend fun newest(limit: Int): List<HistoryEvent>

    @Query(
        """
        SELECT * FROM history_events
        WHERE occurredAtEpochMillis <= :occurredAt
          AND (occurredAtEpochMillis < :occurredAt OR eventId < :eventId)
        ORDER BY occurredAtEpochMillis DESC, eventId DESC
        LIMIT :limit
        """,
    )
    suspend fun before(occurredAt: Long, eventId: String, limit: Int): List<HistoryEvent>
}

internal data class HistoryCursor(val occurredAtEpochMillis: Long, val eventId: String)

internal data class HistoryPage(val events: List<HistoryEvent>, val next: HistoryCursor?)

/** Room executes these suspending operations off the caller's looper. Storage exceptions propagate. */
internal class HistoryStore(private val dao: HistoryDao) {
    /** Returns true on insert and false if the event ID already exists. */
    suspend fun append(event: HistoryEvent): Boolean = dao.insert(event) != -1L

    suspend fun recent(limit: Int, before: HistoryCursor? = null): HistoryPage {
        require(limit in 1..50) { "History page size must be between 1 and 50" }
        val rows = if (before == null) {
            dao.newest(limit + 1)
        } else {
            dao.before(before.occurredAtEpochMillis, before.eventId, limit + 1)
        }
        val events = rows.take(limit)
        val next = events.lastOrNull()?.takeIf { rows.size > limit }?.let {
            HistoryCursor(it.occurredAtEpochMillis, it.eventId)
        }
        return HistoryPage(events, next)
    }
}
