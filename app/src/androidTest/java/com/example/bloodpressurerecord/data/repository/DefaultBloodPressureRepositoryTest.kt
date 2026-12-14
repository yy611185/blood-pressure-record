package com.example.bloodpressurerecord.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.bloodpressurerecord.data.datastore.AppSettingsStore
import com.example.bloodpressurerecord.data.db.AppDatabase
import com.example.bloodpressurerecord.data.db.entity.BloodPressureMeasurementEntity
import com.example.bloodpressurerecord.data.repository.backup.BackupExportService
import com.example.bloodpressurerecord.data.repository.backup.BackupFileWriter
import com.example.bloodpressurerecord.data.repository.backup.BackupImportOptions
import com.example.bloodpressurerecord.data.repository.backup.BackupImportService
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import com.example.bloodpressurerecord.domain.calculator.TrendAggregationCalculator
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.ui.history.DailyProjection
import com.example.bloodpressurerecord.ui.history.TrendInsightCalculator
import com.example.bloodpressurerecord.ui.history.project
import com.example.bloodpressurerecord.domain.time.toLocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.system.measureNanoTime
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DefaultBloodPressureRepositoryTest {
    private lateinit var database: AppDatabase
    private lateinit var repository: DefaultBloodPressureRepository

    @Before
    fun setup() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
        repository = DefaultBloodPressureRepository(
            database = database
        )
    }

    @Test
    fun dashboardRecordedDatesMatchCalendarAcrossDstAndRangeBoundaries() = runBlocking {
        val start = java.time.Instant.parse("2025-01-01T00:00:00Z").toEpochMilli()
        val end = start + 365L * 86_400_000L
        val zone = ZoneId.of("America/New_York")
        val db = database.openHelper.writableDatabase
        val dao = database.measurementSessionDao()
        suspend fun calendar() = repository.observeCalendarSessionSummaries(start, end).first()
            .mapTo(hashSetOf()) { it.measuredAt.toLocalDate(zone) }
        suspend fun streak() = repository.observeRecordedDates(start, end, zone).first()
        assertTrue(streak().isEmpty())
        for (size in listOf(100, 5000, 50000)) {
            dao.deleteAllSessions()
            db.execSQL("""
                WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n < $size)
                INSERT INTO measurement_sessions
                    (id, measuredAt, scene, note, avgSystolic, avgDiastolic, category,
                     highRiskAlertTriggered, createdAt, updatedAt)
                SELECT 'd-'||n, CASE WHEN n=1 THEN $start-1 WHEN n=2 THEN $end
                     WHEN n IN (3,4) THEN $start ELSE $start+(n%365)*86400000+n END,
                     'test', CASE WHEN n%10=0 THEN 'walk' END, 120, 80, 'NORMAL',
                     n%19=0, $start, $start FROM seq
            """.trimIndent())
            assertEquals(size - 2, dao.observeMeasurementTimes(start, end).first().size)
            val expected = calendar()
            assertEquals(expected, streak())
            val old = mutableListOf<Long>()
            val new = mutableListOf<Long>()
            repeat(6) { i ->
                if (i % 2 == 0) old += measureNanoTime { assertEquals(expected, calendar()) }
                new += measureNanoTime { assertEquals(expected, streak()) }
                if (i % 2 == 1) old += measureNanoTime { assertEquals(expected, calendar()) }
            }
            android.util.Log.i("BprP32", "rows=$size calendarNs=$old streakNs=$new")
        }
    }

    @Test
    fun pagedSnapshotKeepsTiedRecordsAndSummariesRespectClockAndZone() = runBlocking {
        val dao = database.measurementSessionDao()
        val now = 1_700_000_000_000L
        val sessions = List(513) { i ->
            com.example.bloodpressurerecord.data.db.entity.MeasurementSessionEntity(
                id = "id-$i", measuredAt = now, scene = "test", note = "walk", symptomsJson = null,
                avgSystolic = if (i == 0) 130 else 120, avgDiastolic = 80, avgPulse = null,
                category = "NORMAL", containsHighRiskReading = false, createdAt = now, updatedAt = now
            )
        }
        database.ensureTriggersInstalled()
        dao.insertSessions(sessions)
        dao.insertReadings(sessions.map {
            com.example.bloodpressurerecord.data.db.entity.MeasurementReadingEntity(
                "r-" + it.id, it.id, 1, it.avgSystolic, 80, null)
        })
        val ids = mutableListOf<String>()
        dao.forEachExportSession {
            ids += it.session.id
            assertEquals(it.session.id, it.readings.single().sessionId)
        }
        assertEquals(sessions.map { it.id }.sortedDescending(), ids)
        val first = sessions.map { it.id }.sorted().take(50)
        assertEquals(first, repository.observeRecentSessions(0, now + 1, 50).first().map { it.id })
        assertEquals(first, repository.observeNoteSearchResults("walk", 50).first().map { it.id })
        val trends = DefaultTrendRepository(dao, database, nowMillis = { now })
        val end = now + 86_400_000
        suspend fun snapshot(zone: String) = trends.dailyTrend(
            0L, end, null, java.time.ZoneId.of(zone), TargetPressure(130, 85)
        )!!.first()
        val before = snapshot("UTC")
        assertEquals(513, before.days.single().sessionCount)
        assertEquals(100, before.targetRate)
        dao.insertSession(sessions[0].copy(id = "future", measuredAt = now + 3_600_000))
        assertEquals(513, snapshot("UTC").days.single().sessionCount)
        assertEquals(before.days.single().epochDay + 1, snapshot("Asia/Taipei").days.single().epochDay)
        assertEquals(before.days, snapshot("UTC").days)
        assertEquals(514, repository.observeCalendarDays(
            before.days.single().epochDay, before.days.single().epochDay, java.time.ZoneId.of("UTC")
        ).first().single().sessionCount)
        dao.deleteAllSessions()
        dao.insertSessions(sessions.take(100))
        assertEquals(100, snapshot("UTC").smallWindow?.size)
    }

    @Test
    fun denseDailyProjectionMatchesRawQueryIncludingTargetRates() = runBlocking {
        val zone = ZoneOffset.UTC
        val now = 1_740_000_000_000L
        val dao = database.measurementSessionDao()
        val trends = DefaultTrendRepository(dao, database, nowMillis = { now })
        val size = androidx.test.platform.app.InstrumentationRegistry.getArguments()
            .getString("denseSessions")?.toInt() ?: 5000
        require(size in 101..100000)
        // Seed before trigger installation to exercise the initial rebuild.
        database.openHelper.writableDatabase.execSQL("""
            WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n < $size)
            INSERT INTO measurement_sessions
                (id,measuredAt,scene,avgSystolic,avgDiastolic,avgPulse,category,
                 highRiskAlertTriggered,createdAt,updatedAt)
            SELECT 's-'||n, $now - (n % 365)*86400000 - n, 'test',
                   110+n%33, 70+n%18, CASE WHEN n%3=0 THEN NULL ELSE 75 END,
                   'NORMAL', n%19=0, $now, $now FROM seq
        """.trimIndent())
        val snapshots = requireNotNull(trends.dailyTrend(0, now + 1, null, zone, TargetPressure(130, 85)))
        suspend fun projected() = snapshots.first().project(TrendRange.ALL, zone, 130, 85)
        suspend fun raw(): DailyProjection {
            val rows = trends.observeRecords(0, now + 1).first()
            val series = TrendAggregationCalculator.build(rows, TrendRange.ALL, now, zone,
                TrendAggregation.DAILY, 130, 85).copy(zoneId = zone)
            return DailyProjection(series, TrendInsightCalculator.calculate(rows, emptyList(), 130, 85, zone))
        }
        val first: DailyProjection
        val cold = measureNanoTime { first = projected() }
        val expected = raw()
        assertEquals(size, first.series.rawRecordCount)
        assertEquals(expected.insights, first.insights)
        assertEquals(expected.series.copy(points = expected.series.points.map { it.copy(sourceRecordIds = emptyList()) }),
            first.series.copy(points = first.series.points.map { it.copy(sourceRevision = null) }))
        val old = mutableListOf<Long>()
        val new = mutableListOf<Long>()
        repeat(5) {
            old += measureNanoTime { raw() }
            new += measureNanoTime { projected() }
        }
        android.util.Log.i("BprP1", "sessions=$size rebuildMs=${cold / 1e6} " +
            "rawMs=${old.sorted()[2] / 1e6} summaryMs=${new.sorted()[2] / 1e6}")
        Unit
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun deletingImportedLegacyRecordsKeepsThemOutOfBackupUntilUndo() = runBlocking {
        val measurements = database.measurementDao()
        val old = BloodPressureMeasurementEntity(7, "甲", 120, 80, 70, 1_700_000_000_000L, "NORMAL")
        measurements.insert(old)
        val sql = database.openHelper.writableDatabase
        sql.execSQL(
            """CREATE TABLE blood_pressure_records (
                id INTEGER PRIMARY KEY, memberName TEXT, systolic INTEGER, diastolic INTEGER,
                pulse INTEGER, measuredAtMillis INTEGER, level TEXT, remark TEXT)"""
        )
        sql.execSQL(
            "INSERT INTO blood_pressure_records VALUES (7, '乙', 122, 82, 72, 1700000000000, 'HIGH_NORMAL', '备注')"
        )
        val settings = AppSettingsStore(ApplicationProvider.getApplicationContext())
        val export = BackupExportService(database.measurementSessionDao(), measurements, database.userProfileDao(), settings)
        val initial = export.buildPayload("test", "test")
        val bytes = ByteArrayOutputStream().use { output ->
            BackupFileWriter().writeXlsx(initial, output)
            output.toByteArray()
        }
        val importer = BackupImportService(database, settings)
        importer.commitImport(importer.previewXlsx(bytes.inputStream()), BackupImportOptions())

        measurements.insert(old.copy(id = 8))
        assertTrue(repository.deleteSession("bp_measurements:8").isFailure)
        for (id in listOf("bp_measurements:7", "blood_pressure_records:7")) {
            val snapshot = requireNotNull(repository.observeSession(id).first())
            repository.deleteSession(id).getOrThrow()
            val afterDelete = export.buildPayload("test", "test").measurements.map { it.recordId }
            val expected = setOf("bp_measurements:7", "blood_pressure_records:7", "bp_measurements:8")
            assertEquals(expected - id, afterDelete.toSet())

            repository.restoreSession(snapshot).getOrThrow()
            assertEquals(snapshot, repository.observeSession(id).first())
            val restored = export.buildPayload("test", "test").measurements
            assertEquals(1, restored.count { it.recordId == id })
        }

        // 新设备仍可删除从别处恢复的旧记录，即使本机没有该可选的历史表。
        sql.execSQL("DROP TABLE blood_pressure_records")
        repository.deleteSession("blood_pressure_records:7").getOrThrow()
        assertEquals(listOf(8L), measurements.getAll().map { it.id })
    }

    @Test
    fun save_and_read_session_success() = runBlocking {
        val save = repository.saveSession(
            SaveSessionInput(
                measuredAt = 1_700_000_000_000L,
                scene = "晨起",
                note = "测试记录",
                symptoms = listOf("头晕"),
                readings = listOf(
                    SessionReadingInput(systolic = 130, diastolic = 82, pulse = 72),
                    SessionReadingInput(systolic = 134, diastolic = 84, pulse = 74)
                )
            )
        )

        assertNotNull(save.getOrNull())
        val sessionId = save.getOrThrow()
        val loaded = repository.observeSession(sessionId).first()

        assertNotNull(loaded)
        assertEquals(132, loaded?.avgSystolic)
        assertEquals(83, loaded?.avgDiastolic)
        assertEquals(73, loaded?.avgPulse)
        // 中国指南：132/83 属于正常高值
        assertEquals("HIGH_NORMAL", loaded?.category)
        assertFalse(loaded?.containsHighRiskReading ?: true)
        assertEquals(2, loaded?.readings?.size)
    }

    @Test
    fun save_and_read_session_with_dynamic_readings_success() = runBlocking {
        val save = repository.saveSession(
            SaveSessionInput(
                measuredAt = 1_700_000_100_000L,
                scene = "鍏朵粬",
                note = "dynamic",
                symptoms = emptyList(),
                readings = listOf(
                    SessionReadingInput(systolic = 120, diastolic = 80, pulse = 70),
                    SessionReadingInput(systolic = 124, diastolic = 82, pulse = 72),
                    SessionReadingInput(systolic = 126, diastolic = 84, pulse = 73),
                    SessionReadingInput(systolic = 128, diastolic = 85, pulse = 74),
                    SessionReadingInput(systolic = 130, diastolic = 86, pulse = 75)
                )
            )
        )

        val sessionId = save.getOrThrow()
        val loaded = repository.observeSession(sessionId).first()

        assertNotNull(loaded)
        assertEquals(5, loaded?.readings?.size)
        assertEquals(126, loaded?.avgSystolic)
        assertEquals(83, loaded?.avgDiastolic)
    }

    @Test
    fun edit_recalculates_normal_record_to_high_risk_from_raw_reading() = runBlocking {
        val sessionId = repository.saveSession(
            SaveSessionInput(
                measuredAt = 1_700_000_200_000L,
                scene = "晨起",
                note = null,
                symptoms = emptyList(),
                readings = listOf(
                    SessionReadingInput(120, 80, 70),
                    SessionReadingInput(122, 82, 72)
                )
            )
        ).getOrThrow()

        repository.updateSession(
            sessionId,
            SaveSessionInput(
                measuredAt = 1_700_000_200_000L,
                scene = "晨起",
                note = null,
                symptoms = emptyList(),
                readings = listOf(
                    SessionReadingInput(190, 90, 70),
                    SessionReadingInput(110, 70, 72)
                )
            )
        ).getOrThrow()

        assertTrue(repository.observeSession(sessionId).first()!!.containsHighRiskReading)
    }

    @Test
    fun edit_recalculates_high_risk_record_to_normal() = runBlocking {
        val sessionId = repository.saveSession(
            SaveSessionInput(
                measuredAt = 1_700_000_300_000L,
                scene = "晨起",
                note = null,
                symptoms = emptyList(),
                readings = listOf(
                    SessionReadingInput(190, 90, 70),
                    SessionReadingInput(110, 70, 72)
                )
            )
        ).getOrThrow()

        repository.updateSession(
            sessionId,
            SaveSessionInput(
                measuredAt = 1_700_000_300_000L,
                scene = "晨起",
                note = null,
                symptoms = emptyList(),
                readings = listOf(
                    SessionReadingInput(118, 76, 68),
                    SessionReadingInput(122, 78, 70)
                )
            )
        ).getOrThrow()

        assertFalse(repository.observeSession(sessionId).first()!!.containsHighRiskReading)
    }

    @Test
    fun repository_rejects_future_measurement_time() = runBlocking {
        val fixedNow = 1_700_000_000_000L
        val guardedRepository = DefaultBloodPressureRepository(
            database = database,
            nowMillis = { fixedNow }
        )

        val result = guardedRepository.saveSession(
            SaveSessionInput(
                measuredAt = fixedNow + MeasurementTimestampValidator.FUTURE_TOLERANCE_MILLIS + 1,
                scene = "晨起",
                note = null,
                symptoms = emptyList(),
                readings = listOf(
                    SessionReadingInput(120, 80, 70),
                    SessionReadingInput(122, 82, 72)
                )
            )
        )

        assertTrue(result.isFailure)
        assertEquals(
            MeasurementTimestampValidator.FUTURE_MEASUREMENT_TIME_MESSAGE,
            result.exceptionOrNull()?.message
        )
    }
}
