package com.example.bloodpressurerecord.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.example.bloodpressurerecord.data.db.entity.MeasurementReadingEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementSessionEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementSessionWithReadings
import kotlinx.coroutines.flow.Flow

data class TrendPointRow(
    val id: String,
    val measuredAt: Long,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val avgPulse: Int?,
    val category: String,
    val containsHighRiskReading: Boolean
)

data class CalendarSessionSummaryRow(
    val measuredAt: Long,
    val noteSummary: String?,
    val containsHighRiskReading: Boolean
)

data class SessionSummaryRow(
    val id: String,
    val measuredAt: Long,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val avgPulse: Int?,
    val category: String,
    val scene: String,
    val noteSummary: String?,
    val containsHighRiskReading: Boolean
)

data class NoteSearchResultRow(
    val id: String,
    val measuredAt: Long,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val note: String?,
    val symptomNote: String?,
    val factorNote: String?
)

data class LatestSessionSummaryRow(
    val id: String,
    val measuredAt: Long,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val category: String,
    val containsHighRiskReading: Boolean
)

data class PeriodStatisticsRow(
    val recordCount: Int,
    val averageSystolic: Double?,
    val averageDiastolic: Double?,
    val averagePulse: Double?,
    val highestSystolic: Int?,
    val highestDiastolic: Int?,
    val lowestSystolic: Int?,
    val lowestDiastolic: Int?,
    val highRiskCount: Int
)

data class TargetRateStatsRow(
    val totalCount: Int,
    val metCount: Int
)

data class DailySummarySessionRow(
    val id: String,
    val measuredAt: Long,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val avgPulse: Int?,
    val category: String,
    val containsHighRiskReading: Boolean,
    val hasNote: Boolean
)

private const val NOTE_SUMMARY_SQL = "NULLIF(SUBSTR(" +
    "COALESCE(' · ' || NULLIF(TRIM(symptomNote), ''), '') || " +
    "COALESCE(' · ' || NULLIF(TRIM(factorNote), ''), '') || " +
    "COALESCE(' · ' || NULLIF(TRIM(note), ''), ''), 4, 40), '')"

@Dao
interface MeasurementSessionDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSession(session: MeasurementSessionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSessionIfAbsent(session: MeasurementSessionEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSessions(sessions: List<MeasurementSessionEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertReadings(readings: List<MeasurementReadingEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertReadingsStrict(readings: List<MeasurementReadingEntity>)

    @Update
    suspend fun updateSessionEntity(session: MeasurementSessionEntity): Int

    @Transaction
    suspend fun insertSessionWithReadings(
        session: MeasurementSessionEntity,
        readings: List<MeasurementReadingEntity>
    ) {
        insertSession(session)
        insertReadings(readings)
    }

    @Transaction
    @Query("SELECT * FROM measurement_sessions WHERE id = :sessionId")
    suspend fun getSessionWithReadings(sessionId: String): MeasurementSessionWithReadings?

    @Transaction
    @Query("SELECT * FROM measurement_sessions WHERE id = :sessionId")
    fun observeSessionWithReadings(sessionId: String): Flow<MeasurementSessionWithReadings?>

    @Query(
        """
        SELECT id, measuredAt, avgSystolic, avgDiastolic, category,
               highRiskAlertTriggered AS containsHighRiskReading
        FROM measurement_sessions
        ORDER BY measuredAt DESC, id ASC
        LIMIT 1
        """
    )
    fun observeLatestSessionSummary(): Flow<LatestSessionSummaryRow?>

    @Transaction
    @Query("SELECT * FROM measurement_sessions ORDER BY measuredAt DESC, id ASC LIMIT 1")
    fun observeLatestSessionWithReadings(): Flow<MeasurementSessionWithReadings?>

    @Transaction
    @Query("SELECT * FROM measurement_sessions ORDER BY measuredAt DESC")
    suspend fun getAllSessionsWithReadings(): List<MeasurementSessionWithReadings>

    // Keep all pages in one snapshot, including callers outside a repository transaction.
    @Transaction
    suspend fun forEachExportSession(consume: (MeasurementSessionWithReadings) -> Unit) {
        val batchSize = 256
        var page = getFirstSessionsPageAsc(batchSize)
        while (page.isNotEmpty()) {
            val readings = getReadingsForSessionIds(page.map { it.id }).groupBy { it.sessionId }
            for (session in page) {
                consume(MeasurementSessionWithReadings(session, readings[session.id].orEmpty()))
            }
            if (page.size < batchSize) break
            val last = page.last()
            page = getSessionsPageAfterAsc(last.measuredAt, last.id, batchSize)
        }
    }

    @Transaction
    @Query(
        """
        SELECT * FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        ORDER BY measuredAt DESC
        """
    )
    suspend fun getSessionsWithReadingsInRange(
        startInclusive: Long,
        endExclusive: Long
    ): List<MeasurementSessionWithReadings>

    @Query(
        """
        SELECT * FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        ORDER BY measuredAt DESC
        """
    )
    suspend fun getSessionsInRange(startInclusive: Long, endExclusive: Long): List<MeasurementSessionEntity>

    // Dashboard streaks need only timestamps, covered by the measuredAt index.
    @Query("""
        SELECT measuredAt FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        ORDER BY measuredAt ASC
    """)
    fun observeMeasurementTimes(startInclusive: Long, endExclusive: Long): Flow<List<Long>>

    @Query(
        """
        SELECT measuredAt,
               $NOTE_SUMMARY_SQL AS noteSummary,
               highRiskAlertTriggered AS containsHighRiskReading
        FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        ORDER BY measuredAt ASC
        """
    )
    fun observeCalendarSessionSummaries(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<List<CalendarSessionSummaryRow>>

    @Query(
        """
        SELECT id, measuredAt, avgSystolic, avgDiastolic, avgPulse, category,
               COALESCE(timePeriod, scene) AS scene,
               $NOTE_SUMMARY_SQL AS noteSummary,
               highRiskAlertTriggered AS containsHighRiskReading
        FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        ORDER BY measuredAt DESC, id ASC
        LIMIT :limit
        """
    )
    fun observeSessionSummariesInRange(
        startInclusive: Long,
        endExclusive: Long,
        limit: Int = Int.MAX_VALUE
    ): Flow<List<SessionSummaryRow>>

    @Query(
        """
        SELECT id, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote
        FROM measurement_sessions
        WHERE COALESCE(note, '') LIKE :pattern ESCAPE '\'
           OR COALESCE(symptomNote, '') LIKE :pattern ESCAPE '\'
           OR COALESCE(factorNote, '') LIKE :pattern ESCAPE '\'
        ORDER BY measuredAt DESC, id ASC
        """
    )
    fun observeNoteSearchResults(pattern: String): Flow<List<NoteSearchResultRow>>

    @Query(
        """
        SELECT COUNT(*) AS recordCount,
               AVG(avgSystolic) AS averageSystolic,
               AVG(avgDiastolic) AS averageDiastolic,
               AVG(avgPulse) AS averagePulse,
               MAX(avgSystolic) AS highestSystolic,
               MAX(avgDiastolic) AS highestDiastolic,
               MIN(avgSystolic) AS lowestSystolic,
               MIN(avgDiastolic) AS lowestDiastolic,
               COALESCE(SUM(CASE WHEN highRiskAlertTriggered = 1 THEN 1 ELSE 0 END), 0)
                   AS highRiskCount
        FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        """
    )
    fun observePeriodStatistics(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<PeriodStatisticsRow>

    @Query("SELECT id FROM measurement_sessions")
    suspend fun getAllSessionIds(): List<String>

    @Query("SELECT id FROM measurement_sessions WHERE id IN (:sessionIds)")
    suspend fun getExistingSessionIds(sessionIds: List<String>): List<String>

    @Query(
        """
        SELECT id, measuredAt, avgSystolic, avgDiastolic, avgPulse, category,
               highRiskAlertTriggered AS containsHighRiskReading
        FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        ORDER BY measuredAt ASC, id DESC
        """
    )
    fun observeTrendPoints(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<List<TrendPointRow>>

    @Query(
        """
        SELECT id, measuredAt, avgSystolic, avgDiastolic, avgPulse, category,
               highRiskAlertTriggered AS containsHighRiskReading
        FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        ORDER BY measuredAt ASC, id DESC
        """
    )
    suspend fun getTrendPoints(
        startInclusive: Long,
        endExclusive: Long
    ): List<TrendPointRow>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM measurement_sessions
            WHERE measuredAt >= :start AND measuredAt < :end LIMIT 1 OFFSET :threshold)
    """)
    suspend fun exceedsWindow(start: Long, end: Long, threshold: Int): Boolean

    @Query(
        """
        SELECT COUNT(*) AS totalCount,
               COALESCE(SUM(CASE WHEN avgSystolic >= 90 AND avgSystolic < :targetSystolic
                                  AND avgDiastolic >= 60 AND avgDiastolic < :targetDiastolic
                                 THEN 1 ELSE 0 END), 0) AS metCount
        FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        """
    )
    fun observeTargetRateStats(
        startInclusive: Long,
        endExclusive: Long,
        targetSystolic: Int,
        targetDiastolic: Int
    ): Flow<TargetRateStatsRow>

    @Query(
        """
        SELECT COUNT(*) AS totalCount,
               COALESCE(SUM(CASE WHEN avgSystolic >= 90 AND avgSystolic < :targetSystolic
                                  AND avgDiastolic >= 60 AND avgDiastolic < :targetDiastolic
                                 THEN 1 ELSE 0 END), 0) AS metCount
        FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        """
    )
    suspend fun getTargetRateStats(
        startInclusive: Long,
        endExclusive: Long,
        targetSystolic: Int,
        targetDiastolic: Int
    ): TargetRateStatsRow

    @Query(
        """
        SELECT * FROM measurement_sessions
        ORDER BY measuredAt ASC, id DESC
        LIMIT :limit
        """
    )
    suspend fun getFirstSessionsPageAsc(limit: Int): List<MeasurementSessionEntity>

    @Query(
        """
        SELECT * FROM measurement_sessions
        WHERE measuredAt >= :afterMeasuredAt
          AND (measuredAt > :afterMeasuredAt OR id < :beforeId)
        ORDER BY measuredAt ASC, id DESC
        LIMIT :limit
        """
    )
    suspend fun getSessionsPageAfterAsc(
        afterMeasuredAt: Long,
        beforeId: String,
        limit: Int
    ): List<MeasurementSessionEntity>

    @Query(
        """
        SELECT * FROM measurement_readings
        WHERE sessionId IN (:sessionIds)
        ORDER BY sessionId ASC, orderIndex ASC
        """
    )
    suspend fun getReadingsForSessionIds(sessionIds: List<String>): List<MeasurementReadingEntity>

    @Query(
        """
        SELECT id, measuredAt, avgSystolic, avgDiastolic, avgPulse, category,
               highRiskAlertTriggered AS containsHighRiskReading,
               CASE WHEN $NOTE_SUMMARY_SQL IS NOT NULL THEN 1 ELSE 0 END AS hasNote
        FROM measurement_sessions
        WHERE measuredAt >= :startInclusive AND measuredAt < :endExclusive
        ORDER BY measuredAt ASC, id DESC
        """
    )
    suspend fun getDailySummaryInputsInRange(
        startInclusive: Long,
        endExclusive: Long
    ): List<DailySummarySessionRow>

    @Query(
        """
        SELECT id, measuredAt, avgSystolic, avgDiastolic, avgPulse, category,
               highRiskAlertTriggered AS containsHighRiskReading,
               CASE WHEN $NOTE_SUMMARY_SQL IS NOT NULL THEN 1 ELSE 0 END AS hasNote
        FROM measurement_sessions
        WHERE measuredAt >= :fromTime
          AND (:beforeId IS NULL OR measuredAt > :fromTime OR id < :beforeId)
        ORDER BY measuredAt ASC, id DESC
        LIMIT :limit
        """
    )
    suspend fun getDailySummaryPage(fromTime: Long, beforeId: String?, limit: Int): List<DailySummarySessionRow>

    @Query("SELECT COUNT(*) FROM measurement_sessions")
    suspend fun countSessions(): Int

    @Query("SELECT COUNT(*) FROM measurement_readings")
    suspend fun countReadings(): Int

    @Query("DELETE FROM measurement_readings WHERE sessionId = :sessionId")
    suspend fun deleteReadingsBySessionId(sessionId: String)

    @Query("DELETE FROM measurement_readings WHERE sessionId IN (:sessionIds)")
    suspend fun deleteReadingsBySessionIds(sessionIds: List<String>)

    @Query("DELETE FROM measurement_sessions WHERE id = :sessionId")
    suspend fun deleteSessionById(sessionId: String): Int

    @Transaction
    suspend fun updateSessionWithReadings(
        session: MeasurementSessionEntity,
        readings: List<MeasurementReadingEntity>
    ): Boolean {
        if (updateSessionEntity(session) != 1) return false
        deleteReadingsBySessionId(session.id)
        insertReadings(readings)
        return true
    }

    @Query("DELETE FROM measurement_readings")
    suspend fun deleteAllReadings()

    @Query("DELETE FROM measurement_sessions")
    suspend fun deleteAllSessions()
}
