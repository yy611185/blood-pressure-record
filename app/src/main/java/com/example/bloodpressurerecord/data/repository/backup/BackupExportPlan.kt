package com.example.bloodpressurerecord.data.repository.backup

import java.util.UUID

/** 同一份数据库快照；分卷边界只落在完整 Session 之间。 */
data class BackupExportPlan(val volumes: List<BackupExportPayload>) {
    val totalRecords: Int get() = volumes.sumOf { it.measurements.size }
    private val savedVolumeIndices = mutableSetOf<Int>()

    /** 只在每一卷的写入均成功后确认整套备份完成，调用顺序不影响判断。 */
    @Synchronized
    internal fun markVolumeSaved(index: Int): Boolean {
        require(index in volumes.indices)
        savedVolumeIndices += index
        return savedVolumeIndices.size == volumes.size
    }

    companion object {
        internal val rowOrder = compareBy<BackupMeasurementRow> { it.measuredAt }.thenBy { it.recordId }

        fun fromPayload(payload: BackupExportPayload): BackupExportPlan =
            fromSortedSnapshot(payload.copy(measurements = payload.measurements.sortedWith(rowOrder)))

        internal fun fromSortedSnapshot(payload: BackupExportPayload): BackupExportPlan {
            val rows = payload.measurements
            val chunks = rows.chunked(BackupImportLimits.MAX_RECORDS)
            val medicationVolumes = splitMedications(payload)
            val volumeCount = maxOf(1, chunks.size, medicationVolumes.size)
            val setId = UUID.randomUUID().toString()
            val readingsById = if (payload.readings is ExportReadings) null
                else payload.readings.groupBy { it.recordId }
            return BackupExportPlan(List(volumeCount) { index ->
                val measurements = chunks.getOrNull(index).orEmpty()
                val medicationVolume = medicationVolumes.getOrNull(index)
                payload.copy(
                    measurements = measurements,
                    readings = if (readingsById == null) ExportReadings(measurements)
                    else measurements.flatMap { readingsById[it.recordId].orEmpty() },
                    userProfile = if (index == 0) payload.userProfile else emptyList(),
                    medications = medicationVolume?.medications?.values?.toList().orEmpty(),
                    medicationTimes = medicationVolume?.times?.values?.toList().orEmpty(),
                    medicationLogs = medicationVolume?.logs.orEmpty(),
                    meta = payload.meta.filterNot { it.key == "total_records" } + listOf(
                        BackupMetaItem("total_records", measurements.size.toString()),
                        BackupMetaItem("backup_set_id", setId),
                        BackupMetaItem("backup_volume_index", (index + 1).toString()),
                        BackupMetaItem("backup_volume_count", volumeCount.toString()),
                        BackupMetaItem("backup_total_records", rows.size.toString())
                    ),
                    instructions = if (volumeCount > 1) {
                        payload.instructions + (
                            "分卷恢复" to "第 ${index + 1}/$volumeCount 卷；请逐卷导入，含药品的卷需勾选恢复用药数据。用户资料和设置只在第一卷。"
                        )
                    } else payload.instructions
                )
            })
        }

        private fun splitMedications(payload: BackupExportPayload): List<MedicationVolume> {
            val volumes = mutableListOf<MedicationVolume>()
            val timesByMedication = payload.medicationTimes.groupBy { it.medicationBackupId }
            val logsByTime = payload.medicationLogs.groupBy { it.timeBackupId }

            fun append(medication: BackupMedicationRow, time: BackupMedicationTimeRow?, log: BackupMedicationLogRow?) {
                var volume = volumes.lastOrNull()
                if (volume == null || volume.isFullFor(medication, time, log)) {
                    volume = MedicationVolume()
                    volumes.add(volume)
                }
                volume.medications[medication.backupId] = medication
                if (time != null) volume.times[time.backupId] = time
                if (log != null) volume.logs.add(log)
            }

            for (medication in payload.medications) {
                val times = timesByMedication[medication.backupId].orEmpty()
                if (times.isEmpty()) append(medication, null, null)
                for (time in times) {
                    val logs = logsByTime[time.backupId].orEmpty()
                    if (logs.isEmpty()) append(medication, time, null)
                    for (log in logs) append(medication, time, log)
                }
            }
            return volumes
        }
    }

    private class MedicationVolume {
        val medications = linkedMapOf<String, BackupMedicationRow>()
        val times = linkedMapOf<String, BackupMedicationTimeRow>()
        val logs = mutableListOf<BackupMedicationLogRow>()

        fun isFullFor(medication: BackupMedicationRow, time: BackupMedicationTimeRow?, log: BackupMedicationLogRow?): Boolean =
            (medications.size == BackupImportLimits.MAX_MEDICATIONS && medication.backupId !in medications) ||
                (time != null && times.size == BackupImportLimits.MAX_MEDICATION_TIMES && time.backupId !in times) ||
                (log != null && logs.size == BackupImportLimits.MAX_MEDICATION_LOGS)
    }
}

/** Flatten the immutable snapshot on demand instead of retaining a second copy of every reading. */
internal class ExportReadings(private val rows: List<BackupMeasurementRow>) : AbstractList<BackupReadingRow>() {
    // Most exports only iterate sequentially. Build offsets only for random access.
    private val ends by lazy {
        var total = 0
        IntArray(rows.size) { index ->
            total += rows[index].readings.size
            total
        }
    }
    override val size: Int get() = ends.lastOrNull() ?: 0

    override fun iterator(): Iterator<BackupReadingRow> = iterator {
        for (row in rows) {
            for (offset in row.readings.indices) yield(row.readingAt(offset))
        }
    }

    private fun BackupMeasurementRow.readingAt(offset: Int): BackupReadingRow {
        val reading = readings[offset]
        return BackupReadingRow(recordId, offset + 1, reading.systolic, reading.diastolic, reading.pulse)
    }

    override fun get(index: Int): BackupReadingRow {
        if (index !in indices) throw IndexOutOfBoundsException(index.toString())
        var low = 0
        var high = rows.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (ends[mid] <= index) low = mid + 1 else high = mid
        }
        val row = rows[low]
        val offset = index - (ends[low] - row.readings.size)
        return row.readingAt(offset)
    }
}
