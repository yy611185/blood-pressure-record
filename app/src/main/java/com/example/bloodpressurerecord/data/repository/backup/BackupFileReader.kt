package com.example.bloodpressurerecord.data.repository.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.math.BigDecimal
import java.nio.file.Files
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.XMLReader
import org.xml.sax.ext.DefaultHandler2

data class BackupImportReading(
    val sourceRowNumber: Int,
    val orderIndex: Int?,
    val systolic: Int?,
    val diastolic: Int?,
    val pulse: Int?,
    val pulseWasInvalid: Boolean
)

data class BackupImportMeasurement(
    val sourceRowNumber: Int,
    val recordId: String,
    val measuredAt: String,
    val backupGroupCount: Int?,
    val backupAvgSystolic: Int?,
    val backupAvgDiastolic: Int?,
    val backupAvgPulse: Int?,
    val backupLevel: String?,
    val backupHighAlert: Boolean?,
    val scene: String?,
    val symptomsJson: String?,
    val note: String?,
    val createdAt: String?,
    val updatedAt: String?,
    val readings: List<BackupImportReading>,
    val backupAverageStrategy: String? = null,
    val timePeriod: String? = null,
    val symptomNote: String? = null,
    val factorNote: String? = null,
    val backupAvgPulseWasInvalid: Boolean = false
)

data class BackupImportDocument(
    val measurements: List<BackupImportMeasurement>,
    val userProfile: Map<String, String>,
    val meta: Map<String, String>,
    val medications: List<BackupMedicationRow> = emptyList(),
    val medicationTimes: List<BackupMedicationTimeRow> = emptyList(),
    val medicationLogs: List<BackupMedicationLogRow> = emptyList()
)

class BackupFormatException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

internal fun clearLegacyBackupImportFiles(cacheDirectory: File) {
    val legacyName = Regex("blood-pressure-backup-(?:decrypted-)?[0-9]+\\.xlsx")
    cacheDirectory.listFiles().orEmpty().filter {
        legacyName.matches(it.name) && !Files.isSymbolicLink(it.toPath()) && it.isFile
    }.forEach { file ->
        check(file.delete() || !file.exists()) { "无法清理旧备份导入临时文件" }
    }
}

/**
 * 零依赖单遍流式 OOXML（.xlsx）读取器。
 *
 * 在单次 [ZipInputStream] 遍历中同步完成：
 * 1) 条目数、重复条目名、路径穿越、单条目及累计解压字节与压缩比校验（防 ZIP 炸弹）；
 * 2) 禁用 DTD 与外部实体解析（防 XXE）；
 * 3) 流式 SAX 解析 workbook、rels、sharedStrings 及所有工作表（兼容 inlineStr、sharedStrings、
 *    公式字符串、布尔与跨区域数值格式，覆盖 v2–v6 及 Excel/WPS 编辑后的文件）。
 */
class BackupFileReader {

    fun readXlsx(inputStream: InputStream, passphrase: CharArray? = null): BackupImportDocument {
        val inputBytes = readBoundedInput(inputStream)
        val xlsxBytes = try {
            if (BackupCrypto.isEncryptedContainer(inputBytes)) {
                val pass = passphrase
                    ?: throw BackupPassphraseRequiredException("该备份已加密，请输入备份口令。")
                BackupCrypto.decrypt(inputBytes, pass)
            } else {
                inputBytes
            }
        } catch (error: Exception) {
            inputBytes.fill(0)
            throw error
        }
        try {
            val workbook = parseWorkbookSinglePass(xlsxBytes)
            val metaSheet = workbook.sheetByName(SHEET_META)
                ?: throw BackupFormatException("缺少必要工作表：$SHEET_META")
            val meta = metaSheet.readKeyValues(workbook.sharedStrings)
            val version = meta["export_format_version"]?.toIntOrNull()
                ?: throw BackupFormatException("缺少或无法识别备份格式版本")
            if (version !in SUPPORTED_FORMAT_VERSIONS) {
                throw BackupFormatException("不支持的备份格式版本：$version")
            }

            val measurementSheet = workbook.sheetByName(SHEET_MEASUREMENTS)
                ?: throw BackupFormatException("缺少必要工作表：$SHEET_MEASUREMENTS")
            val readingsSheet = workbook.sheetByName(SHEET_READINGS)
                ?: throw BackupFormatException("缺少必要工作表：$SHEET_READINGS")

            val readingRows = readReadingRows(readingsSheet, workbook.sharedStrings)
            if (readingRows.size > BackupImportLimits.MAX_TOTAL_READING_ROWS) {
                throw BackupFormatException("原始读数总数超过允许上限")
            }
            val measurements = readMeasurements(
                sheet = measurementSheet,
                sharedStrings = workbook.sharedStrings,
                readingRows = readingRows.groupBy { it.recordId },
                formatVersion = version
            )
            if (measurements.size > BackupImportLimits.MAX_RECORDS) {
                throw BackupFormatException("测量记录总数超过允许上限")
            }
            val knownIds = HashSet<String>(measurements.size * 2)
            for (measurement in measurements) {
                if (!knownIds.add(measurement.recordId)) {
                    throw BackupFormatException("备份中存在重复 record_id，未执行导入")
                }
            }
            for (reading in readingRows) {
                if (reading.recordId !in knownIds) {
                    throw BackupFormatException("原始读数引用了不存在的测量记录")
                }
            }

            return BackupImportDocument(
                measurements = measurements,
                userProfile = workbook.sheetByName(SHEET_PROFILE)
                    ?.readKeyValues(workbook.sharedStrings).orEmpty(),
                meta = meta,
                medications = if (version >= 4) {
                    readMedications(
                        workbook.sheetByName(SHEET_MEDICATIONS)
                            ?: throw BackupFormatException("缺少必要工作表：$SHEET_MEDICATIONS"),
                        workbook.sharedStrings
                    )
                } else emptyList(),
                medicationTimes = if (version >= 4) {
                    readMedicationTimes(
                        workbook.sheetByName(SHEET_MEDICATION_TIMES)
                            ?: throw BackupFormatException("缺少必要工作表：$SHEET_MEDICATION_TIMES"),
                        workbook.sharedStrings,
                        version
                    )
                } else emptyList(),
                medicationLogs = if (version >= 4) {
                    readMedicationLogs(
                        workbook.sheetByName(SHEET_MEDICATION_LOGS)
                            ?: throw BackupFormatException("缺少必要工作表：$SHEET_MEDICATION_LOGS"),
                        workbook.sharedStrings
                    )
                } else emptyList()
            )
        } finally {
            xlsxBytes.fill(0)
            if (xlsxBytes !== inputBytes) inputBytes.fill(0)
        }
    }

    /** 按导入端安全上限单遍校验导出压缩包。 */
    internal fun validateExportArchive(xlsxBytes: ByteArray) {
        parseWorkbookSinglePass(xlsxBytes, parseDataSheets = false)
    }

    private fun readBoundedInput(inputStream: InputStream): ByteArray {
        val output = ByteArrayOutputStream(DEFAULT_READ_CAPACITY)
        val buffer = ByteArray(64 * 1024)
        try {
            while (true) {
                val count = inputStream.read(buffer)
                if (count < 0) break
                if (output.size() + count > BackupImportLimits.MAX_FILE_BYTES) {
                    throw BackupFormatException("备份文件超过 10 MB 上限")
                }
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        } finally {
            buffer.fill(0)
        }
    }

    private fun parseWorkbookSinglePass(
        bytes: ByteArray,
        parseDataSheets: Boolean = true
    ): ParsedWorkbook {
        if (bytes.size < 4 ||
            bytes[0] != 0x50.toByte() || bytes[1] != 0x4B.toByte() ||
            bytes[2] != 0x03.toByte() || bytes[3] != 0x04.toByte()
        ) {
            throw BackupFormatException("文件损坏或不是有效的 Excel .xlsx 备份")
        }

        val xmlReader = createSecureXmlReader()
        val sheetNamesToRelId = linkedMapOf<String, String>()
        val relIdToTarget = hashMapOf<String, String>()
        val sharedStrings = ArrayList<String>()
        val worksheetsByPath = hashMapOf<String, RawWorksheet>()

        try {
            val rawCounter = CountingInputStream(ByteArrayInputStream(bytes))
            ZipInputStream(rawCounter).use { zip ->
                val seenNames = hashSetOf<String>()
                var entryCount = 0
                var worksheetXmlCount = 0
                val totalCounter = TotalUncompressedCounter()
                val drainBuffer = ByteArray(16 * 1024)

                while (true) {
                    val compressedBefore = rawCounter.bytesRead
                    val entry = zip.nextEntry ?: break
                    entryCount += 1
                    if (entryCount > BackupImportLimits.MAX_ZIP_ENTRIES) {
                        throw BackupFormatException("xlsx 条目数量超过安全上限")
                    }

                    val normalizedName = normalizeZipPath(entry.name)
                    if (!seenNames.add(normalizedName)) {
                        throw BackupFormatException("xlsx 包含重复条目：${entry.name}")
                    }
                    if (normalizedName.startsWith('/') ||
                        normalizedName.contains('\u0000') ||
                        hasParentTraversal(normalizedName)
                    ) {
                        throw BackupFormatException("xlsx 包含不安全的条目路径")
                    }

                    val isWorksheet = normalizedName.startsWith("xl/worksheets/", ignoreCase = true) &&
                        normalizedName.endsWith(".xml", ignoreCase = true)
                    if (isWorksheet) {
                        worksheetXmlCount += 1
                        if (worksheetXmlCount > BackupImportLimits.MAX_WORKSHEET_XML_ENTRIES) {
                            throw BackupFormatException("xlsx 工作表数量超过安全上限")
                        }
                    }

                    val declaredSize = entry.size
                    val declaredCompressed = entry.compressedSize
                    if (declaredSize > BackupImportLimits.MAX_UNCOMPRESSED_ENTRY_BYTES) {
                        throw BackupFormatException("xlsx 单个条目解压后超过 64 MB")
                    }
                    if (declaredSize > 0L && declaredCompressed == 0L) {
                        throw BackupFormatException("xlsx 条目压缩比例异常")
                    }
                    if (declaredSize > 0L && declaredCompressed > 0L &&
                        declaredSize.toDouble() / declaredCompressed.toDouble() > MAX_INFLATE_FACTOR
                    ) {
                        throw BackupFormatException("xlsx 条目压缩比例超过安全上限")
                    }

                    val entryStream = BoundedEntryInputStream(
                        delegate = zip,
                        rawCounter = rawCounter,
                        compressedStart = compressedBefore,
                        declaredCompressed = declaredCompressed,
                        totalCounter = totalCounter
                    )

                    val lowerPath = normalizedName.lowercase()
                    when {
                        lowerPath == "xl/workbook.xml" -> {
                            parseXml(xmlReader, entryStream, WorkbookHandler(sheetNamesToRelId))
                        }
                        lowerPath == "xl/_rels/workbook.xml.rels" -> {
                            parseXml(xmlReader, entryStream, RelationshipsHandler(relIdToTarget))
                        }
                        parseDataSheets && lowerPath == "xl/sharedstrings.xml" -> {
                            parseXml(xmlReader, entryStream, SharedStringsHandler(sharedStrings))
                        }
                        parseDataSheets && isWorksheet -> {
                            val rows = ArrayList<RawRow>()
                            parseXml(xmlReader, entryStream, WorksheetHandler(rows))
                            worksheetsByPath[lowerPath] = RawWorksheet(rows)
                        }
                        lowerPath.endsWith(".xml") || lowerPath.endsWith(".rels") -> {
                            parseXml(xmlReader, entryStream, RejectDtdHandler())
                        }
                        else -> Unit
                    }

                    // 排空未读完的尾部字节以完成精确大小与压缩比校验（如 XML 结尾空白或非 XML 条目）。
                    while (entryStream.read(drainBuffer) >= 0) {
                        // BoundedEntryInputStream 内部实时计数并校验上限。
                    }
                    zip.closeEntry()

                    val actualCompressed = if (entry.compressedSize > 0L) {
                        entry.compressedSize
                    } else {
                        (rawCounter.bytesRead - compressedBefore).coerceAtLeast(0L)
                    }
                    entryStream.verifyFinalRatio(actualCompressed)
                }

                if (entryCount == 0) {
                    throw BackupFormatException("文件损坏或不是有效的 Excel .xlsx 备份")
                }
            }
        } catch (throwable: BackupFormatException) {
            throw throwable
        } catch (throwable: Exception) {
            throw BackupFormatException("文件损坏或不是有效的 Excel .xlsx 备份", throwable)
        }

        val sheetsByName = hashMapOf<String, RawWorksheet>()
        for ((name, relId) in sheetNamesToRelId) {
            val target = relIdToTarget[relId] ?: continue
            val resolvedPath = resolveWorkbookTarget(target).lowercase()
            worksheetsByPath[resolvedPath]?.let { sheetsByName[name] = it }
        }
        return ParsedWorkbook(sheetsByName, sharedStrings)
    }

    private fun parseXml(
        xmlReader: XMLReader,
        input: InputStream,
        handler: RejectDtdHandler
    ) {
        xmlReader.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
        xmlReader.entityResolver = handler
        xmlReader.contentHandler = handler
        xmlReader.parse(InputSource(input))
    }

    private fun createSecureXmlReader(): XMLReader {
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        return factory.newSAXParser().xmlReader
    }

    private fun readMeasurements(
        sheet: RawWorksheet,
        sharedStrings: List<String>,
        readingRows: Map<String, List<RawReadingRow>>,
        formatVersion: Int
    ): List<BackupImportMeasurement> {
        val columns = sheet.headerColumns(SHEET_MEASUREMENTS, sharedStrings)
        requireColumns(
            columns,
            "record_id",
            "measured_at",
            "group_count",
            "avg_sys",
            "avg_dia",
            "avg_pulse",
            "level",
            "high_alert"
        )
        val colRecordId = columns.getValue("record_id")
        val colMeasuredAt = columns.getValue("measured_at")
        val colGroupCount = columns.getValue("group_count")
        val colAvgSys = columns.getValue("avg_sys")
        val colAvgDia = columns.getValue("avg_dia")
        val colAvgPulse = columns.getValue("avg_pulse")
        val colLevel = columns.getValue("level")
        val colHighAlert = columns.getValue("high_alert")
        val colAverageStrategy = columns["average_strategy"]
        val colScene = columns["scene"]
        val colSymptomsJson = columns["symptoms_json"]
        val colNote = columns["note"]
        val colTimePeriod = columns["time_period"]
        val colSymptomNote = columns["symptom_note"]
        val colFactorNote = columns["factor_note"]
        val colCreatedAt = columns["created_at"]
        val colUpdatedAt = columns["updated_at"]

        val result = ArrayList<BackupImportMeasurement>(sheet.rows.size)
        for (row in sheet.rows) {
            if (row.rowNumber <= 1 || row.isEffectivelyBlank(sharedStrings)) continue
            val recordId = row.textAt(colRecordId, sharedStrings).trim()
            if (recordId.isBlank()) {
                throw BackupFormatException("测量记录第 ${row.rowNumber} 行缺少 record_id")
            }
            if (recordId.length > BackupImportLimits.MAX_RECORD_ID_LENGTH) {
                throw BackupFormatException("测量记录第 ${row.rowNumber} 行的 record_id 过长")
            }

            val averagePulseText = row.optionalTextAt(colAvgPulse, sharedStrings)
            val averagePulse = averagePulseText?.toStrictIntOrNull()
            val averageStrategy = row.optionalTextAt(colAverageStrategy, sharedStrings)
            if (formatVersion >= 3 && averageStrategy == null) {
                throw BackupFormatException("测量记录第 ${row.rowNumber} 行缺少 average_strategy")
            }
            val rawReadings = readingRows[recordId]
            val mappedReadings = if (rawReadings.isNullOrEmpty()) {
                emptyList()
            } else {
                rawReadings
                    .sortedWith(compareBy<RawReadingRow> { it.orderIndex ?: Int.MAX_VALUE }.thenBy { it.sourceRowNumber })
                    .map { raw ->
                        BackupImportReading(
                            sourceRowNumber = raw.sourceRowNumber,
                            orderIndex = raw.orderIndex,
                            systolic = raw.systolic,
                            diastolic = raw.diastolic,
                            pulse = raw.pulse,
                            pulseWasInvalid = raw.pulseWasInvalid
                        )
                    }
            }
            result += BackupImportMeasurement(
                sourceRowNumber = row.rowNumber,
                recordId = recordId,
                measuredAt = row.textAt(colMeasuredAt, sharedStrings).trim(),
                backupGroupCount = row.strictIntAt(colGroupCount, sharedStrings),
                backupAvgSystolic = row.strictIntAt(colAvgSys, sharedStrings),
                backupAvgDiastolic = row.strictIntAt(colAvgDia, sharedStrings),
                backupAvgPulse = averagePulse,
                backupAvgPulseWasInvalid = averagePulseText != null && averagePulse == null,
                backupAverageStrategy = averageStrategy,
                backupLevel = row.optionalTextAt(colLevel, sharedStrings),
                backupHighAlert = row.strictBooleanAt(colHighAlert, sharedStrings),
                scene = row.optionalTextAt(colScene, sharedStrings),
                symptomsJson = row.optionalTextAt(colSymptomsJson, sharedStrings),
                note = row.optionalTextAt(colNote, sharedStrings),
                timePeriod = row.optionalTextAt(colTimePeriod, sharedStrings),
                symptomNote = row.optionalTextAt(colSymptomNote, sharedStrings),
                factorNote = row.optionalTextAt(colFactorNote, sharedStrings),
                createdAt = row.optionalTextAt(colCreatedAt, sharedStrings),
                updatedAt = row.optionalTextAt(colUpdatedAt, sharedStrings),
                readings = mappedReadings
            )
        }
        return result
    }

    private fun readReadingRows(
        sheet: RawWorksheet,
        sharedStrings: List<String>
    ): List<RawReadingRow> {
        val columns = sheet.headerColumns(SHEET_READINGS, sharedStrings)
        requireColumns(columns, "record_id", "order_index", "systolic", "diastolic", "pulse")
        val colRecordId = columns.getValue("record_id")
        val colOrderIndex = columns.getValue("order_index")
        val colSystolic = columns.getValue("systolic")
        val colDiastolic = columns.getValue("diastolic")
        val colPulse = columns.getValue("pulse")

        val result = ArrayList<RawReadingRow>(sheet.rows.size)
        for (row in sheet.rows) {
            if (row.rowNumber <= 1 || row.isEffectivelyBlank(sharedStrings)) continue
            val recordId = row.textAt(colRecordId, sharedStrings).trim()
            if (recordId.isBlank()) {
                throw BackupFormatException("原始读数第 ${row.rowNumber} 行缺少 record_id")
            }
            val pulseRaw = row.textAt(colPulse, sharedStrings).trim()
            val pulse = pulseRaw.toStrictIntOrNull()
            result += RawReadingRow(
                recordId = recordId,
                sourceRowNumber = row.rowNumber,
                orderIndex = row.strictIntAt(colOrderIndex, sharedStrings),
                systolic = row.strictIntAt(colSystolic, sharedStrings),
                diastolic = row.strictIntAt(colDiastolic, sharedStrings),
                pulse = pulse,
                pulseWasInvalid = pulseRaw.isNotEmpty() && pulse == null
            )
        }
        return result
    }

    private fun readMedications(
        sheet: RawWorksheet,
        sharedStrings: List<String>
    ): List<BackupMedicationRow> {
        val columns = sheet.headerColumns(SHEET_MEDICATIONS, sharedStrings)
        requireColumns(columns, "backup_id", "name", "dosage", "enabled", "created_at")
        val colId = columns.getValue("backup_id")
        val colName = columns.getValue("name")
        val colDosage = columns.getValue("dosage")
        val colEnabled = columns.getValue("enabled")
        val colCreatedAt = columns.getValue("created_at")

        val result = ArrayList<BackupMedicationRow>(sheet.rows.size)
        for (row in sheet.rows) {
            if (row.rowNumber <= 1 || row.isEffectivelyBlank(sharedStrings)) continue
            val id = row.textAt(colId, sharedStrings).trim()
            val name = row.textAt(colName, sharedStrings).trim()
            val enabled = row.strictBooleanAt(colEnabled, sharedStrings)
            val createdAt = row.strictLongAt(colCreatedAt, sharedStrings)
            if (id.isBlank() || name.isBlank() || enabled == null || createdAt == null) {
                throw BackupFormatException("药品第 ${row.rowNumber} 行字段无效")
            }
            result += BackupMedicationRow(
                backupId = id,
                name = name,
                dosage = row.textAt(colDosage, sharedStrings).trim(),
                enabled = enabled,
                createdAt = createdAt
            )
        }
        return result
    }

    private fun readMedicationTimes(
        sheet: RawWorksheet,
        sharedStrings: List<String>,
        version: Int
    ): List<BackupMedicationTimeRow> {
        val columns = sheet.headerColumns(SHEET_MEDICATION_TIMES, sharedStrings)
        requireColumns(columns, "backup_id", "medication_backup_id", "time_text")
        if (version >= 5) requireColumns(columns, "active")
        val colId = columns.getValue("backup_id")
        val colMedId = columns.getValue("medication_backup_id")
        val colTime = columns.getValue("time_text")
        val colActive = columns["active"]

        val result = ArrayList<BackupMedicationTimeRow>(sheet.rows.size)
        for (row in sheet.rows) {
            if (row.rowNumber <= 1 || row.isEffectivelyBlank(sharedStrings)) continue
            val id = row.textAt(colId, sharedStrings).trim()
            val medicationId = row.textAt(colMedId, sharedStrings).trim()
            val time = row.textAt(colTime, sharedStrings).trim()
            if (id.isBlank() || medicationId.isBlank() || !TIME_PATTERN.matches(time)) {
                throw BackupFormatException("服药时间第 ${row.rowNumber} 行字段无效")
            }
            val active = if (version >= 5) {
                row.strictBooleanAt(colActive, sharedStrings)
                    ?: throw BackupFormatException("服药时间第 ${row.rowNumber} 行启用状态无效")
            } else {
                true
            }
            result += BackupMedicationTimeRow(id, medicationId, time, active)
        }
        return result
    }

    private fun readMedicationLogs(
        sheet: RawWorksheet,
        sharedStrings: List<String>
    ): List<BackupMedicationLogRow> {
        val columns = sheet.headerColumns(SHEET_MEDICATION_LOGS, sharedStrings)
        requireColumns(columns, "time_backup_id", "epoch_day", "taken_at")
        val colTimeId = columns.getValue("time_backup_id")
        val colEpochDay = columns.getValue("epoch_day")
        val colTakenAt = columns.getValue("taken_at")

        val result = ArrayList<BackupMedicationLogRow>(sheet.rows.size)
        for (row in sheet.rows) {
            if (row.rowNumber <= 1 || row.isEffectivelyBlank(sharedStrings)) continue
            val timeId = row.textAt(colTimeId, sharedStrings).trim()
            val epochDay = row.strictLongAt(colEpochDay, sharedStrings)
            val takenAt = row.strictLongAt(colTakenAt, sharedStrings)
            if (timeId.isBlank() || epochDay == null || takenAt == null) {
                throw BackupFormatException("服药打卡第 ${row.rowNumber} 行字段无效")
            }
            result += BackupMedicationLogRow(timeId, epochDay, takenAt)
        }
        return result
    }

    private fun requireColumns(columns: Map<String, Int>, vararg names: String) {
        val missing = names.filterNot(columns::containsKey)
        if (missing.isNotEmpty()) {
            throw BackupFormatException("备份文件缺少必要列：${missing.joinToString()}")
        }
    }

    private class ParsedWorkbook(
        private val sheetsByName: Map<String, RawWorksheet>,
        val sharedStrings: List<String>
    ) {
        fun sheetByName(name: String): RawWorksheet? = sheetsByName[name]
    }

    private class RawWorksheet(val rows: List<RawRow>) {
        fun headerColumns(sheetName: String, sharedStrings: List<String>): Map<String, Int> {
            val header = rows.firstOrNull { it.rowNumber == 1 }
                ?: throw BackupFormatException("工作表“$sheetName”缺少表头")
            val result = linkedMapOf<String, Int>()
            for (i in 0 until header.size) {
                val title = header.resolveValueAtSlot(i, sharedStrings).trim()
                if (title.isNotEmpty()) {
                    result[title] = header.colIndexAtSlot(i)
                }
            }
            if (result.isEmpty()) throw BackupFormatException("工作表“$sheetName”表头为空")
            return result
        }

        fun readKeyValues(sharedStrings: List<String>): Map<String, String> {
            val result = linkedMapOf<String, String>()
            for (row in rows) {
                if (row.rowNumber <= 1) continue
                val key = row.textAt(0, sharedStrings).trim()
                if (key.isNotEmpty()) {
                    result[key] = row.textAt(1, sharedStrings).trim()
                }
            }
            return result
        }
    }

    /** 紧凑行表示：按列号保存稀疏单元，避免为每个空单元格分配对象。 */
    private class RawRow(
        val rowNumber: Int,
        private val colIndices: IntArray,
        private val rawValues: Array<Any?>,
        val size: Int,
        private val isSorted: Boolean
    ) {
        fun colIndexAtSlot(slot: Int): Int = colIndices[slot]

        fun resolveValueAtSlot(slot: Int, sharedStrings: List<String>): String {
            return when (val v = rawValues[slot]) {
                null -> ""
                is String -> v
                is SharedStringRef -> sharedStrings.getOrNull(v.index).orEmpty()
                else -> v.toString()
            }
        }

        fun isEffectivelyBlank(sharedStrings: List<String>): Boolean {
            for (i in 0 until size) {
                if (resolveValueAtSlot(i, sharedStrings).isNotBlank()) return false
            }
            return true
        }

        fun textAt(colIndex: Int?, sharedStrings: List<String>): String {
            if (colIndex == null) return ""
            val slot = findSlot(colIndex)
            return if (slot < 0) "" else resolveValueAtSlot(slot, sharedStrings)
        }

        fun optionalTextAt(colIndex: Int?, sharedStrings: List<String>): String? {
            return textAt(colIndex, sharedStrings).trim().takeIf { it.isNotEmpty() }
        }

        fun strictIntAt(colIndex: Int?, sharedStrings: List<String>): Int? {
            return textAt(colIndex, sharedStrings).trim().toStrictIntOrNull()
        }

        fun strictLongAt(colIndex: Int?, sharedStrings: List<String>): Long? {
            return textAt(colIndex, sharedStrings).trim().toStrictLongOrNull()
        }

        fun strictBooleanAt(colIndex: Int?, sharedStrings: List<String>): Boolean? {
            return when (textAt(colIndex, sharedStrings).trim().lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
        }

        private fun findSlot(colIndex: Int): Int {
            if (size <= 24 || !isSorted) {
                for (i in 0 until size) {
                    if (colIndices[i] == colIndex) return i
                }
                return -1
            }
            var lo = 0
            var hi = size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val cmp = colIndices[mid].compareTo(colIndex)
                when {
                    cmp < 0 -> lo = mid + 1
                    cmp > 0 -> hi = mid - 1
                    else -> return mid
                }
            }
            return -1
        }
    }

    @JvmInline
    private value class SharedStringRef(val index: Int)

    private open class RejectDtdHandler : DefaultHandler2() {
        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            throw SAXException("XLSX XML 不允许文档类型声明")
        }

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
            throw SAXException("XLSX XML 不允许解析外部实体")
        }

        override fun resolveEntity(
            name: String?,
            publicId: String?,
            baseURI: String?,
            systemId: String?
        ): InputSource = resolveEntity(publicId, systemId)
    }

    private class WorkbookHandler(
        private val sheets: MutableMap<String, String>
    ) : RejectDtdHandler() {
        override fun startElement(
            uri: String?,
            localName: String,
            qName: String,
            attributes: Attributes
        ) {
            if (localName == "sheet" || qName == "sheet") {
                val name = attributes.getValue("name")
                val relId = attributes.getValue(REL_NS, "id") ?: attributes.getValue("r:id")
                if (!name.isNullOrEmpty() && !relId.isNullOrEmpty()) {
                    sheets[name] = relId
                }
            }
        }
    }

    private class RelationshipsHandler(
        private val rels: MutableMap<String, String>
    ) : RejectDtdHandler() {
        override fun startElement(
            uri: String?,
            localName: String,
            qName: String,
            attributes: Attributes
        ) {
            if (localName == "Relationship" || qName == "Relationship") {
                val id = attributes.getValue("Id")
                val target = attributes.getValue("Target")
                if (!id.isNullOrEmpty() && !target.isNullOrEmpty()) {
                    rels[id] = target
                }
            }
        }
    }

    private class SharedStringsHandler(
        private val strings: MutableList<String>
    ) : RejectDtdHandler() {
        private val buffer = StringBuilder()
        private var inSi = false
        private var inT = false
        private var phoneticDepth = 0

        override fun startElement(
            uri: String?,
            localName: String,
            qName: String,
            attributes: Attributes
        ) {
            val tag = localName.ifEmpty { qName }
            when (tag) {
                "si" -> {
                    inSi = true
                    buffer.setLength(0)
                }
                "rPh" -> if (inSi) phoneticDepth++
                "t" -> if (inSi && phoneticDepth == 0) inT = true
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (inT) buffer.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String, qName: String) {
            val tag = localName.ifEmpty { qName }
            when (tag) {
                "t" -> inT = false
                "rPh" -> if (phoneticDepth > 0) phoneticDepth--
                "si" -> {
                    strings += buffer.toString()
                    inSi = false
                }
            }
        }
    }

    private class WorksheetHandler(
        private val rows: MutableList<RawRow>
    ) : RejectDtdHandler() {
        private var currentRowNumber = 0
        private var inRow = false
        private var colIndices = IntArray(24)
        private var cellValues = arrayOfNulls<Any>(24)
        private var cellCount = 0
        private var nextImplicitCol = 0
        private var rowSorted = true

        private var inCell = false
        private var currentColIndex = -1
        private var currentCellType: String? = null
        private var captureText = false
        private var inInlineStr = false
        private var hasExplicitValue = false
        private var phoneticDepth = 0
        private val textBuffer = StringBuilder(64)

        override fun startElement(
            uri: String?,
            localName: String,
            qName: String,
            attributes: Attributes
        ) {
            val tag = localName.ifEmpty { qName }
            when (tag) {
                "row" -> {
                    inRow = true
                    val rAttr = attributes.getValue("r")
                    currentRowNumber = rAttr?.toIntOrNull() ?: (currentRowNumber + 1)
                    cellCount = 0
                    nextImplicitCol = 0
                    rowSorted = true
                }
                "c" -> if (inRow) {
                    inCell = true
                    val ref = attributes.getValue("r")
                    currentColIndex = if (ref != null) parseColumnIndex(ref) else nextImplicitCol
                    nextImplicitCol = currentColIndex + 1
                    currentCellType = attributes.getValue("t")
                    textBuffer.setLength(0)
                    hasExplicitValue = false
                    captureText = false
                    inInlineStr = false
                    phoneticDepth = 0
                }
                "is" -> if (inCell) {
                    inInlineStr = true
                }
                "rPh" -> if (inInlineStr) {
                    phoneticDepth++
                }
                "v" -> if (inCell && !inInlineStr) {
                    // POI can leave the old inline string alongside an edited value.
                    // Never concatenate the two representations of one cell.
                    hasExplicitValue = true
                    textBuffer.setLength(0)
                    captureText = true
                }
                "t" -> if (inCell && inInlineStr && !hasExplicitValue && phoneticDepth == 0) {
                    captureText = true
                }
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (captureText) textBuffer.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String, qName: String) {
            val tag = localName.ifEmpty { qName }
            when (tag) {
                "v", "t" -> captureText = false
                "rPh" -> if (phoneticDepth > 0) phoneticDepth--
                "is" -> inInlineStr = false
                "c" -> if (inCell) {
                    val value: Any? = when (currentCellType) {
                        "s" -> textBuffer.toString().trim().toIntOrNull()?.let { SharedStringRef(it) }
                        "b" -> when (textBuffer.toString().trim()) {
                            "1", "true", "TRUE" -> "TRUE"
                            "0", "false", "FALSE" -> "FALSE"
                            else -> textBuffer.toString()
                        }
                        else -> if (textBuffer.isEmpty()) null else textBuffer.toString()
                    }
                    if (value != null && currentColIndex >= 0) {
                        appendCell(currentColIndex, value)
                    }
                    inCell = false
                }
                "row" -> if (inRow) {
                    if (cellCount > 0) {
                        rows += RawRow(
                            rowNumber = currentRowNumber,
                            colIndices = colIndices.copyOf(cellCount),
                            rawValues = cellValues.copyOf(cellCount),
                            size = cellCount,
                            isSorted = rowSorted
                        )
                    }
                    inRow = false
                }
            }
        }

        private fun appendCell(colIndex: Int, value: Any) {
            if (cellCount > 0 && colIndex <= colIndices[cellCount - 1]) {
                rowSorted = false
            }
            if (cellCount == colIndices.size) {
                val newCap = colIndices.size * 2
                colIndices = colIndices.copyOf(newCap)
                cellValues = cellValues.copyOf(newCap)
            }
            colIndices[cellCount] = colIndex
            cellValues[cellCount] = value
            cellCount++
        }
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val v = super.read()
            if (v >= 0) bytesRead++
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) bytesRead += count
            return count
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) bytesRead += skipped
            return skipped
        }
    }

    private class TotalUncompressedCounter {
        var totalBytes: Long = 0L
    }

    /** 非关闭包装流：实时拦截超限解压与压缩炸弹，同时避免 SAXParser 关闭底层 ZipInputStream。 */
    private class BoundedEntryInputStream(
        private val delegate: InputStream,
        private val rawCounter: CountingInputStream,
        private val compressedStart: Long,
        private val declaredCompressed: Long,
        private val totalCounter: TotalUncompressedCounter
    ) : InputStream() {
        var entryBytes: Long = 0L
            private set

        override fun read(): Int {
            val v = delegate.read()
            if (v >= 0) account(1)
            return v
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = delegate.read(b, off, len)
            if (count > 0) account(count)
            return count
        }

        override fun close() {
            // 不关闭底层 ZipInputStream；由外层按条目推进。
        }

        private fun account(count: Int) {
            entryBytes += count
            totalCounter.totalBytes += count
            if (entryBytes > BackupImportLimits.MAX_UNCOMPRESSED_ENTRY_BYTES) {
                throw BackupFormatException("xlsx 单个条目解压后超过 64 MB")
            }
            if (totalCounter.totalBytes > BackupImportLimits.MAX_TOTAL_UNCOMPRESSED_BYTES) {
                throw BackupFormatException("xlsx 累计解压大小超过安全上限")
            }
            // 流式早停：解压超过 1 MB 后即实时检查膨胀比，避免读到 64 MB 才拒绝。
            if (entryBytes > BackupImportLimits.EARLY_RATIO_CHECK_BYTES) {
                val compressedSoFar = if (declaredCompressed > 0L) {
                    declaredCompressed
                } else {
                    (rawCounter.bytesRead - compressedStart).coerceAtLeast(1L)
                }
                if (entryBytes.toDouble() / compressedSoFar.toDouble() > MAX_INFLATE_FACTOR) {
                    throw BackupFormatException("xlsx 条目压缩比超过安全上限")
                }
            }
        }

        fun verifyFinalRatio(actualCompressed: Long) {
            if (entryBytes <= 0L) return
            if (actualCompressed <= 0L) {
                throw BackupFormatException("xlsx 条目压缩比异常")
            }
            if (entryBytes.toDouble() / actualCompressed.toDouble() > MAX_INFLATE_FACTOR) {
                throw BackupFormatException("xlsx 条目压缩比超过安全上限")
            }
        }
    }

    private data class RawReadingRow(
        val recordId: String,
        val sourceRowNumber: Int,
        val orderIndex: Int?,
        val systolic: Int?,
        val diastolic: Int?,
        val pulse: Int?,
        val pulseWasInvalid: Boolean
    )

    companion object {
        private const val SHEET_MEASUREMENTS = "测量记录"
        private const val SHEET_READINGS = "原始读数"
        private const val SHEET_PROFILE = "用户资料"
        private const val SHEET_META = "导出信息"
        private const val SHEET_MEDICATIONS = "药品"
        private const val SHEET_MEDICATION_TIMES = "服药时间"
        private const val SHEET_MEDICATION_LOGS = "服药打卡"
        private const val REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        private const val DEFAULT_READ_CAPACITY = 64 * 1024
        private const val MAX_INFLATE_FACTOR = 1.0 / BackupImportLimits.MIN_INFLATE_RATIO
        private val SUPPORTED_FORMAT_VERSIONS = setOf(2, 3, 4, 5, 6)
        private val TIME_PATTERN = Regex("^(?:[01]\\d|2[0-3]):[0-5]\\d$")

        private fun normalizeZipPath(rawName: String): String = rawName.replace('\\', '/')

        private fun hasParentTraversal(normalizedName: String): Boolean {
            var start = 0
            while (start <= normalizedName.length) {
                val slash = normalizedName.indexOf('/', start)
                val end = if (slash < 0) normalizedName.length else slash
                if (end - start == 2 &&
                    normalizedName[start] == '.' &&
                    normalizedName[start + 1] == '.'
                ) {
                    return true
                }
                if (slash < 0) break
                start = slash + 1
            }
            return false
        }

        private fun resolveWorkbookTarget(target: String): String {
            val normalized = target.replace('\\', '/')
            return when {
                normalized.startsWith("/") -> normalized.substring(1)
                normalized.startsWith("xl/", ignoreCase = true) -> normalized
                else -> "xl/$normalized"
            }
        }

        private fun parseColumnIndex(cellRef: String): Int {
            var col = 0
            var foundLetter = false
            for (i in cellRef.indices) {
                val ch = cellRef[i]
                if (ch in 'A'..'Z') {
                    col = col * 26 + (ch - 'A' + 1)
                    foundLetter = true
                } else if (ch in 'a'..'z') {
                    col = col * 26 + (ch - 'a' + 1)
                    foundLetter = true
                } else {
                    break
                }
            }
            return if (foundLetter) col - 1 else -1
        }

        private fun String.toStrictIntOrNull(): Int? {
            if (isEmpty()) return null
            val first = this[0]
            var start = 0
            var negative = false
            if (first == '-') {
                negative = true
                start = 1
            } else if (first == '+') {
                start = 1
            }
            if (start >= length) return null
            var hasDecimalOrExp = false
            var acc = 0L
            for (i in start until length) {
                val ch = this[i]
                if (ch in '0'..'9') {
                    acc = acc * 10L + (ch - '0')
                    if (acc > 2_147_483_648L) {
                        return null
                    }
                } else if (ch == '.' || ch == 'e' || ch == 'E') {
                    hasDecimalOrExp = true
                    break
                } else {
                    return null
                }
            }
            if (!hasDecimalOrExp) {
                val signed = if (negative) -acc else acc
                return if (signed in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) signed.toInt() else null
            }
            return runCatching {
                BigDecimal(this).stripTrailingZeros().let { number ->
                    if (number.scale() > 0) null else number.intValueExact()
                }
            }.getOrNull()
        }

        private fun String.toStrictLongOrNull(): Long? {
            if (isEmpty()) return null
            var hasDecimalOrExp = false
            for (i in indices) {
                val ch = this[i]
                if (ch == '.' || ch == 'e' || ch == 'E') {
                    hasDecimalOrExp = true
                    break
                }
            }
            if (!hasDecimalOrExp) {
                return toLongOrNull()
            }
            return runCatching {
                BigDecimal(this).stripTrailingZeros().let { number ->
                    if (number.scale() > 0) null else number.longValueExact()
                }
            }.getOrNull()
        }
    }
}
