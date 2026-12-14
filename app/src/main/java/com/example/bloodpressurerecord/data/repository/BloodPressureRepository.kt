package com.example.bloodpressurerecord.data.repository

import com.example.bloodpressurerecord.domain.model.AverageStrategy
import com.example.bloodpressurerecord.domain.time.toLocalDate
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

data class CalendarSessionSummary(
    val measuredAt: Long,
    val noteSummary: String?,
    val containsHighRiskReading: Boolean
)

data class SessionSummary(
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

data class NoteSearchResult(
    val id: String,
    val measuredAt: Long,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val note: String?,
    val symptomNote: String?,
    val factorNote: String?
)

data class LatestSessionSummary(
    val id: String,
    val measuredAt: Long,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val category: String,
    val containsHighRiskReading: Boolean
)

data class PeriodStatistics(
    val recordCount: Int = 0,
    val averageSystolic: Double? = null,
    val averageDiastolic: Double? = null,
    val averagePulse: Double? = null,
    val highestSystolic: Int? = null,
    val highestDiastolic: Int? = null,
    val lowestSystolic: Int? = null,
    val lowestDiastolic: Int? = null,
    val highRiskCount: Int = 0
)

data class TargetRateStats(
    val totalCount: Int = 0,
    val metCount: Int = 0
) {
    val ratePercent: Int?
        get() = if (totalCount <= 0) null else (metCount * 100.0 / totalCount).roundToInt()
}

data class TargetPressure(
    val systolic: Int? = null,
    val diastolic: Int? = null
)

data class DailyBpSummary(
    val epochDay: Long,
    val sessionCount: Int,
    val sumSystolic: Long,
    val sumDiastolic: Long,
    val sumPulse: Long,
    val pulseCount: Int,
    val minSystolic: Int,
    val maxSystolic: Int,
    val minDiastolic: Int,
    val maxDiastolic: Int,
    val minPulse: Int?,
    val maxPulse: Int?,
    val highRiskCount: Int,
    val noteSessionCount: Int,
    val firstMeasuredAt: Long,
    val lastMeasuredAt: Long,
    val morningCount: Int,
    val morningSumSystolic: Long,
    val morningSumDiastolic: Long,
    val eveningCount: Int,
    val eveningSumSystolic: Long,
    val eveningSumDiastolic: Long,
    val daytimeCount: Int,
    val daytimeSumSystolic: Long,
    val daytimeSumDiastolic: Long,
    val nighttimeCount: Int,
    val nighttimeSumSystolic: Long,
    val nighttimeSumDiastolic: Long,
    val countLow: Int,
    val countNormal: Int,
    val countHighNormal: Int,
    val countStage1: Int,
    val countStage2: Int,
    val countStage3: Int,
    val highestSessionId: String,
    val highestMeasuredAt: Long,
    val highestSystolic: Int,
    val highestDiastolic: Int,
    val highestPulse: Int?,
    val highestCategory: String,
    val highestContainsHighRisk: Boolean,
    val lowestSessionId: String,
    val lowestMeasuredAt: Long,
    val lowestSystolic: Int,
    val lowestDiastolic: Int,
    val lowestPulse: Int?,
    val lowestCategory: String,
    val lowestContainsHighRisk: Boolean
) {
    val averageSystolic: Int
        get() = (sumSystolic.toDouble() / sessionCount).roundToInt()
    val averageDiastolic: Int
        get() = (sumDiastolic.toDouble() / sessionCount).roundToInt()
    val averagePulse: Int?
        get() = if (pulseCount > 0) (sumPulse.toDouble() / pulseCount).roundToInt() else null
    val hasNote: Boolean
        get() = noteSessionCount > 0
    val containsHighRiskReading: Boolean
        get() = highRiskCount > 0
}

data class SessionReadingInput(
    val systolic: Int,
    val diastolic: Int,
    val pulse: Int?
)

data class SaveSessionInput(
    val measuredAt: Long,
    val scene: String,
    val note: String?,
    val symptoms: List<String>,
    val readings: List<SessionReadingInput>,
    /** 兼容旧调用方；新增记录固定使用 ALL，编辑保留原记录策略。 */
    val averageStrategy: AverageStrategy = AverageStrategy.ALL,
    val timePeriod: String? = null,
    val symptomNote: String? = null,
    val factorNote: String? = null
)

data class SessionReading(
    val id: String,
    val orderIndex: Int,
    val systolic: Int,
    val diastolic: Int,
    val pulse: Int?
)

data class SessionRecord(
    val id: String,
    val measuredAt: Long,
    val scene: String,
    val note: String?,
    val symptoms: List<String>,
    val avgSystolic: Int,
    val avgDiastolic: Int,
    val avgPulse: Int?,
    val category: String,
    val containsHighRiskReading: Boolean,
    val readings: List<SessionReading>,
    val averageStrategy: AverageStrategy = AverageStrategy.ALL,
    /** 用于恢复/撤销时保留原始记录的时间元数据。旧调用方可使用默认值。 */
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val timePeriod: String? = null,
    val symptomNote: String? = null,
    val factorNote: String? = null
)

interface BloodPressureRepository {
    fun observeSession(sessionId: String): Flow<SessionRecord?>
    fun observeLatestSessionSummary(): Flow<LatestSessionSummary?>
    fun observeLatestSession(): Flow<SessionRecord?> = flowOf(null)
    fun observeRecordedDates(
        startInclusive: Long,
        endExclusive: Long,
        zone: ZoneId
    ): Flow<Set<LocalDate>> =
        observeCalendarSessionSummaries(startInclusive, endExclusive).map { rows ->
            rows.mapTo(hashSetOf()) { it.measuredAt.toLocalDate(zone) }
        }

    fun observeCalendarSessionSummaries(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<List<CalendarSessionSummary>>
    fun observeSessionSummariesInRange(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<List<SessionSummary>>
    // Calendar history includes saved records even after a clock rollback.
    fun observeCalendarDays(first: Long, last: Long, zone: ZoneId): Flow<List<DailyBpSummary>>? = null

    fun observeRecentSessions(start: Long, end: Long, limit: Int): Flow<List<SessionSummary>> =
        observeSessionSummariesInRange(start, end)

    fun observeDailySummaries(
        startEpochDay: Long,
        endEpochDayInclusive: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Flow<List<DailyBpSummary>> = flowOf(emptyList())
    fun observeRecentRecordedDays(
        startEpochDay: Long,
        endEpochDayInclusive: Long,
        limit: Int,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Flow<List<Long>> = flowOf(emptyList())
    fun observeNoteSearchResults(keyword: String): Flow<List<NoteSearchResult>>
    fun observeNoteSearchResults(keyword: String, limit: Int): Flow<List<NoteSearchResult>> =
        observeNoteSearchResults(keyword)
    suspend fun searchNotesPage(
        keyword: String,
        beforeMeasuredAt: Long,
        afterIdAtCursor: String,
        limit: Int = 50
    ): List<NoteSearchResult> = emptyList()
    fun observePeriodStatistics(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<PeriodStatistics>

    suspend fun saveSession(input: SaveSessionInput): Result<String>
    suspend fun updateSession(sessionId: String, input: SaveSessionInput): Result<Unit>
    suspend fun deleteSession(sessionId: String): Result<Unit>
    suspend fun deleteSessionWithSnapshot(sessionId: String): Result<SessionRecord> =
        Result.failure(UnsupportedOperationException("未提供记录删除快照"))
    suspend fun restoreSession(session: SessionRecord): Result<Unit>
}
