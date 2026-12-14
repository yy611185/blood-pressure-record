package com.example.bloodpressurerecord.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.bloodpressurerecord.data.db.dao.BloodPressureMeasurementDao
import com.example.bloodpressurerecord.data.db.dao.DailyBpSummaryDao
import com.example.bloodpressurerecord.data.db.dao.MeasurementSessionDao
import com.example.bloodpressurerecord.data.db.dao.MedicationDao
import com.example.bloodpressurerecord.data.db.dao.SessionNoteDao
import com.example.bloodpressurerecord.data.db.dao.UserProfileDao
import com.example.bloodpressurerecord.data.db.entity.BloodPressureMeasurementEntity
import com.example.bloodpressurerecord.data.db.entity.DailyBpSummaryEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementReadingEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementSessionEntity
import com.example.bloodpressurerecord.data.db.entity.MedicationEntity
import com.example.bloodpressurerecord.data.db.entity.MedicationIntakeLogEntity
import com.example.bloodpressurerecord.data.db.entity.MedicationTimeEntity
import com.example.bloodpressurerecord.data.db.entity.SessionNoteEntity
import com.example.bloodpressurerecord.data.db.entity.SummaryMetaEntity
import com.example.bloodpressurerecord.data.db.entity.UserProfileEntity

@Database(
    entities = [
        BloodPressureMeasurementEntity::class,
        MeasurementSessionEntity::class,
        MeasurementReadingEntity::class,
        UserProfileEntity::class,
        MedicationEntity::class,
        MedicationTimeEntity::class,
        MedicationIntakeLogEntity::class,
        DailyBpSummaryEntity::class,
        SummaryMetaEntity::class,
        SessionNoteEntity::class
    ],
    version = 10,
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun measurementDao(): BloodPressureMeasurementDao
    abstract fun measurementSessionDao(): MeasurementSessionDao
    abstract fun userProfileDao(): UserProfileDao
    abstract fun medicationDao(): MedicationDao
    abstract fun dailyBpSummaryDao(): DailyBpSummaryDao
    abstract fun sessionNoteDao(): SessionNoteDao

    @Volatile
    private var triggersInstalled = false

    val dailyBpSummaryMaintainer: DailyBpSummaryMaintainer by lazy {
        DailyBpSummaryMaintainer(this)
    }

    /**
     * 确保物化表触发器已安装（兼容直接用 Room.inMemoryDatabaseBuilder 构造的测试实例）。
     */
    suspend fun ensureTriggersInstalled() {
        if (triggersInstalled) return
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            synchronized(this) {
                if (!triggersInstalled) {
                    installTriggers(openHelper.writableDatabase)
                    triggersInstalled = true
                }
            }
        }
    }

    companion object {
        /**
         * v10 性能优化迁移（严格无损，保留全部历史会话、原始读数、药品与打卡）：
         * 1. measurement_sessions 覆盖索引替代单列 measuredAt 索引，消除最新记录全表扫描与临时 B-Tree；
         * 2. 移除 measurement_readings 冗余左前缀索引 sessionId；
         * 3. medication_intake_logs 增加 (medicationId, epochDay, timeId, id) 与 (epochDay, timeId, id) 索引；
         * 4. 新增 daily_bp_summary + summary_meta 物化日汇总表与 session_notes 紧凑备注侧表及同步触发器。
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS `index_measurement_sessions_measuredAt`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_measurement_sessions_measuredAt_covering` " +
                        "ON `measurement_sessions` (`measuredAt` DESC, `id` ASC, `avgSystolic` ASC, " +
                        "`avgDiastolic` ASC, `avgPulse` ASC, `category` ASC, `highRiskAlertTriggered` ASC)"
                )
                db.execSQL("DROP INDEX IF EXISTS `index_measurement_readings_sessionId`")
                db.execSQL("DROP INDEX IF EXISTS `index_medication_intake_logs_epochDay`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_medication_intake_logs_epochDay_timeId_id` " +
                        "ON `medication_intake_logs` (`epochDay`, `timeId`, `id`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_medication_intake_logs_medicationId_epochDay_timeId_id` " +
                        "ON `medication_intake_logs` (`medicationId`, `epochDay`, `timeId`, `id`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `daily_bp_summary` (
                        `epochDay` INTEGER NOT NULL,
                        `sessionCount` INTEGER NOT NULL,
                        `sumSystolic` INTEGER NOT NULL,
                        `sumDiastolic` INTEGER NOT NULL,
                        `sumPulse` INTEGER NOT NULL,
                        `pulseCount` INTEGER NOT NULL,
                        `minSystolic` INTEGER NOT NULL,
                        `maxSystolic` INTEGER NOT NULL,
                        `minDiastolic` INTEGER NOT NULL,
                        `maxDiastolic` INTEGER NOT NULL,
                        `minPulse` INTEGER,
                        `maxPulse` INTEGER,
                        `highRiskCount` INTEGER NOT NULL,
                        `noteSessionCount` INTEGER NOT NULL,
                        `firstMeasuredAt` INTEGER NOT NULL,
                        `lastMeasuredAt` INTEGER NOT NULL,
                        `morningCount` INTEGER NOT NULL,
                        `morningSumSystolic` INTEGER NOT NULL,
                        `morningSumDiastolic` INTEGER NOT NULL,
                        `eveningCount` INTEGER NOT NULL,
                        `eveningSumSystolic` INTEGER NOT NULL,
                        `eveningSumDiastolic` INTEGER NOT NULL,
                        `daytimeCount` INTEGER NOT NULL,
                        `daytimeSumSystolic` INTEGER NOT NULL,
                        `daytimeSumDiastolic` INTEGER NOT NULL,
                        `nighttimeCount` INTEGER NOT NULL,
                        `nighttimeSumSystolic` INTEGER NOT NULL,
                        `nighttimeSumDiastolic` INTEGER NOT NULL,
                        `countLow` INTEGER NOT NULL,
                        `countNormal` INTEGER NOT NULL,
                        `countHighNormal` INTEGER NOT NULL,
                        `countStage1` INTEGER NOT NULL,
                        `countStage2` INTEGER NOT NULL,
                        `countStage3` INTEGER NOT NULL,
                        `highestSessionId` TEXT NOT NULL,
                        `highestMeasuredAt` INTEGER NOT NULL,
                        `highestSystolic` INTEGER NOT NULL,
                        `highestDiastolic` INTEGER NOT NULL,
                        `highestPulse` INTEGER,
                        `highestCategory` TEXT NOT NULL,
                        `highestContainsHighRisk` INTEGER NOT NULL,
                        `lowestSessionId` TEXT NOT NULL,
                        `lowestMeasuredAt` INTEGER NOT NULL,
                        `lowestSystolic` INTEGER NOT NULL,
                        `lowestDiastolic` INTEGER NOT NULL,
                        `lowestPulse` INTEGER,
                        `lowestCategory` TEXT NOT NULL,
                        `lowestContainsHighRisk` INTEGER NOT NULL,
                        PRIMARY KEY(`epochDay`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `summary_meta` (
                        `key` TEXT NOT NULL,
                        `value` TEXT NOT NULL,
                        PRIMARY KEY(`key`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `session_notes` (
                        `sessionId` TEXT NOT NULL,
                        `measuredAt` INTEGER NOT NULL,
                        `avgSystolic` INTEGER NOT NULL,
                        `avgDiastolic` INTEGER NOT NULL,
                        `note` TEXT,
                        `symptomNote` TEXT,
                        `factorNote` TEXT,
                        PRIMARY KEY(`sessionId`),
                        FOREIGN KEY(`sessionId`) REFERENCES `measurement_sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_session_notes_measuredAt_covering` " +
                        "ON `session_notes` (`measuredAt` DESC, `sessionId` ASC, `avgSystolic` ASC, " +
                        "`avgDiastolic` ASC, `note` ASC, `symptomNote` ASC, `factorNote` ASC)"
                )
                db.execSQL(
                    """
                    INSERT OR REPLACE INTO `session_notes` (
                        `sessionId`, `measuredAt`, `avgSystolic`, `avgDiastolic`, `note`, `symptomNote`, `factorNote`
                    )
                    SELECT `id`, `measuredAt`, `avgSystolic`, `avgDiastolic`, `note`, `symptomNote`, `factorNote`
                    FROM `measurement_sessions`
                    WHERE `note` IS NOT NULL OR `symptomNote` IS NOT NULL OR `factorNote` IS NOT NULL
                    """.trimIndent()
                )
                db.execSQL(
                    "INSERT OR REPLACE INTO `summary_meta` (`key`, `value`) " +
                        "VALUES ('${DailyBpSummaryMaintainer.KEY_NOTES_INITIALIZED}', '1')"
                )
                installTriggers(db)
            }
        }

        /** 仅扩展新流程字段，保留历史代表值、平均策略和原始数据。 */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE measurement_sessions ADD COLUMN timePeriod TEXT")
                db.execSQL("ALTER TABLE measurement_sessions ADD COLUMN symptomNote TEXT")
                db.execSQL("ALTER TABLE measurement_sessions ADD COLUMN factorNote TEXT")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE medication_times ADD COLUMN active INTEGER NOT NULL DEFAULT 1")
            }
        }

        fun installTriggers(db: SupportSQLiteDatabase) {
            // SQLite applies the outer Room statement's OR ABORT / OR IGNORE to
            // trigger inserts too. Avoid a conflict even when the revision exists.
            val key = DailyBpSummaryMaintainer.KEY_SESSIONS_REV
            val advanceRevision = """
                UPDATE summary_meta SET value = CAST(CAST(value AS INTEGER) + 1 AS TEXT)
                WHERE key = '$key';
                INSERT INTO summary_meta(key, value)
                SELECT '$key', '1' WHERE NOT EXISTS (SELECT 1 FROM summary_meta WHERE key = '$key');
            """.trimIndent()
            for (event in listOf("insert", "update", "delete")) {
                db.execSQL("DROP TRIGGER IF EXISTS trg_measurement_sessions_after_$event")
            }
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_measurement_sessions_v2_after_insert
                AFTER INSERT ON measurement_sessions
                BEGIN
                    $advanceRevision
                    DELETE FROM session_notes WHERE sessionId = NEW.id;
                    INSERT INTO session_notes(sessionId, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote)
                    SELECT NEW.id, NEW.measuredAt, NEW.avgSystolic, NEW.avgDiastolic, NEW.note, NEW.symptomNote, NEW.factorNote
                    WHERE NEW.note IS NOT NULL OR NEW.symptomNote IS NOT NULL OR NEW.factorNote IS NOT NULL;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_measurement_sessions_v2_after_update
                AFTER UPDATE ON measurement_sessions
                BEGIN
                    $advanceRevision
                    DELETE FROM session_notes WHERE sessionId = OLD.id;
                    INSERT OR REPLACE INTO session_notes(sessionId, measuredAt, avgSystolic, avgDiastolic, note, symptomNote, factorNote)
                    SELECT NEW.id, NEW.measuredAt, NEW.avgSystolic, NEW.avgDiastolic, NEW.note, NEW.symptomNote, NEW.factorNote
                    WHERE NEW.note IS NOT NULL OR NEW.symptomNote IS NOT NULL OR NEW.factorNote IS NOT NULL;
                END
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS trg_measurement_sessions_v2_after_delete
                AFTER DELETE ON measurement_sessions
                BEGIN
                    $advanceRevision
                    DELETE FROM session_notes WHERE sessionId = OLD.id;
                END
                """.trimIndent()
            )
        }

        private fun applyPerformancePragmas(db: SupportSQLiteDatabase) {
            runCatching { db.execSQL("PRAGMA synchronous = NORMAL") }
            runCatching { db.execSQL("PRAGMA temp_store = MEMORY") }
            runCatching { db.query("PRAGMA mmap_size = 33554432").use { it.moveToFirst() } }
            runCatching { db.query("PRAGMA busy_timeout = 5000").use { it.moveToFirst() } }
            runCatching { db.execSQL("PRAGMA optimize") }
        }

        fun create(context: Context): AppDatabase {
            return Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                "blood_pressure_record.db"
            ).setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        applyPerformancePragmas(db)
                        installTriggers(db)
                    }
                })
                .addMigrations(
                    MIGRATION_1_2,
                    MIGRATION_2_3,
                    MIGRATION_3_4,
                    MIGRATION_4_5,
                    MIGRATION_5_6,
                    MIGRATION_6_7,
                    MIGRATION_7_8,
                    MIGRATION_8_9,
                    MIGRATION_9_10
                ).build()
        }

        /**
         * v7：把每条记录采用的平均策略持久化。
         *
         * 旧记录先以 ALL 为默认值，再仅对“弃用第一组能匹配已存三项平均值、
         * 全部平均不能匹配”的记录回填 DISCARD_FIRST。两种策略结果相同的记录
         * 保留 ALL，不会改变任何已存平均值。
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `measurement_sessions` " +
                        "ADD COLUMN `averageStrategy` TEXT NOT NULL DEFAULT 'ALL'"
                )
                db.execSQL(
                    """
                    UPDATE measurement_sessions
                    SET averageStrategy = 'DISCARD_FIRST'
                    WHERE (
                        SELECT COUNT(*)
                        FROM measurement_readings
                        WHERE measurement_readings.sessionId = measurement_sessions.id
                    ) >= 2
                    AND avgSystolic = (
                        SELECT CAST(AVG(systolic) + 0.5 AS INTEGER)
                        FROM measurement_readings
                        WHERE measurement_readings.sessionId = measurement_sessions.id
                          AND orderIndex > (
                              SELECT MIN(first_reading.orderIndex)
                              FROM measurement_readings AS first_reading
                              WHERE first_reading.sessionId = measurement_sessions.id
                          )
                    )
                    AND avgDiastolic = (
                        SELECT CAST(AVG(diastolic) + 0.5 AS INTEGER)
                        FROM measurement_readings
                        WHERE measurement_readings.sessionId = measurement_sessions.id
                          AND orderIndex > (
                              SELECT MIN(first_reading.orderIndex)
                              FROM measurement_readings AS first_reading
                              WHERE first_reading.sessionId = measurement_sessions.id
                          )
                    )
                    AND avgPulse IS (
                        SELECT CAST(AVG(pulse) + 0.5 AS INTEGER)
                        FROM measurement_readings
                        WHERE measurement_readings.sessionId = measurement_sessions.id
                          AND orderIndex > (
                              SELECT MIN(first_reading.orderIndex)
                              FROM measurement_readings AS first_reading
                              WHERE first_reading.sessionId = measurement_sessions.id
                          )
                    )
                    AND NOT (
                        avgSystolic = (
                            SELECT CAST(AVG(systolic) + 0.5 AS INTEGER)
                            FROM measurement_readings
                            WHERE measurement_readings.sessionId = measurement_sessions.id
                        )
                        AND avgDiastolic = (
                            SELECT CAST(AVG(diastolic) + 0.5 AS INTEGER)
                            FROM measurement_readings
                            WHERE measurement_readings.sessionId = measurement_sessions.id
                        )
                        AND avgPulse IS (
                            SELECT CAST(AVG(pulse) + 0.5 AS INTEGER)
                            FROM measurement_readings
                            WHERE measurement_readings.sessionId = measurement_sessions.id
                        )
                    )
                    """.trimIndent()
                )
            }
        }

        /** v6：新增服药提醒相关三张表（药品、服药时间、每日勾选历史）。 */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `medications` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `dosage` TEXT NOT NULL,
                        `enabled` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `medication_times` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `medicationId` INTEGER NOT NULL,
                        `timeText` TEXT NOT NULL,
                        FOREIGN KEY(`medicationId`) REFERENCES `medications`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_medication_times_medicationId` " +
                        "ON `medication_times` (`medicationId`)"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `medication_intake_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `medicationId` INTEGER NOT NULL,
                        `timeId` INTEGER NOT NULL,
                        `epochDay` INTEGER NOT NULL,
                        `takenAt` INTEGER NOT NULL,
                        FOREIGN KEY(`timeId`) REFERENCES `medication_times`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_medication_intake_logs_timeId_epochDay` " +
                        "ON `medication_intake_logs` (`timeId`, `epochDay`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_medication_intake_logs_epochDay` " +
                        "ON `medication_intake_logs` (`epochDay`)"
                )
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `measurement_sessions` (
                        `id` TEXT NOT NULL,
                        `measuredAt` INTEGER NOT NULL,
                        `scene` TEXT NOT NULL,
                        `note` TEXT,
                        `symptomsJson` TEXT,
                        `avgSystolic` INTEGER NOT NULL,
                        `avgDiastolic` INTEGER NOT NULL,
                        `avgPulse` INTEGER,
                        `category` TEXT NOT NULL,
                        `highRiskAlertTriggered` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `measurement_readings` (
                        `id` TEXT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `orderIndex` INTEGER NOT NULL,
                        `systolic` INTEGER NOT NULL,
                        `diastolic` INTEGER NOT NULL,
                        `pulse` INTEGER,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`sessionId`) REFERENCES `measurement_sessions`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_measurement_readings_sessionId` ON `measurement_readings` (`sessionId`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_measurement_readings_sessionId_orderIndex` ON `measurement_readings` (`sessionId`, `orderIndex`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `user_profile` (
                        `id` INTEGER NOT NULL,
                        `name` TEXT,
                        `age` INTEGER,
                        `gender` TEXT,
                        `targetSystolic` INTEGER,
                        `targetDiastolic` INTEGER,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_measurement_sessions_measuredAt` " +
                        "ON `measurement_sessions` (`measuredAt`)"
                )
            }
        }

        /**
         * v5：分级标准从 ACC/AHA 切换为《中国高血压防治指南》，
         * 高风险急症阈值改为含边界（≥180 / ≥120）。
         * 从已存的平均值和原始读数无损重算 category 与 highRiskAlertTriggered，
         * 与 [BloodPressureRules] 保持同一套规则。
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    UPDATE measurement_sessions
                    SET category =
                        CASE
                            WHEN avgSystolic >= 180 OR avgDiastolic >= 110 THEN 'STAGE3'
                            WHEN avgSystolic >= 160 OR avgDiastolic >= 100 THEN 'STAGE2'
                            WHEN avgSystolic >= 140 OR avgDiastolic >= 90 THEN 'STAGE1'
                            WHEN avgSystolic >= 120 OR avgDiastolic >= 80 THEN 'HIGH_NORMAL'
                            WHEN avgSystolic < 90 OR avgDiastolic < 60 THEN 'LOW'
                            ELSE 'NORMAL'
                        END
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    UPDATE measurement_sessions
                    SET highRiskAlertTriggered =
                        CASE
                            WHEN avgSystolic >= 180 OR avgDiastolic >= 120 THEN 1
                            WHEN EXISTS (
                                SELECT 1
                                FROM measurement_readings
                                WHERE measurement_readings.sessionId = measurement_sessions.id
                                  AND (
                                      measurement_readings.systolic >= 180
                                      OR measurement_readings.diastolic >= 120
                                  )
                            ) THEN 1
                            ELSE 0
                        END
                    """.trimIndent()
                )
            }
        }

        /**
         * 旧版本只按平均值写入 highRiskAlertTriggered。
         * v4 保留物理列名，但把内容无损修正为“原始任一组或平均值为高风险”。
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    UPDATE measurement_sessions
                    SET highRiskAlertTriggered =
                        CASE
                            WHEN avgSystolic > 180 OR avgDiastolic > 120 THEN 1
                            WHEN EXISTS (
                                SELECT 1
                                FROM measurement_readings
                                WHERE measurement_readings.sessionId = measurement_sessions.id
                                  AND (
                                      measurement_readings.systolic > 180
                                      OR measurement_readings.diastolic > 120
                                  )
                            ) THEN 1
                            ELSE 0
                        END
                    """.trimIndent()
                )
            }
        }
    }
}
