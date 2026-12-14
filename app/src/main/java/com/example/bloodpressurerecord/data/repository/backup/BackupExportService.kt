package com.example.bloodpressurerecord.data.repository.backup

import androidx.sqlite.db.SimpleSQLiteQuery
import com.example.bloodpressurerecord.data.datastore.AppSettings
import com.example.bloodpressurerecord.data.datastore.AppSettingsStore
import com.example.bloodpressurerecord.data.db.dao.BloodPressureMeasurementDao
import com.example.bloodpressurerecord.data.db.dao.LegacyBloodPressureRecordRow
import com.example.bloodpressurerecord.data.db.dao.MeasurementSessionDao
import com.example.bloodpressurerecord.data.db.dao.MedicationDao
import com.example.bloodpressurerecord.data.db.dao.UserProfileDao
import com.example.bloodpressurerecord.data.db.entity.BloodPressureMeasurementEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementSessionWithReadings
import com.example.bloodpressurerecord.data.db.entity.UserProfileEntity
import com.example.bloodpressurerecord.domain.calculator.MeasurementDerivation
import com.example.bloodpressurerecord.domain.model.AverageStrategy
import com.example.bloodpressurerecord.domain.model.ReadingValue
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class BackupExportService(
    private val sessionDao: MeasurementSessionDao,
    private val measurementDao: BloodPressureMeasurementDao,
    private val userProfileDao: UserProfileDao,
    private val appSettingsStore: AppSettingsStore,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val medicationDao: MedicationDao? = null
) {
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    suspend fun buildPayload(appName: String, appVersion: String): BackupExportPayload {
        val payload = buildSnapshot(appName, appVersion)
        require(payload.measurements.size <= BackupImportLimits.MAX_RECORDS &&
            payload.medications.size <= BackupImportLimits.MAX_MEDICATIONS &&
            payload.medicationTimes.size <= BackupImportLimits.MAX_MEDICATION_TIMES &&
            payload.medicationLogs.size <= BackupImportLimits.MAX_MEDICATION_LOGS) {
            "测量或用药数据超过单卷上限，请使用数据管理页面的分卷导出。"
        }
        return payload
    }

    suspend fun buildExportPlan(appName: String, appVersion: String): BackupExportPlan =
        BackupExportPlan.fromSortedSnapshot(buildSnapshot(appName, appVersion, forPlan = true))

    private suspend fun buildSnapshot(appName: String, appVersion: String, forPlan: Boolean = false): BackupExportPayload = withContext(Dispatchers.IO) {
        // Only legacy entries need a lookup table. Sessions already have unique primary keys.
        val legacyById = linkedMapOf<String, BackupMeasurementRow>()
        val legacyCount = appendLegacyRows(legacyById, { first, limit ->
            measurementDao.exportPage(first, limit)
        }, { it.id }, { toMeasurementRow(it) })
        val recordCount = if (measurementDao.tableExists("blood_pressure_records") > 0) {
            appendLegacyRows(legacyById, { first, limit ->
                measurementDao.getLegacyBloodPressureRecords(SimpleSQLiteQuery(
                    """SELECT id, memberName, systolic, diastolic, pulse, measuredAtMillis, level, remark
                       FROM blood_pressure_records WHERE id >= ? ORDER BY id LIMIT ?""",
                    arrayOf(first, limit)
                ))
            }, { it.id }, { toMeasurementRow(it) })
        } else 0
        val measurementRows = ArrayList<BackupMeasurementRow>()
        var readingCount = 0
        sessionDao.forEachExportSession { session ->
            legacyById.remove(session.session.id)
            measurementRows.add(toMeasurementRow(session))
            readingCount += session.readings.size
        }
        val sessionCount = measurementRows.size
        measurementRows.addAll(legacyById.values)
        legacyById.clear()
        measurementRows.sortWith(if (forPlan) BackupExportPlan.rowOrder else compareBy { it.measuredAt })
        val medicationsWithTimes = medicationDao?.getMedicationsWithTimes().orEmpty()
        val medicationRows = medicationsWithTimes.map { item ->
            BackupMedicationRow(
                backupId = "medication:${item.medication.id}",
                name = item.medication.name,
                dosage = item.medication.dosage,
                enabled = item.medication.enabled,
                createdAt = item.medication.createdAt
            )
        }
        val medicationTimeRows = medicationsWithTimes.flatMap { item ->
            item.times.map { time ->
                BackupMedicationTimeRow(
                    backupId = "medication_time:${time.id}",
                    medicationBackupId = "medication:${item.medication.id}",
                    timeText = time.timeText,
                    active = time.active
                )
            }
        }
        val timeIds = medicationTimeRows.mapTo(hashSetOf()) { it.backupId }
        val medicationLogRows = mutableListOf<BackupMedicationLogRow>()
        medicationDao?.forEachExportLog { log ->
            val timeBackupId = "medication_time:${log.timeId}"
            if (timeBackupId in timeIds) {
                medicationLogRows += BackupMedicationLogRow(timeBackupId, log.epochDay, log.takenAt)
            }
        }
        val settings = appSettingsStore.settingsFlow.first()
        val profile = userProfileDao.getProfile()
        val exportedAt = formatDateTime(clockMillis())
        val diagnostics = BackupExportDiagnostics(
            sessionCount = sessionCount,
            readingCount = readingCount,
            legacyBpMeasurementCount = legacyCount,
            legacyBloodPressureRecordCount = recordCount
        )

        BackupExportPayload(
            instructions = buildInstructions(),
            measurements = measurementRows,
            readings = ExportReadings(measurementRows),
            userProfile = buildUserProfileItems(profile, settings),
            meta = buildMetaItems(
                appName = appName,
                appVersion = appVersion,
                exportedAt = exportedAt,
                totalRecords = measurementRows.size,
                diagnostics = diagnostics
            ),
            diagnostics = diagnostics,
            medications = medicationRows,
            medicationTimes = medicationTimeRows,
            medicationLogs = medicationLogRows
        )
    }

    private suspend fun <T> appendLegacyRows(
        rows: MutableMap<String, BackupMeasurementRow>,
        fetch: suspend (Long, Int) -> List<T>,
        id: (T) -> Long,
        convert: (T) -> BackupMeasurementRow
    ): Int {
        val pageSize = 256
        var first = Long.MIN_VALUE
        var count = 0
        while (true) {
            val page = fetch(first, pageSize)
            for (item in page) {
                val row = convert(item)
                rows.putIfAbsent(row.recordId, row)
            }
            count += page.size
            if (page.size < pageSize || id(page.last()) == Long.MAX_VALUE) return count
            first = id(page.last()) + 1
        }
    }

    private fun toMeasurementRow(item: MeasurementSessionWithReadings): BackupMeasurementRow {
        val session = item.session
        val rawReadings = item.readings
        val sortedReadings = if (rawReadings.size <= 1) {
            rawReadings.map { BackupReadingValue(it.systolic, it.diastolic, it.pulse) }
        } else {
            rawReadings
                .sortedBy { it.orderIndex }
                .map { reading ->
                    BackupReadingValue(
                        systolic = reading.systolic,
                        diastolic = reading.diastolic,
                        pulse = reading.pulse
                    )
                }
        }
        val measuredAtText = formatDateTime(session.measuredAt)
        return BackupMeasurementRow(
            recordId = session.id,
            measuredAt = measuredAtText,
            date = measuredAtText.substring(0, 10),
            time = measuredAtText.substring(11, 16),
            groupCount = sortedReadings.size,
            readings = sortedReadings,
            // 这里必须导出保存时的派生值，不能按默认 ALL 策略重新计算。
            avgSystolic = session.avgSystolic,
            avgDiastolic = session.avgDiastolic,
            avgPulse = session.avgPulse,
            averageStrategy = session.averageStrategy,
            level = session.category,
            highAlert = session.containsHighRiskReading,
            scene = session.scene,
            symptomsJson = session.symptomsJson,
            note = session.note,
            createdAt = formatDateTime(session.createdAt),
            updatedAt = formatDateTime(session.updatedAt),
            timePeriod = session.timePeriod,
            symptomNote = session.symptomNote,
            factorNote = session.factorNote
        )
    }

    private fun toMeasurementRow(item: BloodPressureMeasurementEntity): BackupMeasurementRow {
        val measuredAtText = formatDateTime(item.measuredAtMillis)
        return BackupMeasurementRow(
            recordId = "bp_measurements:${item.id}",
            measuredAt = measuredAtText,
            date = measuredAtText.substring(0, 10),
            time = measuredAtText.substring(11, 16),
            groupCount = 1,
            readings = listOf(BackupReadingValue(item.systolic, item.diastolic, item.pulse)),
            avgSystolic = item.systolic,
            avgDiastolic = item.diastolic,
            avgPulse = item.pulse,
            averageStrategy = AverageStrategy.ALL.name,
            level = item.level,
            highAlert = MeasurementDerivation.derive(
                listOf(ReadingValue(item.systolic, item.diastolic, item.pulse))
            ).containsHighRiskReading,
            scene = "旧版导入",
            symptomsJson = null,
            note = "兼容旧版单次记录；成员：${item.memberName}",
            createdAt = null,
            updatedAt = null
        )
    }

    private fun toMeasurementRow(item: LegacyBloodPressureRecordRow): BackupMeasurementRow {
        val measuredAtText = formatDateTime(item.measuredAtMillis)
        return BackupMeasurementRow(
            recordId = "blood_pressure_records:${item.id}",
            measuredAt = measuredAtText,
            date = measuredAtText.substring(0, 10),
            time = measuredAtText.substring(11, 16),
            groupCount = 1,
            readings = listOf(BackupReadingValue(item.systolic, item.diastolic, item.pulse)),
            avgSystolic = item.systolic,
            avgDiastolic = item.diastolic,
            avgPulse = item.pulse,
            averageStrategy = AverageStrategy.ALL.name,
            level = item.level.orEmpty(),
            highAlert = MeasurementDerivation.derive(
                listOf(ReadingValue(item.systolic, item.diastolic, item.pulse))
            ).containsHighRiskReading,
            scene = "旧版导入",
            symptomsJson = null,
            note = item.remark.orEmpty().ifBlank { "兼容旧版单次记录；成员：${item.memberName.orEmpty()}" },
            createdAt = null,
            updatedAt = null
        )
    }

    private fun buildInstructions(): List<Pair<String, String>> = listOf(
        "文件用途" to "用于家庭血压记录的本地备份与换机迁移。",
        "数据来源" to "数据仅来自本机本地数据库，不包含云端或服务器数据。",
        "注意事项" to "请尽量不要修改工作表名称和列名，以便未来版本稳定导回。",
        "隐私说明" to "导出文件只会交给你选择的 Android 文件位置或文件提供方（可能包含你主动选择的云盘）；应用不会自行上传服务器，Android 系统自动备份已关闭。",
        "备份责任" to "卸载前请主动导出备份；未导出的本地数据可能丢失，应用无法保证数据永不丢失。",
        "医疗声明" to "本文件仅供健康记录参考，不替代专业医疗诊断或治疗建议。"
    )

    private fun buildUserProfileItems(
        profile: UserProfileEntity?,
        settings: AppSettings
    ): List<BackupUserProfileItem> {
        val reminderEnabled = settings.morningReminderEnabled || settings.eveningReminderEnabled
        val reminderTime = buildList {
            if (settings.morningReminderEnabled) add("morning ${settings.morningReminderTime}")
            if (settings.eveningReminderEnabled) add("evening ${settings.eveningReminderTime}")
        }.joinToString("; ")

        return listOf(
            BackupUserProfileItem("name", profile?.name),
            BackupUserProfileItem("age", profile?.age?.toString()),
            BackupUserProfileItem("sex", profile?.gender),
            BackupUserProfileItem("target_sys", profile?.targetSystolic?.toString()),
            BackupUserProfileItem("target_dia", profile?.targetDiastolic?.toString()),
            BackupUserProfileItem("reminder_enabled", reminderEnabled.toString()),
            BackupUserProfileItem("reminder_time", reminderTime.ifBlank { null }),
            BackupUserProfileItem("display_show_target_line", settings.showTrendChart.toString()),
            BackupUserProfileItem("large_text_enabled", settings.largeTextEnabled.toString()),
            BackupUserProfileItem("high_risk_alert_enabled", settings.highRiskAlertEnabled.toString()),
            BackupUserProfileItem("discard_first_reading", settings.discardFirstReading.toString()),
            BackupUserProfileItem("show_trend_chart", settings.showTrendChart.toString()),
            BackupUserProfileItem("appearance_mode", settings.appearanceMode),
            BackupUserProfileItem("show_buddy", settings.showBuddy.toString()),
            BackupUserProfileItem("morning_reminder_enabled", settings.morningReminderEnabled.toString()),
            BackupUserProfileItem("morning_reminder_time", settings.morningReminderTime),
            BackupUserProfileItem("evening_reminder_enabled", settings.eveningReminderEnabled.toString()),
            BackupUserProfileItem("evening_reminder_time", settings.eveningReminderTime),
            BackupUserProfileItem("medication_reminder_enabled", settings.medicationReminderEnabled.toString())
        )
    }

    private fun buildMetaItems(
        appName: String,
        appVersion: String,
        exportedAt: String,
        totalRecords: Int,
        diagnostics: BackupExportDiagnostics
    ): List<BackupMetaItem> = listOf(
        BackupMetaItem("app_name", appName),
        BackupMetaItem("app_version", appVersion),
        BackupMetaItem("export_format_version", EXPORT_FORMAT_VERSION.toString()),
        BackupMetaItem("exported_at", exportedAt),
        BackupMetaItem("timezone", zoneId.id),
        BackupMetaItem("total_records", totalRecords.toString()),
        BackupMetaItem("measurement_sessions_count", diagnostics.sessionCount.toString()),
        BackupMetaItem("measurement_readings_count", diagnostics.readingCount.toString()),
        BackupMetaItem("legacy_bp_measurements_count", diagnostics.legacyBpMeasurementCount.toString()),
        BackupMetaItem("legacy_blood_pressure_records_count", diagnostics.legacyBloodPressureRecordCount.toString()),
        BackupMetaItem("source", "room_local_db")
    )

    private fun formatDateTime(epochMillis: Long): String {
        return Instant.ofEpochMilli(epochMillis).atZone(zoneId).format(dateTimeFormatter)
    }

    companion object {
        const val EXPORT_FORMAT_VERSION = 6
    }
}
