package com.example.bloodpressurerecord.data.db

import androidx.room.migration.AutoMigrationSpec
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList<AutoMigrationSpec>(),
        FrameworkSQLiteOpenHelperFactory()
    )

    @Test
    fun migrate2To3_preservesSessionsAndAddsMeasuredAtIndex() {
        helper.createDatabase(TEST_DB, 2).apply {
            execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, category,
                    highRiskAlertTriggered, createdAt, updatedAt
                ) VALUES (
                    'session-before-migration', 1000, '晨起', NULL, NULL,
                    128, 82, 70, 'STAGE1', 0, 1000, 1000
                )
                """.trimIndent()
            )
            close()
        }

        helper.runMigrationsAndValidate(
            TEST_DB,
            3,
            true,
            AppDatabase.MIGRATION_2_3
        ).use { db ->
            db.query(
                "SELECT avgSystolic FROM measurement_sessions " +
                    "WHERE id = 'session-before-migration'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(128, cursor.getInt(0))
            }

            db.query("PRAGMA index_list('measurement_sessions')").use { cursor ->
                val nameColumn = cursor.getColumnIndex("name")
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(nameColumn) == "index_measurement_sessions_measuredAt") {
                        found = true
                    }
                }
                assertTrue(found)
            }
        }
    }

    @Test
    fun migrate3To4_recomputesRiskFromRawReadingsWithoutDataLoss() {
        helper.createDatabase(RISK_TEST_DB, 3).apply {
            execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, category,
                    highRiskAlertTriggered, createdAt, updatedAt
                ) VALUES (
                    'raw-high-risk', 2000, '晨起', 'keep-note', NULL,
                    150, 80, 71, 'STAGE2', 0, 2000, 2000
                )
                """.trimIndent()
            )
            execSQL(
                """
                INSERT INTO measurement_readings (
                    id, sessionId, orderIndex, systolic, diastolic, pulse
                ) VALUES
                    ('risk-reading-1', 'raw-high-risk', 1, 190, 90, 70),
                    ('risk-reading-2', 'raw-high-risk', 2, 110, 70, 72)
                """.trimIndent()
            )
            close()
        }

        helper.runMigrationsAndValidate(
            RISK_TEST_DB,
            4,
            true,
            AppDatabase.MIGRATION_3_4
        ).use { db ->
            db.query(
                "SELECT highRiskAlertTriggered, note FROM measurement_sessions " +
                    "WHERE id = 'raw-high-risk'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
                assertEquals("keep-note", cursor.getString(1))
            }
            db.query(
                "SELECT COUNT(*) FROM measurement_readings WHERE sessionId = 'raw-high-risk'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(2, cursor.getInt(0))
            }
        }
    }

    @Test
    fun migrate2To4_runsAllSupportedMigrations() {
        helper.createDatabase(CHAIN_TEST_DB, 2).apply {
            execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, category,
                    highRiskAlertTriggered, createdAt, updatedAt
                ) VALUES (
                    'chain-session', 3000, '睡前', NULL, NULL,
                    181, 90, 70, 'SEVERE', 0, 3000, 3000
                )
                """.trimIndent()
            )
            close()
        }

        helper.runMigrationsAndValidate(
            CHAIN_TEST_DB,
            4,
            true,
            AppDatabase.MIGRATION_2_3,
            AppDatabase.MIGRATION_3_4
        ).use { db ->
            db.query(
                "SELECT highRiskAlertTriggered FROM measurement_sessions WHERE id = 'chain-session'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
        }
    }

    @Test
    fun migrate4To5_recomputesCategoryToChineseGuidelineAndInclusiveHighRisk() {
        helper.createDatabase(GUIDELINE_TEST_DB, 4).apply {
            // 旧 ACC/AHA 下 132/83 是 STAGE1；中国指南应改判为正常高值。
            execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, category,
                    highRiskAlertTriggered, createdAt, updatedAt
                ) VALUES (
                    'acc-stage1', 4000, '晨起', 'keep', NULL,
                    132, 83, 70, 'STAGE1', 0, 4000, 4000
                )
                """.trimIndent()
            )
            // 恰好 180/120：旧规则（严格大于）不算高风险，新规则含边界应标记。
            execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, category,
                    highRiskAlertTriggered, createdAt, updatedAt
                ) VALUES (
                    'boundary-180', 5000, '睡前', NULL, NULL,
                    180, 95, 70, 'SEVERE', 0, 5000, 5000
                )
                """.trimIndent()
            )
            // 偏低提示：85/55。
            execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, category,
                    highRiskAlertTriggered, createdAt, updatedAt
                ) VALUES (
                    'low-bp', 6000, '晨起', NULL, NULL,
                    85, 55, 66, 'NORMAL', 0, 6000, 6000
                )
                """.trimIndent()
            )
            close()
        }

        helper.runMigrationsAndValidate(
            GUIDELINE_TEST_DB,
            5,
            true,
            AppDatabase.MIGRATION_4_5
        ).use { db ->
            db.query(
                "SELECT category, highRiskAlertTriggered, note FROM measurement_sessions " +
                    "WHERE id = 'acc-stage1'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("HIGH_NORMAL", cursor.getString(0))
                assertEquals(0, cursor.getInt(1))
                assertEquals("keep", cursor.getString(2))
            }
            db.query(
                "SELECT category, highRiskAlertTriggered FROM measurement_sessions " +
                    "WHERE id = 'boundary-180'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("STAGE3", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
            }
            db.query(
                "SELECT category FROM measurement_sessions WHERE id = 'low-bp'"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("LOW", cursor.getString(0))
            }
        }
    }

    @Test
    fun migrate6To7_infersUnambiguousAverageStrategyWithoutChangingAverages() {
        helper.createDatabase(AVERAGE_STRATEGY_TEST_DB, 6).apply {
            execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, category,
                    highRiskAlertTriggered, createdAt, updatedAt
                ) VALUES
                    ('discard-first', 7000, '晨起', NULL, NULL,
                     120, 80, 60, 'HIGH_NORMAL', 0, 7000, 7000),
                    ('all-readings', 8000, '晨起', NULL, NULL,
                     130, 85, 70, 'HIGH_NORMAL', 0, 8000, 8000),
                    ('pulse-discard', 9000, '晨起', NULL, NULL,
                     120, 80, NULL, 'HIGH_NORMAL', 0, 9000, 9000),
                    ('pulse-tie', 10000, '晨起', NULL, NULL,
                     120, 80, NULL, 'HIGH_NORMAL', 0, 10000, 10000)
                """.trimIndent()
            )
            execSQL(
                """
                INSERT INTO measurement_readings (
                    id, sessionId, orderIndex, systolic, diastolic, pulse
                ) VALUES
                    ('discard-1', 'discard-first', 1, 140, 90, 80),
                    ('discard-2', 'discard-first', 2, 120, 80, 60),
                    ('all-1', 'all-readings', 1, 140, 90, 80),
                    ('all-2', 'all-readings', 2, 120, 80, 60),
                    ('pulse-discard-1', 'pulse-discard', 1, 120, 80, 75),
                    ('pulse-discard-2', 'pulse-discard', 2, 120, 80, NULL),
                    ('pulse-tie-1', 'pulse-tie', 1, 120, 80, NULL),
                    ('pulse-tie-2', 'pulse-tie', 2, 120, 80, NULL)
                """.trimIndent()
            )
            close()
        }

        helper.runMigrationsAndValidate(
            AVERAGE_STRATEGY_TEST_DB,
            7,
            true,
            AppDatabase.MIGRATION_6_7
        ).use { db ->
            db.query(
                "SELECT id, averageStrategy, avgSystolic, avgDiastolic, avgPulse " +
                    "FROM measurement_sessions ORDER BY id"
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("all-readings", cursor.getString(0))
                assertEquals("ALL", cursor.getString(1))
                assertEquals(130, cursor.getInt(2))
                assertEquals(85, cursor.getInt(3))
                assertEquals(70, cursor.getInt(4))

                assertTrue(cursor.moveToNext())
                assertEquals("discard-first", cursor.getString(0))
                assertEquals("DISCARD_FIRST", cursor.getString(1))
                assertEquals(120, cursor.getInt(2))
                assertEquals(80, cursor.getInt(3))
                assertEquals(60, cursor.getInt(4))

                assertTrue(cursor.moveToNext())
                assertEquals("pulse-discard", cursor.getString(0))
                assertEquals("DISCARD_FIRST", cursor.getString(1))
                assertTrue(cursor.isNull(4))

                assertTrue(cursor.moveToNext())
                assertEquals("pulse-tie", cursor.getString(0))
                assertEquals("ALL", cursor.getString(1))
                assertTrue(cursor.isNull(4))
            }
        }
    }

    @Test
    fun migrate9To10_upgradesIndicesBackfillsNotesAndUsesCoveringPlans() {
        helper.createDatabase(V10_TEST_DB, 9).apply {
            execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, averageStrategy, category,
                    highRiskAlertTriggered, createdAt, updatedAt, timePeriod, symptomNote, factorNote
                ) VALUES
                    ('with-note', 1700000000000, '晨起', '头晕记录', NULL,
                     142, 92, 74, 'ALL', 'STAGE1', 0, 1700000000000, 1700000000000, '晨起', '轻微头晕', NULL),
                    ('no-note', 1700000010000, '睡前', NULL, NULL,
                     118, 76, 68, 'ALL', 'NORMAL', 0, 1700000010000, 1700000010000, '睡前', NULL, NULL)
                """.trimIndent()
            )
            execSQL(
                """
                INSERT INTO measurement_readings (
                    id, sessionId, orderIndex, systolic, diastolic, pulse
                ) VALUES
                    ('r-1', 'with-note', 1, 140, 90, 74),
                    ('r-2', 'with-note', 2, 144, 94, 74)
                """.trimIndent()
            )
            execSQL(
                "INSERT INTO medications (id, name, dosage, enabled, createdAt) VALUES (1, '氨氯地平', '5mg', 1, 1700000000000)"
            )
            execSQL(
                "INSERT INTO medication_times (id, medicationId, timeText, active) VALUES (10, 1, '08:00', 1)"
            )
            execSQL(
                "INSERT INTO medication_intake_logs (id, medicationId, timeId, epochDay, takenAt) VALUES (100, 1, 10, 19675, 1700000005000)"
            )
            close()
        }

        helper.runMigrationsAndValidate(
            V10_TEST_DB,
            10,
            true,
            AppDatabase.MIGRATION_9_10
        ).use { db ->
            fun indexNames(table: String): Set<String> = buildSet {
                db.query("PRAGMA index_list('$table')").use { cursor ->
                    val nameIdx = cursor.getColumnIndexOrThrow("name")
                    while (cursor.moveToNext()) add(cursor.getString(nameIdx))
                }
            }
            val sessionIndices = indexNames("measurement_sessions")
            assertTrue("index_measurement_sessions_measuredAt_covering" in sessionIndices)
            assertTrue("index_measurement_sessions_measuredAt" !in sessionIndices)

            val readingIndices = indexNames("measurement_readings")
            assertTrue("index_measurement_readings_sessionId_orderIndex" in readingIndices)
            assertTrue("index_measurement_readings_sessionId" !in readingIndices)

            val logIndices = indexNames("medication_intake_logs")
            assertTrue("index_medication_intake_logs_epochDay_timeId_id" in logIndices)
            assertTrue("index_medication_intake_logs_medicationId_epochDay_timeId_id" in logIndices)
            assertTrue("index_medication_intake_logs_epochDay" !in logIndices)

            // Backfilled session_notes contains ONLY the session with note text.
            db.query("SELECT sessionId, note, symptomNote FROM session_notes").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("with-note", cursor.getString(0))
                assertEquals("头晕记录", cursor.getString(1))
                assertEquals("轻微头晕", cursor.getString(2))
                assertTrue(!cursor.moveToNext())
            }

            // Trigger automatically syncs newly inserted sessions to session_notes and sessions_rev.
            db.execSQL(
                """
                INSERT INTO measurement_sessions (
                    id, measuredAt, scene, note, symptomsJson,
                    avgSystolic, avgDiastolic, avgPulse, averageStrategy, category,
                    highRiskAlertTriggered, createdAt, updatedAt, timePeriod, symptomNote, factorNote
                ) VALUES (
                    'after-mig', 1700000020000, '晨起', '新备注', NULL,
                    124, 80, 70, 'ALL', 'HIGH_NORMAL', 0, 1700000020000, 1700000020000, '晨起', NULL, NULL
                )
                """.trimIndent()
            )
            db.query("SELECT COUNT(*) FROM session_notes WHERE sessionId = 'after-mig'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals(1, c.getInt(0))
            }
            db.query("SELECT value FROM summary_meta WHERE key = 'sessions_rev'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("1", c.getString(0))
            }

            // Room emits explicit conflict policies which also apply inside triggers.
            db.execSQL("UPDATE OR ABORT measurement_sessions SET note = 'edited' WHERE id = 'after-mig'")
            db.execSQL("UPDATE OR IGNORE measurement_sessions SET avgSystolic = 125 WHERE id = 'after-mig'")
            db.query("SELECT note, avgSystolic FROM session_notes WHERE sessionId = 'after-mig'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("edited", c.getString(0))
                assertEquals(125, c.getInt(1))
            }
            db.execSQL("DELETE FROM measurement_sessions WHERE id = 'after-mig'")
            db.query("SELECT value FROM summary_meta WHERE key = 'sessions_rev'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("4", c.getString(0))
            }

            // Verify EXPLAIN QUERY PLAN: 0 TEMP B-TREE and COVERING INDEX on hot queries.
            fun explain(sql: String): String = db.query("EXPLAIN QUERY PLAN $sql").use { c ->
                val idx = c.getColumnIndexOrThrow("detail")
                buildList { while (c.moveToNext()) add(c.getString(idx)) }.joinToString(" | ")
            }
            val latestPlan = explain(
                "SELECT id, measuredAt, avgSystolic, avgDiastolic, category, highRiskAlertTriggered " +
                    "FROM measurement_sessions ORDER BY measuredAt DESC, id ASC LIMIT 1"
            )
            assertTrue(latestPlan, latestPlan.contains("COVERING INDEX index_measurement_sessions_measuredAt_covering"))
            assertTrue(latestPlan, !latestPlan.contains("TEMP B-TREE"))

            val notePlan = explain(
                "SELECT sessionId, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote " +
                    "FROM session_notes WHERE COALESCE(note, '') LIKE '%头晕%' ESCAPE '\\' " +
                    "ORDER BY measuredAt DESC, sessionId ASC LIMIT 50"
            )
            assertTrue(notePlan, notePlan.contains("COVERING INDEX index_session_notes_measuredAt_covering"))
            assertTrue(notePlan, !notePlan.contains("TEMP B-TREE"))

            val medLogPlan = explain(
                "SELECT * FROM medication_intake_logs WHERE medicationId = 1 ORDER BY epochDay ASC, timeId ASC, id ASC"
            )
            assertTrue(medLogPlan, medLogPlan.contains("index_medication_intake_logs_medicationId_epochDay_timeId_id"))
            assertTrue(medLogPlan, !medLogPlan.contains("TEMP B-TREE"))
        }
    }

    companion object {
        private const val TEST_DB = "trend-migration-test"
        private const val RISK_TEST_DB = "risk-migration-test"
        private const val CHAIN_TEST_DB = "chain-migration-test"
        private const val GUIDELINE_TEST_DB = "guideline-migration-test"
        private const val AVERAGE_STRATEGY_TEST_DB = "average-strategy-migration-test"
        private const val V10_TEST_DB = "v10-perf-migration-test"
    }
}
