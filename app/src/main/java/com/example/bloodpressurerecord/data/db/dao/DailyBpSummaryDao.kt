package com.example.bloodpressurerecord.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.example.bloodpressurerecord.data.db.entity.DailyBpSummaryEntity
import com.example.bloodpressurerecord.data.db.entity.SummaryMetaEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface DailyBpSummaryDao {
    @Query("SELECT value FROM summary_meta WHERE key = :key")
    suspend fun getMeta(key: String): String?

    @Query("SELECT value FROM summary_meta WHERE key = :key")
    fun observeMeta(key: String): Flow<String?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMeta(meta: SummaryMetaEntity)

    @Query("SELECT * FROM daily_bp_summary WHERE epochDay = :epochDay")
    suspend fun getSummaryForDay(epochDay: Long): DailyBpSummaryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSummary(summary: DailyBpSummaryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSummaries(summaries: List<DailyBpSummaryEntity>)

    @Query("DELETE FROM daily_bp_summary WHERE epochDay = :epochDay")
    suspend fun deleteSummaryForDay(epochDay: Long)

    @Query("DELETE FROM daily_bp_summary")
    suspend fun deleteAllSummaries()

    @Query(
        """
        SELECT epochDay
        FROM daily_bp_summary
        WHERE epochDay >= :startEpochDay AND epochDay <= :endEpochDayInclusive
        ORDER BY epochDay DESC
        LIMIT :limit
        """
    )
    fun observeRecentSummaryDays(
        startEpochDay: Long,
        endEpochDayInclusive: Long,
        limit: Int
    ): Flow<List<Long>>

    @Query(
        """
        SELECT *
        FROM daily_bp_summary
        WHERE epochDay >= :startEpochDay AND epochDay <= :endEpochDayInclusive
        ORDER BY epochDay ASC
        """
    )
    fun observeSummariesInDayRange(
        startEpochDay: Long,
        endEpochDayInclusive: Long
    ): Flow<List<DailyBpSummaryEntity>>

    @Query(
        """
        SELECT *
        FROM daily_bp_summary
        WHERE epochDay >= :startEpochDay AND epochDay <= :endEpochDayInclusive
        ORDER BY epochDay ASC
        """
    )
    suspend fun getSummariesInDayRange(
        startEpochDay: Long,
        endEpochDayInclusive: Long
    ): List<DailyBpSummaryEntity>

    @Query("SELECT * FROM daily_bp_summary ORDER BY epochDay ASC")
    fun observeAllSummaries(): Flow<List<DailyBpSummaryEntity>>

    @Query("SELECT * FROM daily_bp_summary ORDER BY epochDay ASC")
    suspend fun getAllSummaries(): List<DailyBpSummaryEntity>
}
