package com.example.bloodpressurerecord.data.repository

import androidx.room.withTransaction
import com.example.bloodpressurerecord.data.db.AppDatabase
import com.example.bloodpressurerecord.data.db.DailyBpSummaryAggregator
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import java.time.Instant
import com.example.bloodpressurerecord.data.db.DailyBpSummaryMaintainer
import com.example.bloodpressurerecord.data.db.dao.MeasurementSessionDao
import com.example.bloodpressurerecord.data.db.dao.TrendPointRow
import com.example.bloodpressurerecord.data.db.dao.UserProfileDao
import com.example.bloodpressurerecord.data.db.entity.DailyBpSummaryEntity
import com.example.bloodpressurerecord.domain.model.TrendRecord
import java.time.ZoneId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

data class DailyTrendSnapshot(
    val days: List<DailyBpSummary>,
    val now: Long,
    val targetRate: Int?,
    val previousTargetRate: Int?,
    val revision: String,
    val smallWindow: List<TrendRecord>? = null
)

interface TrendRepository {
    // Repositories without a materialized projection use the raw reference path.
    fun dailyTrend(
        start: Long, end: Long, previousStart: Long?, zone: ZoneId, target: TargetPressure
    ): Flow<DailyTrendSnapshot>? = null

    fun observeRecords(startInclusive: Long, endExclusive: Long): Flow<List<TrendRecord>>

    fun observeStatistics(startInclusive: Long, endExclusive: Long): Flow<PeriodStatistics>

    suspend fun getRecords(startInclusive: Long, endExclusive: Long): List<TrendRecord>

    fun observeDailySummaries(
        startEpochDay: Long,
        endEpochDayInclusive: Long,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Flow<List<DailyBpSummary>> = flowOf(emptyList())

    fun observeAllDailySummaries(
        zoneId: ZoneId = ZoneId.systemDefault()
    ): Flow<List<DailyBpSummary>> = flowOf(emptyList())

    fun observeTargetRateStats(
        startInclusive: Long,
        endExclusive: Long,
        targetSystolic: Int,
        targetDiastolic: Int
    ): Flow<TargetRateStats> = flowOf(TargetRateStats())

    fun observeTargetPressure(): Flow<TargetPressure> = flowOf(TargetPressure())
}

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultTrendRepository(
    private val sessionDao: MeasurementSessionDao,
    private val database: AppDatabase? = null,
    private val userProfileDao: UserProfileDao? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis
) : TrendRepository {
    override fun dailyTrend(
        start: Long, end: Long, previousStart: Long?, zone: ZoneId, target: TargetPressure
    ): Flow<DailyTrendSnapshot>? {
        val db = database ?: return null
        val dao = db.dailyBpSummaryDao()
        val maintainer = db.dailyBpSummaryMaintainer
        val revisionKey = DailyBpSummaryMaintainer.KEY_SESSIONS_REV
        fun day(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalDate().toEpochDay()
        suspend fun rate(from: Long, until: Long): Int? {
            val sys = target.systolic ?: return null
            val dia = target.diastolic ?: return null
            val counts = sessionDao.getTargetRateStats(from, until, sys, dia)
            return TargetRateStats(counts.totalCount, counts.metCount).ratePercent
        }
        return dao.observeMeta(revisionKey).distinctUntilChanged().map {
            db.ensureTriggersInstalled()
            db.withTransaction {
                // Read the revision, projection and personal target counts from one snapshot.
                val now = nowMillis()
                val until = minOf(end, MeasurementTimestampValidator.latestAllowed(now).coerceAtMost(Long.MAX_VALUE - 1) + 1)
                val revision = dao.getMeta(revisionKey) ?: "0"
                // A sparse window can cost more to materialize than to read directly.
                // Probe the covering index only up to the crossover, never the full history.
                if (!sessionDao.exceedsWindow(start, until, threshold = 100)) {
                    return@withTransaction DailyTrendSnapshot(
                        emptyList(), now, null, previousStart?.let { rate(it, start) }, revision,
                        smallWindow = sessionDao.getTrendPoints(start, until).map { it.toRecord() }
                    )
                }
                maintainer.syncInTransaction(zone)
                val rows = if (until <= start) emptyList() else dao.getSummariesInDayRange(day(start), day(until - 1))
                val days = rows.mapNotNull { row ->
                    // ALL starts at Unix epoch, which need not be a local midnight.
                    if (row.firstMeasuredAt >= start && row.lastMeasuredAt < until) row.toModel()
                    else {
                        val inputs = sessionDao.getDailySummaryInputsInRange(
                            maxOf(start, row.firstMeasuredAt), minOf(until - 1, row.lastMeasuredAt) + 1
                        )
                        DailyBpSummaryAggregator.aggregateDay(inputs, zone)?.toModel()
                    }
                }
                DailyTrendSnapshot(days, now, rate(start, until), previousStart?.let { rate(it, start) },
                    revision)
            }
        }
    }

    override fun observeRecords(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<List<TrendRecord>> {
        return sessionDao.observeTrendPoints(startInclusive, endExclusive)
            .map { rows -> rows.map { it.toRecord() } }
    }

    override suspend fun getRecords(
        startInclusive: Long,
        endExclusive: Long
    ): List<TrendRecord> {
        return sessionDao.getTrendPoints(startInclusive, endExclusive).map { it.toRecord() }
    }

    override fun observeStatistics(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<PeriodStatistics> {
        return sessionDao.observePeriodStatistics(startInclusive, endExclusive).map { row ->
            PeriodStatistics(
                recordCount = row.recordCount,
                averageSystolic = row.averageSystolic,
                averageDiastolic = row.averageDiastolic,
                averagePulse = row.averagePulse,
                highestSystolic = row.highestSystolic,
                highestDiastolic = row.highestDiastolic,
                lowestSystolic = row.lowestSystolic,
                lowestDiastolic = row.lowestDiastolic,
                highRiskCount = row.highRiskCount
            )
        }
    }

    override fun observeDailySummaries(
        startEpochDay: Long,
        endEpochDayInclusive: Long,
        zoneId: ZoneId
    ): Flow<List<DailyBpSummary>> {
        val db = database ?: return flowOf(emptyList())
        val summaryDao = db.dailyBpSummaryDao()
        val maintainer = db.dailyBpSummaryMaintainer
        return summaryDao.observeMeta(DailyBpSummaryMaintainer.KEY_SESSIONS_REV)
            .distinctUntilChanged()
            .flatMapLatest {
                flow {
                    maintainer.ensureSynced(zoneId)
                    emitAll(
                        summaryDao.observeSummariesInDayRange(startEpochDay, endEpochDayInclusive)
                            .map { rows ->
                                maintainer
                                    .filterFutureForClockRollback(rows, zoneId, nowMillis())
                                    .map(DailyBpSummaryEntity::toModel)
                            }
                    )
                }
            }
            .distinctUntilChanged()
    }

    override fun observeAllDailySummaries(zoneId: ZoneId): Flow<List<DailyBpSummary>> {
        val db = database ?: return flowOf(emptyList())
        val summaryDao = db.dailyBpSummaryDao()
        val maintainer = db.dailyBpSummaryMaintainer
        return summaryDao.observeMeta(DailyBpSummaryMaintainer.KEY_SESSIONS_REV)
            .distinctUntilChanged()
            .flatMapLatest {
                flow {
                    maintainer.ensureSynced(zoneId)
                    emitAll(
                        summaryDao.observeAllSummaries()
                            .map { rows ->
                                maintainer
                                    .filterFutureForClockRollback(rows, zoneId, nowMillis())
                                    .map(DailyBpSummaryEntity::toModel)
                            }
                    )
                }
            }
            .distinctUntilChanged()
    }

    override fun observeTargetRateStats(
        startInclusive: Long,
        endExclusive: Long,
        targetSystolic: Int,
        targetDiastolic: Int
    ): Flow<TargetRateStats> {
        return sessionDao.observeTargetRateStats(
            startInclusive = startInclusive,
            endExclusive = endExclusive,
            targetSystolic = targetSystolic,
            targetDiastolic = targetDiastolic
        ).map { row ->
            TargetRateStats(totalCount = row.totalCount, metCount = row.metCount)
        }.distinctUntilChanged()
    }

    override fun observeTargetPressure(): Flow<TargetPressure> {
        val dao = userProfileDao ?: database?.userProfileDao() ?: return flowOf(TargetPressure())
        return dao.observeTargetPressure()
            .map { row -> TargetPressure(row?.targetSystolic, row?.targetDiastolic) }
            .distinctUntilChanged()
    }

    private fun TrendPointRow.toRecord(): TrendRecord {
        return TrendRecord(
            id = id,
            measuredAt = measuredAt,
            systolic = avgSystolic,
            diastolic = avgDiastolic,
            pulse = avgPulse,
            category = category,
            containsHighRiskReading = containsHighRiskReading
        )
    }
}
