package com.example.bloodpressurerecord.data.repository

import androidx.room.withTransaction
import com.example.bloodpressurerecord.data.db.AppDatabase
import com.example.bloodpressurerecord.data.db.DailyBpSummaryMaintainer
import com.example.bloodpressurerecord.data.db.UuidV7
import com.example.bloodpressurerecord.data.db.dao.NoteSearchResultRow
import com.example.bloodpressurerecord.data.db.entity.DailyBpSummaryEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementReadingEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementSessionWithReadings
import com.example.bloodpressurerecord.data.db.entity.MeasurementSessionEntity
import com.example.bloodpressurerecord.domain.calculator.MeasurementInputRules
import com.example.bloodpressurerecord.domain.calculator.MeasurementDerivation
import com.example.bloodpressurerecord.domain.model.AverageStrategy
import com.example.bloodpressurerecord.domain.model.ReadingValue
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import com.example.bloodpressurerecord.domain.time.MeasurementPeriod
import com.example.bloodpressurerecord.domain.time.toLocalDate
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.json.JSONArray

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultBloodPressureRepository(
    private val database: AppDatabase,
    /** 数据变化后的回调（用于刷新桌面小部件等）。 */
    private val onDataChanged: (() -> Unit)? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis
) : BloodPressureRepository {
    private val sessionDao = database.measurementSessionDao()
    private val summaryDao = database.dailyBpSummaryDao()
    private val noteDao = database.sessionNoteDao()
    private val summaryMaintainer = database.dailyBpSummaryMaintainer

    override fun observeSession(sessionId: String): Flow<SessionRecord?> {
        return sessionDao.observeSessionWithReadings(sessionId).map { it?.toRecord() }
    }

    override fun observeLatestSessionSummary(): Flow<LatestSessionSummary?> {
        return sessionDao.observeLatestSessionSummary().map { row ->
            row?.let {
                LatestSessionSummary(
                    id = it.id,
                    measuredAt = it.measuredAt,
                    avgSystolic = it.avgSystolic,
                    avgDiastolic = it.avgDiastolic,
                    category = it.category,
                    containsHighRiskReading = it.containsHighRiskReading
                )
            }
        }
    }

    override fun observeLatestSession(): Flow<SessionRecord?> {
        return sessionDao.observeLatestSessionWithReadings().map { it?.toRecord() }
    }

    override fun observeRecordedDates(
        startInclusive: Long,
        endExclusive: Long,
        zone: ZoneId
    ): Flow<Set<LocalDate>> =
        sessionDao.observeMeasurementTimes(startInclusive, endExclusive).map { rows ->
            rows.mapTo(hashSetOf()) { it.toLocalDate(zone) }
        }

    override fun observeCalendarSessionSummaries(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<List<CalendarSessionSummary>> {
        return sessionDao.observeCalendarSessionSummaries(startInclusive, endExclusive).map { rows ->
            rows.map {
                CalendarSessionSummary(
                    measuredAt = it.measuredAt,
                    noteSummary = it.noteSummary,
                    containsHighRiskReading = it.containsHighRiskReading
                )
            }
        }
    }

    override fun observeSessionSummariesInRange(
        startInclusive: Long,
        endExclusive: Long
    ): Flow<List<SessionSummary>> {
        return sessionDao.observeSessionSummariesInRange(startInclusive, endExclusive)
            .map { rows -> rows.map(::toSummary) }
    }

    override fun observeCalendarDays(first: Long, last: Long, zone: ZoneId): Flow<List<DailyBpSummary>> =
        summaryDao.observeMeta(DailyBpSummaryMaintainer.KEY_SESSIONS_REV).distinctUntilChanged().map {
            database.ensureTriggersInstalled()
            database.withTransaction {
                summaryMaintainer.syncInTransaction(zone)
                summaryDao.getSummariesInDayRange(first, last).map(DailyBpSummaryEntity::toModel)
            }
        }.distinctUntilChanged()

    override fun observeRecentSessions(start: Long, end: Long, limit: Int): Flow<List<SessionSummary>> =
        sessionDao.observeSessionSummariesInRange(start, end, limit).map { rows -> rows.map(::toSummary) }

    override fun observeDailySummaries(
        startEpochDay: Long,
        endEpochDayInclusive: Long,
        zoneId: ZoneId
    ): Flow<List<DailyBpSummary>> {
        return summaryDao.observeMeta(DailyBpSummaryMaintainer.KEY_SESSIONS_REV)
            .distinctUntilChanged()
            .flatMapLatest {
                flow {
                    summaryMaintainer.ensureSynced(zoneId)
                    emitAll(
                        summaryDao.observeSummariesInDayRange(startEpochDay, endEpochDayInclusive)
                            .map { rows ->
                                summaryMaintainer
                                    .filterFutureForClockRollback(rows, zoneId, nowMillis())
                                    .map(DailyBpSummaryEntity::toModel)
                            }
                    )
                }
            }
            .distinctUntilChanged()
    }

    override fun observeRecentRecordedDays(
        startEpochDay: Long,
        endEpochDayInclusive: Long,
        limit: Int,
        zoneId: ZoneId
    ): Flow<List<Long>> {
        return summaryDao.observeMeta(DailyBpSummaryMaintainer.KEY_SESSIONS_REV)
            .distinctUntilChanged()
            .flatMapLatest {
                flow {
                    summaryMaintainer.ensureSynced(zoneId)
                    emitAll(summaryDao.observeRecentSummaryDays(startEpochDay, endEpochDayInclusive, limit))
                }
            }
            .distinctUntilChanged()
    }

    override fun observeNoteSearchResults(keyword: String): Flow<List<NoteSearchResult>> =
        observeNoteSearchResults(keyword, limit = Int.MAX_VALUE)

    override fun observeNoteSearchResults(keyword: String, limit: Int): Flow<List<NoteSearchResult>> {
        val pattern = noteSearchLikePattern(keyword) ?: return flowOf(emptyList())
        return flow {
            summaryMaintainer.ensureNotesSynced()
            emitAll(
                noteDao.observeSearchResults(pattern, limit).map { rows ->
                    rows.map(NoteSearchResultRow::toModel)
                }
            )
        }
    }

    override suspend fun searchNotesPage(
        keyword: String,
        beforeMeasuredAt: Long,
        afterIdAtCursor: String,
        limit: Int
    ): List<NoteSearchResult> {
        val pattern = noteSearchLikePattern(keyword) ?: return emptyList()
        summaryMaintainer.ensureNotesSynced()
        return noteDao.searchResultsPage(pattern, beforeMeasuredAt, afterIdAtCursor, limit)
            .map(NoteSearchResultRow::toModel)
    }

    override fun observePeriodStatistics(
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

    override suspend fun saveSession(input: SaveSessionInput): Result<String> = runCatching {
        requireValidMeasurementTime(input.measuredAt)
        val now = nowMillis()
        val sessionId = UuidV7.nextString(now)
        val session = buildSessionEntity(
            sessionId = sessionId,
            input = input.copy(
                averageStrategy = AverageStrategy.ALL,
                timePeriod = MeasurementPeriod.labelFor(input.measuredAt)
            ),
            createdAt = now,
            updatedAt = now,
            minimumReadingCount = MeasurementInputRules.MIN_READING_COUNT
        )
        val readings = buildReadingEntities(sessionId, input.readings, now)
        database.ensureTriggersInstalled()
        database.withTransaction {
            sessionDao.insertSessionWithReadings(session, readings)
            summaryMaintainer.onSessionInsertedInTx(session)
        }
        runCatching { onDataChanged?.invoke() }
        sessionId
    }

    override suspend fun updateSession(sessionId: String, input: SaveSessionInput): Result<Unit> = runCatching {
        requireValidMeasurementTime(input.measuredAt)
        database.ensureTriggersInstalled()
        database.withTransaction {
            val existing = sessionDao.getSessionWithReadings(sessionId)
                ?: error("记录不存在，无法编辑")
            val existingInputs = existing.readings.sortedBy { it.orderIndex }.map {
                SessionReadingInput(it.systolic, it.diastolic, it.pulse)
            }
            val strategy = existing.session.averageStrategy.toAverageStrategy()
            val timePeriod = MeasurementPeriod.labelFor(input.measuredAt)
            val now = nowMillis()
            val rebuilt = buildSessionEntity(
                sessionId = sessionId,
                input = input.copy(
                    averageStrategy = strategy,
                    timePeriod = timePeriod,
                    // 旧版场景继续保存；新记录的兼容场景别名跟随自动时间段。
                    scene = if (existing.session.timePeriod == null ||
                        existing.session.scene != existing.session.timePeriod
                    ) existing.session.scene else timePeriod
                ),
                createdAt = existing.session.createdAt,
                updatedAt = now,
                minimumReadingCount = minOf(
                    MeasurementInputRules.MIN_READING_COUNT,
                    existing.readings.size.coerceAtLeast(1)
                )
            )
            // 仅修改时间或补充情况时，历史代表值与分级完全保留。
            val session = if (existingInputs == input.readings) {
                rebuilt.copy(
                    avgSystolic = existing.session.avgSystolic,
                    avgDiastolic = existing.session.avgDiastolic,
                    avgPulse = existing.session.avgPulse,
                    category = existing.session.category,
                    containsHighRiskReading = existing.session.containsHighRiskReading
                )
            } else rebuilt
            val readings = if (existingInputs == input.readings) {
                existing.readings
            } else buildReadingEntities(sessionId, input.readings, now)
            check(sessionDao.updateSessionWithReadings(session, readings)) {
                "记录不存在，无法编辑"
            }
            summaryMaintainer.onSessionUpdatedInTx(existing.session.measuredAt, session)
        }
        runCatching { onDataChanged?.invoke() }
    }

    override suspend fun deleteSession(sessionId: String): Result<Unit> =
        deleteSessionWithSnapshot(sessionId).map { }

    override suspend fun deleteSessionWithSnapshot(sessionId: String): Result<SessionRecord> = runCatching {
        database.ensureTriggersInstalled()
        val snapshot = database.withTransaction {
            val existing = sessionDao.getSessionWithReadings(sessionId)?.toRecord()
                ?: error("记录不存在，无法删除")
            check(sessionDao.deleteSessionById(sessionId) == 1) { "记录不存在，无法删除" }
            deleteLegacySource(sessionId)
            summaryMaintainer.onSessionDeletedInTx(existing.measuredAt)
            existing
        }
        runCatching { onDataChanged?.invoke() }
        snapshot
    }

    private suspend fun deleteLegacySource(sessionId: String) {
        // 备份以“表名:主键”标识旧行。只删除与本次已删会话完全同名的来源。
        val legacyId = sessionId.substringAfter(':', "").toLongOrNull() ?: return
        when (sessionId) {
            "bp_measurements:$legacyId" -> database.measurementDao().deleteById(legacyId)
            "blood_pressure_records:$legacyId" -> {
                if (database.measurementDao().tableExists("blood_pressure_records") > 0) {
                    database.openHelper.writableDatabase.execSQL(
                        "DELETE FROM blood_pressure_records WHERE id = ?", arrayOf(legacyId)
                    )
                }
            }
        }
    }

    override suspend fun restoreSession(session: SessionRecord): Result<Unit> = runCatching {
        // 撤销恢复已存在过的记录，旧读数或变更后的系统时间不适用新录入校验。
        val entity = MeasurementSessionEntity(
            id = session.id,
            measuredAt = session.measuredAt,
            scene = session.scene,
            note = session.note,
            symptomsJson = session.symptoms.takeIf { it.isNotEmpty() }?.let { JSONArray(it).toString() },
            avgSystolic = session.avgSystolic,
            avgDiastolic = session.avgDiastolic,
            avgPulse = session.avgPulse,
            averageStrategy = session.averageStrategy.name,
            category = session.category,
            containsHighRiskReading = session.containsHighRiskReading,
            createdAt = session.createdAt,
            updatedAt = session.updatedAt,
            timePeriod = session.timePeriod,
            symptomNote = session.symptomNote,
            factorNote = session.factorNote
        )
        val readings = session.readings.sortedBy { it.orderIndex }.map { reading ->
            MeasurementReadingEntity(
                id = reading.id,
                sessionId = session.id,
                orderIndex = reading.orderIndex,
                systolic = reading.systolic,
                diastolic = reading.diastolic,
                pulse = reading.pulse
            )
        }
        database.ensureTriggersInstalled()
        database.withTransaction {
            check(sessionDao.insertSessionIfAbsent(entity) != -1L) {
                "同编号记录已存在，未覆盖现存数据"
            }
            sessionDao.insertReadingsStrict(readings)
            summaryMaintainer.onSessionInsertedInTx(entity)
        }
        runCatching { onDataChanged?.invoke() }
    }

    private fun buildSessionEntity(
        sessionId: String,
        input: SaveSessionInput,
        createdAt: Long,
        updatedAt: Long,
        minimumReadingCount: Int
    ): MeasurementSessionEntity {
        val readingValues = validateReadings(input, minimumReadingCount)
        val derived = MeasurementDerivation.derive(readingValues, input.averageStrategy)
        val symptomsJson = if (input.symptoms.isEmpty()) null else JSONArray(input.symptoms).toString()
        return MeasurementSessionEntity(
            id = sessionId,
            measuredAt = input.measuredAt,
            scene = input.scene,
            note = input.note?.takeIf { it.isNotBlank() },
            symptomsJson = symptomsJson,
            avgSystolic = derived.average.avgSystolic,
            avgDiastolic = derived.average.avgDiastolic,
            avgPulse = derived.average.avgPulse,
            averageStrategy = input.averageStrategy.name,
            category = derived.category.name,
            containsHighRiskReading = derived.containsHighRiskReading,
            createdAt = createdAt,
            updatedAt = updatedAt,
            timePeriod = input.timePeriod,
            symptomNote = input.symptomNote?.takeIf { it.isNotBlank() },
            factorNote = input.factorNote?.takeIf { it.isNotBlank() }
        )
    }

    private fun validateReadings(input: SaveSessionInput, minimumReadingCount: Int): List<ReadingValue> {
        val readingValues = input.readings.map { ReadingValue(it.systolic, it.diastolic, it.pulse) }
        require(readingValues.size in minimumReadingCount..MeasurementInputRules.MAX_READING_COUNT) {
            "每次测量必须包含 $minimumReadingCount 至 " +
                "${MeasurementInputRules.MAX_READING_COUNT} 组读数"
        }
        readingValues.forEachIndexed { index, reading ->
            require(MeasurementInputRules.validateReading(reading) == null) {
                "第 ${index + 1} 组读数不符合统一输入规则"
            }
        }
        return readingValues
    }

    private fun requireValidMeasurementTime(measuredAt: Long) {
        require(MeasurementTimestampValidator.validate(measuredAt, nowMillis()) == null) {
            MeasurementTimestampValidator.FUTURE_MEASUREMENT_TIME_MESSAGE
        }
    }

    private fun buildReadingEntities(
        sessionId: String,
        inputs: List<SessionReadingInput>,
        now: Long = nowMillis()
    ): List<MeasurementReadingEntity> {
        return inputs.mapIndexed { index, reading ->
            MeasurementReadingEntity(
                id = UuidV7.nextString(now),
                sessionId = sessionId,
                orderIndex = index + 1,
                systolic = reading.systolic,
                diastolic = reading.diastolic,
                pulse = reading.pulse
            )
        }
    }

    private fun MeasurementSessionWithReadings.toRecord(): SessionRecord {
        val symptoms = parseSymptoms(session.symptomsJson)
        return SessionRecord(
            id = session.id,
            measuredAt = session.measuredAt,
            scene = session.scene,
            note = session.note,
            symptoms = symptoms,
            avgSystolic = session.avgSystolic,
            avgDiastolic = session.avgDiastolic,
            avgPulse = session.avgPulse,
            averageStrategy = session.averageStrategy.toAverageStrategy(),
            category = session.category,
            containsHighRiskReading = session.containsHighRiskReading,
            createdAt = session.createdAt,
            updatedAt = session.updatedAt,
            timePeriod = session.timePeriod,
            symptomNote = session.symptomNote,
            factorNote = session.factorNote,
            readings = readings.sortedBy { it.orderIndex }.map {
                SessionReading(
                    id = it.id,
                    orderIndex = it.orderIndex,
                    systolic = it.systolic,
                    diastolic = it.diastolic,
                    pulse = it.pulse
                )
            }
        )
    }

    private fun toSummary(
        row: com.example.bloodpressurerecord.data.db.dao.SessionSummaryRow
    ): SessionSummary {
        return SessionSummary(
            id = row.id,
            measuredAt = row.measuredAt,
            avgSystolic = row.avgSystolic,
            avgDiastolic = row.avgDiastolic,
            avgPulse = row.avgPulse,
            category = row.category,
            scene = row.scene,
            noteSummary = row.noteSummary,
            containsHighRiskReading = row.containsHighRiskReading
        )
    }

    private fun parseSymptoms(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { index -> arr.getString(index) }
        }.getOrDefault(emptyList())
    }

    private fun String.toAverageStrategy(): AverageStrategy {
        return AverageStrategy.entries.firstOrNull { it.name == this } ?: AverageStrategy.ALL
    }
}

internal fun NoteSearchResultRow.toModel(): NoteSearchResult = NoteSearchResult(
    id = id,
    measuredAt = measuredAt,
    avgSystolic = avgSystolic,
    avgDiastolic = avgDiastolic,
    note = note,
    symptomNote = symptomNote,
    factorNote = factorNote
)

internal fun DailyBpSummaryEntity.toModel(): DailyBpSummary = DailyBpSummary(
    epochDay = epochDay,
    sessionCount = sessionCount,
    sumSystolic = sumSystolic,
    sumDiastolic = sumDiastolic,
    sumPulse = sumPulse,
    pulseCount = pulseCount,
    minSystolic = minSystolic,
    maxSystolic = maxSystolic,
    minDiastolic = minDiastolic,
    maxDiastolic = maxDiastolic,
    minPulse = minPulse,
    maxPulse = maxPulse,
    highRiskCount = highRiskCount,
    noteSessionCount = noteSessionCount,
    firstMeasuredAt = firstMeasuredAt,
    lastMeasuredAt = lastMeasuredAt,
    morningCount = morningCount,
    morningSumSystolic = morningSumSystolic,
    morningSumDiastolic = morningSumDiastolic,
    eveningCount = eveningCount,
    eveningSumSystolic = eveningSumSystolic,
    eveningSumDiastolic = eveningSumDiastolic,
    daytimeCount = daytimeCount,
    daytimeSumSystolic = daytimeSumSystolic,
    daytimeSumDiastolic = daytimeSumDiastolic,
    nighttimeCount = nighttimeCount,
    nighttimeSumSystolic = nighttimeSumSystolic,
    nighttimeSumDiastolic = nighttimeSumDiastolic,
    countLow = countLow,
    countNormal = countNormal,
    countHighNormal = countHighNormal,
    countStage1 = countStage1,
    countStage2 = countStage2,
    countStage3 = countStage3,
    highestSessionId = highestSessionId,
    highestMeasuredAt = highestMeasuredAt,
    highestSystolic = highestSystolic,
    highestDiastolic = highestDiastolic,
    highestPulse = highestPulse,
    highestCategory = highestCategory,
    highestContainsHighRisk = highestContainsHighRisk,
    lowestSessionId = lowestSessionId,
    lowestMeasuredAt = lowestMeasuredAt,
    lowestSystolic = lowestSystolic,
    lowestDiastolic = lowestDiastolic,
    lowestPulse = lowestPulse,
    lowestCategory = lowestCategory,
    lowestContainsHighRisk = lowestContainsHighRisk
)

internal fun noteSearchLikePattern(keyword: String): String? {
    val trimmed = keyword.trim()
    if (trimmed.isEmpty()) return null
    return buildString {
        append('%')
        for (character in trimmed) {
            if (character == '\\' || character == '%' || character == '_') append('\\')
            append(character)
        }
        append('%')
    }
}
