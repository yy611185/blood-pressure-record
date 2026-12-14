package com.example.bloodpressurerecord.data.db

import androidx.room.withTransaction
import com.example.bloodpressurerecord.data.db.dao.DailySummarySessionRow
import com.example.bloodpressurerecord.data.db.entity.DailyBpSummaryEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementSessionEntity
import com.example.bloodpressurerecord.data.db.entity.SummaryMetaEntity
import com.example.bloodpressurerecord.domain.calculator.BloodPressureRules
import com.example.bloodpressurerecord.domain.model.BloodPressureCategory
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import com.example.bloodpressurerecord.domain.time.toEpochMillisRange
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 纯函数聚合器（无 Android 依赖，便于 JVM 单元测试直接验证与原始统计口径的逐比特一致）。
 */
object DailyBpSummaryAggregator {
    fun toSummaryInput(session: MeasurementSessionEntity): DailySummarySessionRow {
        val hasNote = !session.note.isNullOrBlank() ||
            !session.symptomNote.isNullOrBlank() ||
            !session.factorNote.isNullOrBlank()
        return DailySummarySessionRow(
            id = session.id,
            measuredAt = session.measuredAt,
            avgSystolic = session.avgSystolic,
            avgDiastolic = session.avgDiastolic,
            avgPulse = session.avgPulse,
            category = session.category,
            containsHighRiskReading = session.containsHighRiskReading,
            hasNote = hasNote
        )
    }

    fun epochDayOf(measuredAt: Long, zoneId: ZoneId): Long =
        Instant.ofEpochMilli(measuredAt).atZone(zoneId).toLocalDate().toEpochDay()

    fun applyInsert(
        existing: DailyBpSummaryEntity?,
        session: DailySummarySessionRow,
        zoneId: ZoneId
    ): DailyBpSummaryEntity {
        val zdt = Instant.ofEpochMilli(session.measuredAt).atZone(zoneId)
        val epochDay = zdt.toLocalDate().toEpochDay()
        val hour = zdt.hour
        val isMorning = hour in 5..11
        val isEvening = hour in 18..23
        val isDaytime = hour in 6..21
        val cat = BloodPressureRules.category(session.avgSystolic, session.avgDiastolic)
        val pulse = session.avgPulse

        if (existing == null) {
            return DailyBpSummaryEntity(
                epochDay = epochDay,
                sessionCount = 1,
                sumSystolic = session.avgSystolic.toLong(),
                sumDiastolic = session.avgDiastolic.toLong(),
                sumPulse = pulse?.toLong() ?: 0L,
                pulseCount = if (pulse != null) 1 else 0,
                minSystolic = session.avgSystolic,
                maxSystolic = session.avgSystolic,
                minDiastolic = session.avgDiastolic,
                maxDiastolic = session.avgDiastolic,
                minPulse = pulse,
                maxPulse = pulse,
                highRiskCount = if (session.containsHighRiskReading) 1 else 0,
                noteSessionCount = if (session.hasNote) 1 else 0,
                firstMeasuredAt = session.measuredAt,
                lastMeasuredAt = session.measuredAt,
                morningCount = if (isMorning) 1 else 0,
                morningSumSystolic = if (isMorning) session.avgSystolic.toLong() else 0L,
                morningSumDiastolic = if (isMorning) session.avgDiastolic.toLong() else 0L,
                eveningCount = if (isEvening) 1 else 0,
                eveningSumSystolic = if (isEvening) session.avgSystolic.toLong() else 0L,
                eveningSumDiastolic = if (isEvening) session.avgDiastolic.toLong() else 0L,
                daytimeCount = if (isDaytime) 1 else 0,
                daytimeSumSystolic = if (isDaytime) session.avgSystolic.toLong() else 0L,
                daytimeSumDiastolic = if (isDaytime) session.avgDiastolic.toLong() else 0L,
                nighttimeCount = if (!isDaytime) 1 else 0,
                nighttimeSumSystolic = if (!isDaytime) session.avgSystolic.toLong() else 0L,
                nighttimeSumDiastolic = if (!isDaytime) session.avgDiastolic.toLong() else 0L,
                countLow = if (cat == BloodPressureCategory.LOW) 1 else 0,
                countNormal = if (cat == BloodPressureCategory.NORMAL) 1 else 0,
                countHighNormal = if (cat == BloodPressureCategory.HIGH_NORMAL) 1 else 0,
                countStage1 = if (cat == BloodPressureCategory.STAGE1) 1 else 0,
                countStage2 = if (cat == BloodPressureCategory.STAGE2) 1 else 0,
                countStage3 = if (cat == BloodPressureCategory.STAGE3) 1 else 0,
                highestSessionId = session.id,
                highestMeasuredAt = session.measuredAt,
                highestSystolic = session.avgSystolic,
                highestDiastolic = session.avgDiastolic,
                highestPulse = pulse,
                highestCategory = session.category,
                highestContainsHighRisk = session.containsHighRiskReading,
                lowestSessionId = session.id,
                lowestMeasuredAt = session.measuredAt,
                lowestSystolic = session.avgSystolic,
                lowestDiastolic = session.avgDiastolic,
                lowestPulse = pulse,
                lowestCategory = session.category,
                lowestContainsHighRisk = session.containsHighRiskReading
            )
        }

        val takeHighest = isStrictlyHigher(
            session.avgSystolic, session.avgDiastolic, session.measuredAt,
            existing.highestSystolic, existing.highestDiastolic, existing.highestMeasuredAt
        ) || (session.avgSystolic == existing.highestSystolic &&
            session.avgDiastolic == existing.highestDiastolic &&
            session.measuredAt == existing.highestMeasuredAt && session.id > existing.highestSessionId)
        val takeLowest = isStrictlyLower(
            session.avgSystolic, session.avgDiastolic, session.measuredAt,
            existing.lowestSystolic, existing.lowestDiastolic, existing.lowestMeasuredAt
        ) || (session.avgSystolic == existing.lowestSystolic &&
            session.avgDiastolic == existing.lowestDiastolic &&
            session.measuredAt == existing.lowestMeasuredAt && session.id > existing.lowestSessionId)
        return existing.copy(
            sessionCount = existing.sessionCount + 1,
            sumSystolic = existing.sumSystolic + session.avgSystolic,
            sumDiastolic = existing.sumDiastolic + session.avgDiastolic,
            sumPulse = existing.sumPulse + (pulse?.toLong() ?: 0L),
            pulseCount = existing.pulseCount + if (pulse != null) 1 else 0,
            minSystolic = minOf(existing.minSystolic, session.avgSystolic),
            maxSystolic = maxOf(existing.maxSystolic, session.avgSystolic),
            minDiastolic = minOf(existing.minDiastolic, session.avgDiastolic),
            maxDiastolic = maxOf(existing.maxDiastolic, session.avgDiastolic),
            minPulse = when {
                pulse == null -> existing.minPulse
                existing.minPulse == null -> pulse
                else -> minOf(existing.minPulse, pulse)
            },
            maxPulse = when {
                pulse == null -> existing.maxPulse
                existing.maxPulse == null -> pulse
                else -> maxOf(existing.maxPulse, pulse)
            },
            highRiskCount = existing.highRiskCount + if (session.containsHighRiskReading) 1 else 0,
            noteSessionCount = existing.noteSessionCount + if (session.hasNote) 1 else 0,
            firstMeasuredAt = minOf(existing.firstMeasuredAt, session.measuredAt),
            lastMeasuredAt = maxOf(existing.lastMeasuredAt, session.measuredAt),
            morningCount = existing.morningCount + if (isMorning) 1 else 0,
            morningSumSystolic = existing.morningSumSystolic + if (isMorning) session.avgSystolic else 0,
            morningSumDiastolic = existing.morningSumDiastolic + if (isMorning) session.avgDiastolic else 0,
            eveningCount = existing.eveningCount + if (isEvening) 1 else 0,
            eveningSumSystolic = existing.eveningSumSystolic + if (isEvening) session.avgSystolic else 0,
            eveningSumDiastolic = existing.eveningSumDiastolic + if (isEvening) session.avgDiastolic else 0,
            daytimeCount = existing.daytimeCount + if (isDaytime) 1 else 0,
            daytimeSumSystolic = existing.daytimeSumSystolic + if (isDaytime) session.avgSystolic else 0,
            daytimeSumDiastolic = existing.daytimeSumDiastolic + if (isDaytime) session.avgDiastolic else 0,
            nighttimeCount = existing.nighttimeCount + if (!isDaytime) 1 else 0,
            nighttimeSumSystolic = existing.nighttimeSumSystolic + if (!isDaytime) session.avgSystolic else 0,
            nighttimeSumDiastolic = existing.nighttimeSumDiastolic + if (!isDaytime) session.avgDiastolic else 0,
            countLow = existing.countLow + if (cat == BloodPressureCategory.LOW) 1 else 0,
            countNormal = existing.countNormal + if (cat == BloodPressureCategory.NORMAL) 1 else 0,
            countHighNormal = existing.countHighNormal + if (cat == BloodPressureCategory.HIGH_NORMAL) 1 else 0,
            countStage1 = existing.countStage1 + if (cat == BloodPressureCategory.STAGE1) 1 else 0,
            countStage2 = existing.countStage2 + if (cat == BloodPressureCategory.STAGE2) 1 else 0,
            countStage3 = existing.countStage3 + if (cat == BloodPressureCategory.STAGE3) 1 else 0,
            highestSessionId = if (takeHighest) session.id else existing.highestSessionId,
            highestMeasuredAt = if (takeHighest) session.measuredAt else existing.highestMeasuredAt,
            highestSystolic = if (takeHighest) session.avgSystolic else existing.highestSystolic,
            highestDiastolic = if (takeHighest) session.avgDiastolic else existing.highestDiastolic,
            highestPulse = if (takeHighest) pulse else existing.highestPulse,
            highestCategory = if (takeHighest) session.category else existing.highestCategory,
            highestContainsHighRisk = if (takeHighest) session.containsHighRiskReading else existing.highestContainsHighRisk,
            lowestSessionId = if (takeLowest) session.id else existing.lowestSessionId,
            lowestMeasuredAt = if (takeLowest) session.measuredAt else existing.lowestMeasuredAt,
            lowestSystolic = if (takeLowest) session.avgSystolic else existing.lowestSystolic,
            lowestDiastolic = if (takeLowest) session.avgDiastolic else existing.lowestDiastolic,
            lowestPulse = if (takeLowest) pulse else existing.lowestPulse,
            lowestCategory = if (takeLowest) session.category else existing.lowestCategory,
            lowestContainsHighRisk = if (takeLowest) session.containsHighRiskReading else existing.lowestContainsHighRisk
        )
    }

    fun aggregateDay(
        sessions: List<DailySummarySessionRow>,
        zoneId: ZoneId
    ): DailyBpSummaryEntity? {
        var acc: DailyBpSummaryEntity? = null
        for (session in sessions) {
            acc = applyInsert(acc, session, zoneId)
        }
        return acc
    }

    fun aggregateAll(
        sessions: List<DailySummarySessionRow>,
        zoneId: ZoneId
    ): List<DailyBpSummaryEntity> {
        if (sessions.isEmpty()) return emptyList()
        val byDay = linkedMapOf<Long, DailyBpSummaryEntity>()
        for (session in sessions) {
            val day = epochDayOf(session.measuredAt, zoneId)
            byDay[day] = applyInsert(byDay[day], session, zoneId)
        }
        return byDay.values.sortedBy { it.epochDay }
    }

    /**
     * 与 [com.example.bloodpressurerecord.ui.history.TrendInsightCalculator] 保持完全一致：
     * 按收缩压优先、舒张压次之比较，同值时以 measuredAt 更早者胜出（对应升序遍历的严格 >）。
     */
    fun isStrictlyHigher(
        aSys: Int,
        aDia: Int,
        aMeasuredAt: Long,
        bSys: Int,
        bDia: Int,
        bMeasuredAt: Long
    ): Boolean {
        if (aSys != bSys) return aSys > bSys
        if (aDia != bDia) return aDia > bDia
        return aMeasuredAt < bMeasuredAt
    }

    fun isStrictlyLower(
        aSys: Int,
        aDia: Int,
        aMeasuredAt: Long,
        bSys: Int,
        bDia: Int,
        bMeasuredAt: Long
    ): Boolean {
        if (aSys != bSys) return aSys < bSys
        if (aDia != bDia) return aDia < bDia
        return aMeasuredAt < bMeasuredAt
    }
}

/**
 * 物化表 `daily_bp_summary` 与 `session_notes` 的事务内维护器：
 * - 单条写操作在所属 Room 事务内 O(1) 增量更新受影响自然日并同步 `summary_rev = sessions_rev`；
 * - 批量导入、清空、v9->v10 升级或系统时区切换时检测到修订号/时区不一致，自动原子重建；
 * - 系统时钟回调产生相对当前时刻的“未来记录”时，按 `lastMeasuredAt > latestAllowed(now)` 仅对受影响自然日按需重滤。
 */
class DailyBpSummaryMaintainer(
    private val database: AppDatabase,
    private val zoneProvider: () -> ZoneId = ZoneId::systemDefault
) {
    private val syncMutex = Mutex()
    private val summaryDao get() = database.dailyBpSummaryDao()
    private val sessionDao get() = database.measurementSessionDao()
    private val noteDao get() = database.sessionNoteDao()

    /** 在已有写事务内调用：新增记录后 O(1) 增量更新当日汇总。 */
    suspend fun onSessionInsertedInTx(session: MeasurementSessionEntity) {
        val activeZone = syncedZoneOrNull() ?: return
        val input = DailyBpSummaryAggregator.toSummaryInput(session)
        val day = DailyBpSummaryAggregator.epochDayOf(session.measuredAt, activeZone)
        val existing = summaryDao.getSummaryForDay(day)
        summaryDao.upsertSummary(DailyBpSummaryAggregator.applyInsert(existing, input, activeZone))
        markSummaryRevSyncedInTx()
    }

    /** 在已有写事务内调用：编辑记录后仅重算受影响的 1 或 2 个自然日。 */
    suspend fun onSessionUpdatedInTx(
        oldMeasuredAt: Long,
        newSession: MeasurementSessionEntity
    ) {
        val activeZone = syncedZoneOrNull() ?: return
        val oldDay = DailyBpSummaryAggregator.epochDayOf(oldMeasuredAt, activeZone)
        val newDay = DailyBpSummaryAggregator.epochDayOf(newSession.measuredAt, activeZone)
        recomputeDayInTx(oldDay, activeZone)
        if (newDay != oldDay) {
            recomputeDayInTx(newDay, activeZone)
        }
        markSummaryRevSyncedInTx()
    }

    /** 在已有写事务内调用：删除记录后仅重算该自然日。 */
    suspend fun onSessionDeletedInTx(deletedMeasuredAt: Long) {
        val activeZone = syncedZoneOrNull() ?: return
        val day = DailyBpSummaryAggregator.epochDayOf(deletedMeasuredAt, activeZone)
        recomputeDayInTx(day, activeZone)
        markSummaryRevSyncedInTx()
    }

    /** 确保 `session_notes` 与 `daily_bp_summary` 在目标时区下与 `measurement_sessions` 完全一致。 */
    suspend fun ensureSynced(zoneId: ZoneId = zoneProvider()) {
        database.ensureTriggersInstalled()
        if (isSyncedFastCheck(zoneId)) return
        syncMutex.withLock {
            if (isSyncedFastCheck(zoneId)) return
            database.withTransaction { syncInTransaction(zoneId) }
        }
    }

    internal suspend fun syncInTransaction(zoneId: ZoneId) {
        val targetZoneId = zoneId.id
        val currentRev = summaryDao.getMeta(KEY_SESSIONS_REV) ?: "0"
        val syncedZone = summaryDao.getMeta(KEY_ZONE_ID)
        val syncedRev = summaryDao.getMeta(KEY_SUMMARY_REV)
        if (syncedZone == targetZoneId && syncedRev == currentRev) return

        summaryDao.deleteAllSummaries()
        // Keep only one input page and a bounded set of completed days during a rebuild.
        var cursor: DailySummarySessionRow? = null
        val batch = linkedMapOf<Long, DailyBpSummaryEntity>()
        var lastWrittenDay = Long.MIN_VALUE
        val pageSize = 512
        while (true) {
            val page = sessionDao.getDailySummaryPage(cursor?.measuredAt ?: Long.MIN_VALUE, cursor?.id, pageSize)
            for (row in page) {
                val day = DailyBpSummaryAggregator.epochDayOf(row.measuredAt, zoneId)
                val existing = batch[day] ?: if (day <= lastWrittenDay) summaryDao.getSummaryForDay(day) else null
                batch[day] = DailyBpSummaryAggregator.applyInsert(existing, row, zoneId)
            }
            if (batch.isNotEmpty()) summaryDao.upsertSummaries(batch.values.toList())
            if (page.size < pageSize) break
            lastWrittenDay = maxOf(lastWrittenDay, batch.keys.max())
            cursor = page.last()
            batch.clear()
        }
        if (summaryDao.getMeta(KEY_NOTES_INITIALIZED) != "1") {
            noteDao.backfillFromSessions()
            summaryDao.upsertMeta(SummaryMetaEntity(KEY_NOTES_INITIALIZED, "1"))
        }
        summaryDao.upsertMeta(SummaryMetaEntity(KEY_ZONE_ID, targetZoneId))
        summaryDao.upsertMeta(SummaryMetaEntity(KEY_SUMMARY_REV, currentRev))
    }

    suspend fun ensureNotesSynced() {
        database.ensureTriggersInstalled()
        if (summaryDao.getMeta(KEY_NOTES_INITIALIZED) == "1") return
        syncMutex.withLock {
            if (summaryDao.getMeta(KEY_NOTES_INITIALIZED) == "1") return
            database.withTransaction {
                if (summaryDao.getMeta(KEY_NOTES_INITIALIZED) != "1") {
                    noteDao.backfillFromSessions()
                    summaryDao.upsertMeta(SummaryMetaEntity(KEY_NOTES_INITIALIZED, "1"))
                }
            }
        }
    }

    /**
     * 系统时钟被回调时的安全防护：仅当某日汇总的 `lastMeasuredAt` 超过当前时钟允许上限时，
     * 对该单日重新按 `!isFuture(measuredAt, nowMillis)` 过滤聚合；正常时钟下 O(1) 零额外查询。
     */
    suspend fun filterFutureForClockRollback(
        summaries: List<DailyBpSummaryEntity>,
        zoneId: ZoneId,
        nowMillis: Long
    ): List<DailyBpSummaryEntity> {
        val latestAllowed = MeasurementTimestampValidator.latestAllowed(nowMillis)
        if (summaries.none { it.lastMeasuredAt > latestAllowed }) return summaries
        val result = ArrayList<DailyBpSummaryEntity>(summaries.size)
        for (summary in summaries) {
            if (summary.lastMeasuredAt <= latestAllowed) {
                result += summary
            } else {
                val range = LocalDate.ofEpochDay(summary.epochDay).toEpochMillisRange(zoneId)
                val filtered = sessionDao.getDailySummaryInputsInRange(range.startInclusive, range.endExclusive)
                    .filter { !MeasurementTimestampValidator.isFuture(it.measuredAt, nowMillis) }
                DailyBpSummaryAggregator.aggregateDay(filtered, zoneId)?.let { result += it }
            }
        }
        return result
    }

    private suspend fun isSyncedFastCheck(zoneId: ZoneId): Boolean {
        val syncedZone = summaryDao.getMeta(KEY_ZONE_ID) ?: return false
        if (syncedZone != zoneId.id) return false
        val currentRev = summaryDao.getMeta(KEY_SESSIONS_REV) ?: "0"
        val syncedRev = summaryDao.getMeta(KEY_SUMMARY_REV) ?: return false
        return syncedRev == currentRev
    }

    /**
     * 在写事务内判断是否已同步（注意触发器刚将 sessions_rev 加 1，因此期望 summary_rev == sessions_rev - 1）。
     */
    private suspend fun syncedZoneOrNull(): ZoneId? {
        val zoneIdText = summaryDao.getMeta(KEY_ZONE_ID) ?: return null
        val currentRev = summaryDao.getMeta(KEY_SESSIONS_REV)?.toLongOrNull() ?: 0L
        val syncedRev = summaryDao.getMeta(KEY_SUMMARY_REV)?.toLongOrNull() ?: return null
        if (syncedRev != currentRev && syncedRev + 1L != currentRev) return null
        return runCatching { ZoneId.of(zoneIdText) }.getOrNull()
    }

    private suspend fun recomputeDayInTx(epochDay: Long, zoneId: ZoneId) {
        val range = LocalDate.ofEpochDay(epochDay).toEpochMillisRange(zoneId)
        val inputs = sessionDao.getDailySummaryInputsInRange(range.startInclusive, range.endExclusive)
        val summary = DailyBpSummaryAggregator.aggregateDay(inputs, zoneId)
        if (summary == null) {
            summaryDao.deleteSummaryForDay(epochDay)
        } else {
            summaryDao.upsertSummary(summary)
        }
    }

    private suspend fun markSummaryRevSyncedInTx() {
        val currentRev = summaryDao.getMeta(KEY_SESSIONS_REV) ?: "0"
        summaryDao.upsertMeta(SummaryMetaEntity(KEY_SUMMARY_REV, currentRev))
    }

    companion object {
        const val KEY_ZONE_ID = "daily_bp_summary_zone_id"
        const val KEY_SESSIONS_REV = "sessions_rev"
        const val KEY_SUMMARY_REV = "summary_rev"
        const val KEY_NOTES_INITIALIZED = "session_notes_initialized"
    }
}
