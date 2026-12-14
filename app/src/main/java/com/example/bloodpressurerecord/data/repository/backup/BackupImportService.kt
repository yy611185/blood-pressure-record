package com.example.bloodpressurerecord.data.repository.backup

import androidx.room.withTransaction
import com.example.bloodpressurerecord.data.datastore.AppSettingsStore
import com.example.bloodpressurerecord.data.datastore.AppSettings
import com.example.bloodpressurerecord.data.db.AppDatabase
import com.example.bloodpressurerecord.data.db.entity.MeasurementReadingEntity
import com.example.bloodpressurerecord.data.db.entity.MeasurementSessionEntity
import com.example.bloodpressurerecord.data.db.entity.UserProfileEntity
import com.example.bloodpressurerecord.data.db.entity.MedicationEntity
import com.example.bloodpressurerecord.data.db.entity.MedicationTimeEntity
import com.example.bloodpressurerecord.data.db.entity.MedicationIntakeLogEntity
import com.example.bloodpressurerecord.domain.calculator.MeasurementInputRules
import com.example.bloodpressurerecord.domain.calculator.MeasurementDerivation
import com.example.bloodpressurerecord.domain.calculator.CategoryCalculator
import com.example.bloodpressurerecord.domain.calculator.BloodPressureRules
import com.example.bloodpressurerecord.domain.model.AverageStrategy
import com.example.bloodpressurerecord.domain.model.BloodPressureCategory
import com.example.bloodpressurerecord.domain.model.ReadingValue
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray

object BackupImportLimits {
    const val MAX_FILE_BYTES = 10 * 1024 * 1024
    const val MAX_RECORDS = 5_000
    const val MAX_MEDICATIONS = 1_000
    const val MAX_MEDICATION_TIMES = 10_000
    const val MAX_MEDICATION_LOGS = 50_000
    const val MAX_TOTAL_READING_ROWS = MAX_RECORDS * MeasurementInputRules.MAX_READING_COUNT
    const val MAX_RECORD_ID_LENGTH = 200
    const val MAX_ZIP_ENTRIES = 512
    const val MAX_UNCOMPRESSED_ENTRY_BYTES = 64L * 1024 * 1024
    const val MAX_TOTAL_UNCOMPRESSED_BYTES = 128L * 1024 * 1024
    const val MAX_WORKSHEET_XML_ENTRIES = 64
    const val MIN_INFLATE_RATIO = 0.01
    const val EARLY_RATIO_CHECK_BYTES = 1024L * 1024L
}

enum class BackupImportErrorCode {
    INVALID_TIME,
    FUTURE_MEASUREMENT_TIME,
    INVALID_READING_COUNT,
    INVALID_READING,
    DUPLICATE_READING_ORDER,
    INVALID_AVERAGE_STRATEGY,
    SETTINGS_NOT_RESTORED
}

data class BackupImportError(
    val code: BackupImportErrorCode,
    val sourceRowNumber: Int?,
    val message: String
)

data class BackupImportResult(
    val insertedCount: Int,
    val replacedCount: Int,
    val correctedCount: Int,
    val skippedCount: Int,
    val readingCount: Int,
    val errors: List<BackupImportError>,
    val medicationCount: Int = 0,
    val medicationTimeCount: Int = 0,
    val medicationLogCount: Int = 0
) {
    val errorCount: Int
        get() = errors.size

    fun toUserMessage(): String {
        val settingsWarning = if (errors.any { it.code == BackupImportErrorCode.SETTINGS_NOT_RESTORED }) {
            " 选定内容已导入，但设置恢复失败。"
        } else {
            ""
        }
        val summaryParts = buildList {
            add("新增 $insertedCount 条")
            add("覆盖 $replacedCount 条")
            if (correctedCount > 0) add("自动修正 $correctedCount 条")
            if (skippedCount > 0) add("跳过 $skippedCount 条")
            if (errorCount > 0) add("校验异常 $errorCount 条")
        }.joinToString("，")
        return "备份导入完成：$summaryParts。" +
            settingsWarning + if (medicationCount > 0 || medicationLogCount > 0) {
                " 已恢复药品 $medicationCount 种、时间点 $medicationTimeCount 个、打卡 $medicationLogCount 条。"
            } else ""
    }
}

data class BackupImportOptions(
    val importMeasurements: Boolean = true,
    val restoreUserProfile: Boolean = false,
    val restoreDisplaySettings: Boolean = false,
    val restoreReminderSettings: Boolean = false,
    val restoreMedications: Boolean = false
) {
    val hasSelection: Boolean
        get() = importMeasurements || restoreUserProfile || restoreDisplaySettings ||
            restoreReminderSettings || restoreMedications
}

class BackupImportPreview internal constructor(
    val validRecordCount: Int,
    val insertedCount: Int,
    val replacedCount: Int,
    val correctedCount: Int,
    val skippedCount: Int,
    val readingCount: Int,
    val errors: List<BackupImportError>,
    val changesName: Boolean,
    val changesAgeAndGender: Boolean,
    val changesTargetPressure: Boolean,
    val changesDisplaySettings: Boolean,
    val changesReminderTimes: Boolean,
    val changesReminderEnabled: Boolean,
    val medicationCount: Int,
    val medicationTimeCount: Int,
    val medicationLogCount: Int,
    internal val preparedRecords: List<PreparedImportRecord>,
    internal val userProfile: Map<String, String>,
    internal val medications: List<BackupMedicationRow>,
    internal val medicationTimes: List<BackupMedicationTimeRow>,
    internal val medicationLogs: List<BackupMedicationLogRow>
) {
    var volumeDescription: String? = null
        internal set
    val hasSettings: Boolean get() = userProfile.isNotEmpty()
    val hasMedicationReminderSetting: Boolean
        get() = userProfile["medication_reminder_enabled"]?.toBooleanStrictOrNull() != null
    val errorCount: Int
        get() = errors.size
    val importedSessionIds: Set<String>
        get() = preparedRecords.mapTo(linkedSetOf()) { it.session.id }
}

internal data class PreparedImportRecord(
    val session: MeasurementSessionEntity,
    val readings: List<MeasurementReadingEntity>,
    val wasCorrected: Boolean
)

class BackupImportService(
    private val database: AppDatabase,
    private val appSettingsStore: AppSettingsStore,
    private val beforeRecordWrite: (Int) -> Unit = {},
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    /** 兼容旧调用方：完整导入等价于预览后勾选所有可恢复内容并提交。 */
    suspend fun importXlsx(inputStream: InputStream, passphrase: CharArray? = null): BackupImportResult {
        return commitImport(
            previewXlsx(inputStream, passphrase),
            BackupImportOptions(
                importMeasurements = true,
                restoreUserProfile = true,
                restoreDisplaySettings = true,
                restoreReminderSettings = true,
                restoreMedications = true
            )
        )
    }

    suspend fun previewXlsx(
        inputStream: InputStream,
        passphrase: CharArray? = null
    ): BackupImportPreview = withContext(Dispatchers.IO) {
        val document = BackupFileReader().readXlsx(
            SizeLimitedInputStream(inputStream, BackupImportLimits.MAX_FILE_BYTES),
            passphrase
        )
        validateMedicationDocument(document)
        val zone = document.meta["timezone"]
            ?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: throw BackupFormatException("备份时区无效，未执行导入")

        val errors = mutableListOf<BackupImportError>()
        val validationNow = nowMillis()
        val preparedRecords = document.measurements.mapNotNull { source ->
            prepareRecord(source, zone, validationNow, errors)
        }
        val skippedCount = document.measurements.size - preparedRecords.size
        val dao = database.measurementSessionDao()
        val existingIds = hashSetOf<String>()
        preparedRecords.map { it.session.id }
            .chunked(DATABASE_BATCH_SIZE)
            .forEach { ids -> existingIds += dao.getExistingSessionIds(ids) }
        val currentProfile = database.userProfileDao().getProfile()
        val currentSettings = appSettingsStore.settingsFlow.first()
        BackupImportPreview(
            validRecordCount = preparedRecords.size,
            insertedCount = preparedRecords.count { it.session.id !in existingIds },
            replacedCount = preparedRecords.count { it.session.id in existingIds },
            correctedCount = preparedRecords.count { it.wasCorrected },
            skippedCount = skippedCount,
            readingCount = preparedRecords.sumOf { it.readings.size },
            errors = errors.toList(),
            changesName = document.userProfile.isNotEmpty() && document.userProfile["name"].nonBlank() != currentProfile?.name,
            changesAgeAndGender = document.userProfile.isNotEmpty() &&
                (document.userProfile["age"].toIntOrNullSafe() != currentProfile?.age ||
                document.userProfile["sex"].nonBlank() != currentProfile?.gender),
            changesTargetPressure = document.userProfile.isNotEmpty() &&
                (document.userProfile["target_sys"].toIntOrNullSafe() != currentProfile?.targetSystolic ||
                document.userProfile["target_dia"].toIntOrNullSafe() != currentProfile?.targetDiastolic),
            changesDisplaySettings = displaySettingsDiffer(document.userProfile, currentSettings),
            changesReminderTimes = reminderTimesDiffer(document.userProfile, currentSettings),
            changesReminderEnabled = reminderEnabledDiffer(document.userProfile, currentSettings),
            medicationCount = document.medications.size,
            medicationTimeCount = document.medicationTimes.size,
            medicationLogCount = document.medicationLogs.size,
            preparedRecords = preparedRecords,
            userProfile = document.userProfile,
            medications = document.medications,
            medicationTimes = document.medicationTimes,
            medicationLogs = document.medicationLogs
        ).also { preview ->
            val volume = document.meta["backup_volume_index"]
            val total = document.meta["backup_volume_count"]
            if (volume != null && (total?.toIntOrNull() ?: 0) > 1) {
                preview.volumeDescription = "分卷备份第 $volume/$total 卷（共 ${document.meta["backup_total_records"].orEmpty()} 次测量）。" +
                    "请逐卷恢复全部文件，含药品的卷需勾选恢复用药数据。用户资料和设置只在第一卷。"
            }
        }
    }

    suspend fun commitImport(
        preview: BackupImportPreview,
        options: BackupImportOptions,
        onDatabaseCommitted: () -> Unit = {}
    ): BackupImportResult = withContext(Dispatchers.IO) {
        require(options.hasSelection) { "请至少选择一项导入内容" }
        val errors = if (options.importMeasurements) preview.errors.toMutableList() else mutableListOf()
        val records = if (options.importMeasurements) preview.preparedRecords else emptyList()
        val replacedCount = database.withTransaction {
            val dao = database.measurementSessionDao()
            var replaced = 0
            records.chunked(DATABASE_BATCH_SIZE).forEachIndexed { batchIndex, batch ->
                batch.indices.forEach { indexInBatch ->
                    beforeRecordWrite(batchIndex * DATABASE_BATCH_SIZE + indexInBatch)
                }
                val ids = batch.map { it.session.id }
                val existingInBatch = dao.getExistingSessionIds(ids)
                replaced += existingInBatch.size
                if (existingInBatch.isNotEmpty()) {
                    dao.deleteReadingsBySessionIds(existingInBatch)
                }
                dao.insertSessions(batch.map { it.session })
                dao.insertReadings(batch.flatMap { it.readings })
            }
            if (options.restoreUserProfile && preview.userProfile.isNotEmpty()) {
                val profile = preview.userProfile
                database.userProfileDao().upsert(
                    UserProfileEntity(
                        id = 1,
                        name = profile["name"].nonBlank(),
                        age = profile["age"].toIntOrNullSafe(),
                        gender = profile["sex"].nonBlank(),
                        targetSystolic = profile["target_sys"].toIntOrNullSafe(),
                        targetDiastolic = profile["target_dia"].toIntOrNullSafe(),
                        updatedAt = records.maxOfOrNull { it.session.updatedAt } ?: nowMillis()
                    )
                )
            }
            if (options.restoreMedications) importMedications(preview)
            replaced
        }
        onDatabaseCommitted()

        if (options.restoreDisplaySettings || options.restoreReminderSettings) {
            runCatching {
                appSettingsStore.restoreFromBackup(
                    values = preview.userProfile,
                    restoreDisplaySettings = options.restoreDisplaySettings,
                    restoreReminderSettings = options.restoreReminderSettings
                )
            }.onFailure {
                errors += BackupImportError(
                    code = BackupImportErrorCode.SETTINGS_NOT_RESTORED,
                    sourceRowNumber = null,
                    message = "选定内容已导入，但部分显示或提醒设置未能恢复。"
                )
            }
        }

        BackupImportResult(
            insertedCount = records.size - replacedCount,
            replacedCount = replacedCount,
            correctedCount = if (options.importMeasurements) preview.correctedCount else 0,
            skippedCount = if (options.importMeasurements) preview.skippedCount else 0,
            readingCount = if (options.importMeasurements) preview.readingCount else 0,
            errors = errors.toList(),
            medicationCount = if (options.restoreMedications) preview.medicationCount else 0,
            medicationTimeCount = if (options.restoreMedications) preview.medicationTimeCount else 0,
            medicationLogCount = if (options.restoreMedications) preview.medicationLogCount else 0
        )
    }

    private suspend fun importMedications(preview: BackupImportPreview) {
        if (preview.medications.isEmpty()) return
        val dao = database.medicationDao()
        val existing = dao.getMedicationsWithTimes()
        // 旧数据可能有同名同剂量、创建时刻也相同的行，沿用原先的最小 id 匹配。
        val medicationsByIdentity = existing.asReversed().associate {
            val medication = it.medication
            Triple(medication.name, medication.dosage, medication.createdAt) to medication
        }.toMutableMap()
        val timesBySlot = existing.flatMap { it.times }.sortedByDescending { it.id }
            .associateBy { it.medicationId to it.timeText }.toMutableMap()
        val medicationIds = mutableMapOf<String, Long>()
        preview.medications.forEach { source ->
            val identity = Triple(source.name, source.dosage, source.createdAt)
            val match = medicationsByIdentity[identity]
            val medication = if (match != null) {
                match.copy(enabled = source.enabled).also { dao.updateMedication(it) }
            } else {
                val newMedication = MedicationEntity(
                    name = source.name,
                    dosage = source.dosage,
                    enabled = source.enabled,
                    createdAt = source.createdAt
                )
                newMedication.copy(id = dao.insertMedication(newMedication))
            }
            medicationsByIdentity[identity] = medication
            medicationIds[source.backupId] = medication.id
        }

        val localTimes = mutableMapOf<String, MedicationTimeEntity>()
        preview.medicationTimes.forEach { source ->
            val medicationId = requireNotNull(medicationIds[source.medicationBackupId])
            val slot = medicationId to source.timeText
            val existingTime = timesBySlot[slot]
            val time = if (existingTime == null) {
                val newTime = MedicationTimeEntity(medicationId = medicationId, timeText = source.timeText, active = source.active)
                newTime.copy(id = dao.insertTime(newTime))
            } else {
                if (existingTime.active != source.active) dao.setTimeActive(existingTime.id, source.active)
                existingTime.copy(active = source.active)
            }
            timesBySlot[slot] = time
            localTimes[source.backupId] = time
        }
        if (preview.medicationLogs.isNotEmpty()) {
            val logBatch = ArrayList<MedicationIntakeLogEntity>(MEDICATION_LOG_BATCH_SIZE)
            for (source in preview.medicationLogs) {
                val time = localTimes.getValue(source.timeBackupId)
                logBatch += MedicationIntakeLogEntity(
                    medicationId = time.medicationId,
                    timeId = time.id,
                    epochDay = source.epochDay,
                    takenAt = source.takenAt
                )
                if (logBatch.size == MEDICATION_LOG_BATCH_SIZE) {
                    dao.insertLogs(logBatch)
                    logBatch.clear()
                }
            }
            if (logBatch.isNotEmpty()) {
                dao.insertLogs(logBatch)
            }
        }
    }

    private fun validateMedicationDocument(document: BackupImportDocument) {
        if (document.medications.size > BackupImportLimits.MAX_MEDICATIONS ||
            document.medicationTimes.size > BackupImportLimits.MAX_MEDICATION_TIMES ||
            document.medicationLogs.size > BackupImportLimits.MAX_MEDICATION_LOGS
        ) {
            throw BackupFormatException("用药数据超过允许上限")
        }
        val medicationIds = document.medications.mapTo(hashSetOf()) { it.backupId }
        val timeIds = document.medicationTimes.mapTo(hashSetOf()) { it.backupId }
        if (medicationIds.size != document.medications.size ||
            timeIds.size != document.medicationTimes.size ||
            document.medicationTimes.any { it.medicationBackupId !in medicationIds } ||
            document.medicationLogs.any { it.timeBackupId !in timeIds }
        ) {
            throw BackupFormatException("用药数据存在重复标识或无效引用")
        }
    }

    private fun prepareRecord(
        source: BackupImportMeasurement,
        zoneId: ZoneId,
        validationNow: Long,
        errors: MutableList<BackupImportError>
    ): PreparedImportRecord? {
        val measuredAt = parseDateTime(source.measuredAt, zoneId)
        if (measuredAt == null) {
            errors += source.error(
                BackupImportErrorCode.INVALID_TIME,
                "测量记录的时间字段无效。"
            )
            return null
        }
        if (MeasurementTimestampValidator.validate(measuredAt, validationNow) != null) {
            errors += source.error(
                BackupImportErrorCode.FUTURE_MEASUREMENT_TIME,
                MeasurementTimestampValidator.FUTURE_MEASUREMENT_TIME_MESSAGE
            )
            return null
        }
        if (source.readings.size !in 1..MeasurementInputRules.MAX_READING_COUNT) {
            errors += source.error(
                BackupImportErrorCode.INVALID_READING_COUNT,
                "历史记录必须包含 1 至 " +
                    "${MeasurementInputRules.MAX_READING_COUNT} 组原始读数。"
            )
            return null
        }
        val orderIndexes = source.readings.mapNotNull { it.orderIndex }
        if (orderIndexes.size != source.readings.size ||
            orderIndexes.any { it <= 0 } ||
            orderIndexes.distinct().size != orderIndexes.size
        ) {
            errors += source.error(
                BackupImportErrorCode.DUPLICATE_READING_ORDER,
                "原始读数序号缺失、无效或重复。"
            )
            return null
        }

        val readingValues = source.readings.map { reading ->
            val systolic = reading.systolic
            val diastolic = reading.diastolic
            if (systolic == null || diastolic == null || reading.pulseWasInvalid) {
                errors += source.error(
                    BackupImportErrorCode.INVALID_READING,
                    "原始读数必须是合法整数。"
                )
                return null
            }
            ReadingValue(systolic, diastolic, reading.pulse)
        }
        if (readingValues.any { MeasurementInputRules.validateReading(it) != null }) {
            errors += source.error(
                BackupImportErrorCode.INVALID_READING,
                "原始读数超出允许范围，或舒张压未低于收缩压。"
            )
            return null
        }

        val explicitStrategy = source.backupAverageStrategy?.let { raw ->
            AverageStrategy.entries.firstOrNull { it.name == raw.trim().uppercase() }
                ?: run {
                    errors += source.error(
                        BackupImportErrorCode.INVALID_AVERAGE_STRATEGY,
                        "平均策略字段无效。"
                    )
                    return null
                }
        }

        // 显式策略优先；v2 按三项代表值反推策略，但不因此替换备份中的代表值。
        val strategy: AverageStrategy
        val derived: com.example.bloodpressurerecord.domain.calculator.MeasurementDerivedValues
        if (explicitStrategy != null) {
            strategy = explicitStrategy
            derived = MeasurementDerivation.derive(readingValues, explicitStrategy)
        } else {
            val allDerived = MeasurementDerivation.derive(readingValues, AverageStrategy.ALL)
            if (matchesBackupAverages(source, allDerived)) {
                strategy = AverageStrategy.ALL
                derived = allDerived
            } else {
                val discardFirstDerived = MeasurementDerivation.derive(readingValues, AverageStrategy.DISCARD_FIRST)
                if (matchesBackupAverages(source, discardFirstDerived)) {
                    strategy = AverageStrategy.DISCARD_FIRST
                    derived = discardFirstDerived
                } else {
                    strategy = AverageStrategy.ALL
                    derived = allDerived
                }
            }
        }
        // 合法备份保留保存时的代表值，避免换机或升级导入后历史趋势变化。
        val backupPulseInvalid = source.backupAvgPulseWasInvalid ||
            (source.backupAvgPulse != null && source.backupAvgPulse !in MeasurementInputRules.PULSE_RANGE)
        val backupAverage = if (source.backupAvgSystolic != null && source.backupAvgDiastolic != null) {
            val pulse = if (backupPulseInvalid) derived.average.avgPulse else source.backupAvgPulse
            ReadingValue(source.backupAvgSystolic, source.backupAvgDiastolic, pulse)
                .takeIf { MeasurementInputRules.validateReading(it) == null }
        } else null
        val average = backupAverage?.let {
            derived.average.copy(avgSystolic = it.systolic, avgDiastolic = it.diastolic, avgPulse = it.pulse)
        } ?: derived.average
        val category = if (backupAverage != null) {
            source.backupLevel?.takeIf { it.isNotBlank() }?.let(BloodPressureCategory::canonicalName)
                ?: CategoryCalculator.calculate(average.avgSystolic, average.avgDiastolic).name
        } else derived.category.name
        // 保留历史风险提示，并检查每组原始读数及实际恢复的代表值。
        val highRisk = source.backupHighAlert == true ||
            BloodPressureRules.containsHighRiskReading(readingValues, average)
        val parsedCreatedAt = parseDateTime(source.createdAt, zoneId)
        val parsedUpdatedAt = parseDateTime(source.updatedAt, zoneId)
        val createdAt = parsedCreatedAt ?: measuredAt
        val updatedAt = parsedUpdatedAt ?: createdAt
        val (symptomsJson, symptomsCorrected) = normalizeSymptomsJson(source.symptomsJson)
        val corrected = source.backupGroupCount != readingValues.size ||
            backupAverage == null ||
            backupPulseInvalid ||
            source.backupLevel.isNullOrBlank() ||
            source.backupHighAlert != highRisk ||
            parsedCreatedAt == null ||
            parsedUpdatedAt == null ||
            symptomsCorrected

        val session = MeasurementSessionEntity(
            id = source.recordId,
            measuredAt = measuredAt,
            scene = source.scene ?: "备份导入",
            note = source.note,
            symptomsJson = symptomsJson,
            avgSystolic = average.avgSystolic,
            avgDiastolic = average.avgDiastolic,
            avgPulse = average.avgPulse,
            averageStrategy = strategy.name,
            category = category,
            containsHighRiskReading = highRisk,
            createdAt = createdAt,
            updatedAt = updatedAt,
            timePeriod = source.timePeriod,
            symptomNote = source.symptomNote,
            factorNote = source.factorNote
        )
        val readings = source.readings.zip(readingValues).map { (sourceReading, reading) ->
            val orderIndex = requireNotNull(sourceReading.orderIndex)
            MeasurementReadingEntity(
                id = deterministicReadingId(source.recordId, orderIndex),
                sessionId = source.recordId,
                orderIndex = orderIndex,
                systolic = reading.systolic,
                diastolic = reading.diastolic,
                pulse = reading.pulse
            )
        }
        return PreparedImportRecord(session, readings, corrected)
    }

    private fun parseDateTime(value: String?, zoneId: ZoneId): Long? {
        if (value.isNullOrBlank()) return null
        return runCatching {
            LocalDateTime.parse(value.trim(), DATE_TIME_FORMATTER)
                .atZone(zoneId)
                .toInstant()
                .toEpochMilli()
        }.getOrNull()
    }

    private fun displaySettingsDiffer(
        values: Map<String, String>,
        current: AppSettings
    ): Boolean {
        return listOf(
            values["large_text_enabled"]?.toBooleanStrictOrNull()
                ?.let { it != current.largeTextEnabled },
            values["high_risk_alert_enabled"]?.toBooleanStrictOrNull()
                ?.let { it != current.highRiskAlertEnabled },
            values["discard_first_reading"]?.toBooleanStrictOrNull()
                ?.let { it != current.discardFirstReading },
            (values["show_trend_chart"] ?: values["display_show_target_line"])
                ?.toBooleanStrictOrNull()?.let { it != current.showTrendChart },
            values["appearance_mode"]
                ?.takeIf { it in setOf("system", "light", "dark") }
                ?.let { it != current.appearanceMode },
            values["show_buddy"]?.toBooleanStrictOrNull()
                ?.let { it != current.showBuddy }
        ).any { it == true }
    }

    private fun reminderTimesDiffer(
        values: Map<String, String>,
        current: AppSettings
    ): Boolean {
        return listOf(
            values["morning_reminder_time"]?.takeIf(::isValidTime)
                ?.let { it != current.morningReminderTime },
            values["evening_reminder_time"]?.takeIf(::isValidTime)
                ?.let { it != current.eveningReminderTime }
        ).any { it == true }
    }

    private fun reminderEnabledDiffer(
        values: Map<String, String>,
        current: AppSettings
    ): Boolean {
        return listOf(
            values["morning_reminder_enabled"]?.toBooleanStrictOrNull()
                ?.let { it != current.morningReminderEnabled },
            values["evening_reminder_enabled"]?.toBooleanStrictOrNull()
                ?.let { it != current.eveningReminderEnabled },
            values["medication_reminder_enabled"]?.toBooleanStrictOrNull()
                ?.let { it != current.medicationReminderEnabled }
        ).any { it == true }
    }

    private fun isValidTime(value: String): Boolean {
        return TIME_PATTERN.matches(value)
    }

    private fun BackupImportMeasurement.error(
        code: BackupImportErrorCode,
        message: String
    ): BackupImportError {
        return BackupImportError(code, sourceRowNumber, "第 $sourceRowNumber 行：$message")
    }

    private fun matchesBackupAverages(
        source: BackupImportMeasurement,
        derived: com.example.bloodpressurerecord.domain.calculator.MeasurementDerivedValues
    ): Boolean {
        return source.backupAvgSystolic == derived.average.avgSystolic &&
            source.backupAvgDiastolic == derived.average.avgDiastolic &&
            source.backupAvgPulse == derived.average.avgPulse
    }

    /**
     * 症状列以 JSON 数组为标准格式。合法数组会规范化后入库；
     * 手工编辑成纯文本时按常见分隔符拆成症状列表并计入“自动修正”，
     * 不再原样写库后在读取端被静默丢弃。
     */
    private fun normalizeSymptomsJson(raw: String?): Pair<String?, Boolean> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null to false
        val parsed = runCatching {
            val array = JSONArray(text)
            List(array.length()) { index -> array.getString(index).trim() }
                .filter { it.isNotEmpty() }
        }.getOrNull()
        if (parsed != null) {
            return (if (parsed.isEmpty()) null else JSONArray(parsed).toString()) to false
        }
        val items = text.split('、', '，', ',', '；', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return (if (items.isEmpty()) null else JSONArray(items).toString()) to true
    }

    private fun deterministicReadingId(recordId: String, orderIndex: Int): String {
        return UUID.nameUUIDFromBytes(
            "$recordId:$orderIndex".toByteArray(StandardCharsets.UTF_8)
        ).toString()
    }

    private fun String?.nonBlank(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
    private fun String?.toIntOrNullSafe(): Int? = nonBlank()?.toIntOrNull()

    companion object {
        private const val DATABASE_BATCH_SIZE = 250
        private const val MEDICATION_LOG_BATCH_SIZE = 500
        private val TIME_PATTERN = Regex("^(?:[01]\\d|2[0-3]):[0-5]\\d$")
        private val DATE_TIME_FORMATTER = DateTimeFormatter
            .ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT)
    }
}

private class SizeLimitedInputStream(
    input: InputStream,
    private val maximumBytes: Int
) : FilterInputStream(input) {
    private var bytesRead = 0L

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) accountFor(1)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val count = super.read(buffer, offset, length)
        if (count > 0) accountFor(count.toLong())
        return count
    }

    override fun skip(count: Long): Long {
        val skipped = super.skip(count)
        if (skipped > 0) accountFor(skipped)
        return skipped
    }

    private fun accountFor(count: Long) {
        bytesRead += count
        if (bytesRead > maximumBytes) {
            throw BackupFormatException("备份文件超过 10 MB 上限")
        }
    }
}
