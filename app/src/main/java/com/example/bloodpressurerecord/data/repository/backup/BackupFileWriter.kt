package com.example.bloodpressurerecord.data.repository.backup

import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 零依赖流式 OOXML（.xlsx）写入器。
 *
 * 直接通过 [ZipOutputStream] + [BufferedWriter] 顺序输出标准 ECMA-376 工作簿与 8 张扁平工作表，
 * 避免在堆上构建 DOM 对象树；峰值堆内存 O(1)（约数十 KB），兼容 Microsoft Excel、WPS、
 * LibreOffice 以及旧版本 App（Apache POI）的导入。
 */
class BackupFileWriter {
    fun writeXlsx(
        payload: BackupExportPayload,
        outputStream: OutputStream,
        templateInputStream: InputStream? = null
    ) {
        // 模板样式已内联为 STYLES_XML；保留参数仅用于调用方签名兼容。
        templateInputStream?.let { runCatching { it.close() } }

        // Both plain and encrypted exports must satisfy the reader's ZIP limits
        // before the caller opens the destination. Keep the caller's stream open.
        val checked = CheckedZipOutput(outputStream)
        val zip = object : ZipOutputStream(checked, StandardCharsets.UTF_8) {
            private var current: ZipEntry? = null
            private var total = 0L

            override fun putNextEntry(entry: ZipEntry) {
                super.putNextEntry(entry)
                checked.startEntry()
                current = entry
            }

            override fun closeEntry() {
                super.closeEntry()
                checked.endEntry()
                val entry = current ?: return
                current = null
                total += entry.size
                if (entry.size > BackupImportLimits.MAX_UNCOMPRESSED_ENTRY_BYTES ||
                    total > BackupImportLimits.MAX_TOTAL_UNCOMPRESSED_BYTES ||
                    entry.compressedSize < entry.size * BackupImportLimits.MIN_INFLATE_RATIO
                ) {
                    throw BackupFormatException("备份超出恢复时的解压安全限制，请减少单卷内容。")
                }
            }

            fun release() = def.end()
        }
        try {
            writeWorkbook(payload, zip)
            outputStream.flush()
        } finally {
            zip.release()
            checked.release()
        }
    }

    // A highly repetitive prefix can trip the streaming reader before the final
    // entry ratio is known. Check the actual DEFLATE stream, excluding ZIP headers,
    // without retaining the workbook or writing plaintext to disk.
    private class CheckedZipOutput(private val destination: OutputStream) : OutputStream() {
        private val inflater = Inflater(true)
        private val scratch = ByteArray(8192)
        private var active = false

        fun startEntry() {
            inflater.reset()
            active = true
        }

        fun endEntry() {
            active = false
        }

        override fun write(value: Int) {
            if (active && !inflater.finished()) write(byteArrayOf(value.toByte()))
            else destination.write(value)
        }

        override fun write(bytes: ByteArray, off: Int, len: Int) {
            if (active && !inflater.finished() && len > 0) {
                inflater.setInput(bytes, off, len)
                while (!inflater.finished()) {
                    val produced = inflater.inflate(scratch)
                    if (inflater.bytesWritten > BackupImportLimits.EARLY_RATIO_CHECK_BYTES &&
                        inflater.bytesRead < inflater.bytesWritten * BackupImportLimits.MIN_INFLATE_RATIO
                    ) {
                        throw BackupFormatException("备份条目超出恢复时的解压安全限制，请减少单卷内容。")
                    }
                    if (produced == 0) {
                        check(inflater.needsInput() || inflater.finished())
                        break
                    }
                }
            }
            destination.write(bytes, off, len)
        }

        fun release() {
            inflater.end()
            scratch.fill(0)
        }
    }

    private fun writeWorkbook(payload: BackupExportPayload, zip: ZipOutputStream) {
        zip.setLevel(Deflater.DEFAULT_COMPRESSION)
        val writer = BufferedWriter(OutputStreamWriter(zip, StandardCharsets.UTF_8), BUFFER_SIZE)

        writeStaticPart(zip, writer, "[Content_Types].xml", CONTENT_TYPES_XML)
        writeStaticPart(zip, writer, "_rels/.rels", ROOT_RELS_XML)
        writeStaticPart(zip, writer, "xl/workbook.xml", WORKBOOK_XML)
        writeStaticPart(zip, writer, "xl/_rels/workbook.xml.rels", WORKBOOK_RELS_XML)
        writeStaticPart(zip, writer, "xl/styles.xml", STYLES_XML)

        writeInstructionsSheet(zip, writer, payload.instructions)
        writeMeasurementsSheet(zip, writer, payload.measurements)
        writeReadingsSheet(zip, writer, payload.readings)
        writeMedicationsSheet(zip, writer, payload.medications)
        writeMedicationTimesSheet(zip, writer, payload.medicationTimes)
        writeMedicationLogsSheet(zip, writer, payload.medicationLogs)
        writeKeyValueSheet(
            zip = zip,
            writer = writer,
            entryName = "xl/worksheets/sheet7.xml",
            rows = payload.userProfile,
            keyOf = { it.key },
            valueOf = { it.value.orEmpty() }
        )
        writeKeyValueSheet(
            zip = zip,
            writer = writer,
            entryName = "xl/worksheets/sheet8.xml",
            rows = payload.meta,
            keyOf = { it.key },
            valueOf = { it.value }
        )

        writer.flush()
        zip.finish()
    }

    private fun writeStaticPart(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        entryName: String,
        content: String
    ) {
        zip.putNextEntry(ZipEntry(entryName))
        writer.write(content)
        writer.flush()
        zip.closeEntry()
    }

    private fun writeSheet(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        entryName: String,
        tabSelected: Boolean,
        columnWidths: IntArray,
        headers: List<String>,
        writeRows: (BufferedWriter) -> Unit
    ) {
        zip.putNextEntry(ZipEntry(entryName))
        writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        writer.write("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">")
        writer.write("<sheetViews><sheetView")
        if (tabSelected) writer.write(" tabSelected=\"1\"")
        writer.write(" workbookViewId=\"0\"><pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/></sheetView></sheetViews>")
        writer.write("<cols>")
        for (index in columnWidths.indices) {
            val col = index + 1
            writer.write("<col min=\"")
            writer.write(col.toString())
            writer.write("\" max=\"")
            writer.write(col.toString())
            writer.write("\" width=\"")
            writer.write(columnWidths[index].toString())
            writer.write("\" customWidth=\"1\"/>")
        }
        writer.write("</cols><sheetData>")
        writer.write("<row r=\"1\">")
        for (index in headers.indices) {
            writeStringCell(writer, index, 1, headers[index], headerStyle = true)
        }
        writer.write("</row>")
        writeRows(writer)
        writer.write("</sheetData></worksheet>")
        writer.flush()
        zip.closeEntry()
    }

    private fun writeInstructionsSheet(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        rows: List<Pair<String, String>>
    ) {
        writeSheet(
            zip = zip,
            writer = writer,
            entryName = "xl/worksheets/sheet1.xml",
            tabSelected = true,
            columnWidths = INSTRUCTION_WIDTHS,
            headers = INSTRUCTION_COLUMNS
        ) { out ->
            for (index in rows.indices) {
                val rowNum = index + 2
                val item = rows[index]
                out.write("<row r=\"")
                out.write(rowNum.toString())
                out.write("\">")
                writeStringCell(out, 0, rowNum, item.first)
                writeStringCell(out, 1, rowNum, item.second)
                out.write("</row>")
            }
        }
    }

    private fun writeMeasurementsSheet(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        rows: List<BackupMeasurementRow>
    ) {
        writeSheet(
            zip = zip,
            writer = writer,
            entryName = "xl/worksheets/sheet2.xml",
            tabSelected = false,
            columnWidths = MEASUREMENT_WIDTHS,
            headers = MEASUREMENT_COLUMNS
        ) { out ->
            for (index in rows.indices) {
                val rowNum = index + 2
                val item = rows[index]
                out.write("<row r=\"")
                out.write(rowNum.toString())
                out.write("\">")
                writeStringCell(out, 0, rowNum, item.recordId)
                writeStringCell(out, 1, rowNum, item.measuredAt)
                writeStringCell(out, 2, rowNum, item.date)
                writeStringCell(out, 3, rowNum, item.time)
                writeIntCell(out, 4, rowNum, item.groupCount)
                writeIntCell(out, 5, rowNum, item.avgSystolic)
                writeIntCell(out, 6, rowNum, item.avgDiastolic)
                item.avgPulse?.let { writeIntCell(out, 7, rowNum, it) }
                writeStringCell(out, 8, rowNum, item.level)
                writeBooleanCell(out, 9, rowNum, item.highAlert)
                item.scene?.let { writeStringCell(out, 10, rowNum, it) }
                item.symptomsJson?.let { writeStringCell(out, 11, rowNum, it) }
                item.note?.let { writeStringCell(out, 12, rowNum, it) }
                item.createdAt?.let { writeStringCell(out, 13, rowNum, it) }
                item.updatedAt?.let { writeStringCell(out, 14, rowNum, it) }
                writeStringCell(out, 15, rowNum, item.averageStrategy)
                item.timePeriod?.let { writeStringCell(out, 16, rowNum, it) }
                item.symptomNote?.let { writeStringCell(out, 17, rowNum, it) }
                item.factorNote?.let { writeStringCell(out, 18, rowNum, it) }
                out.write("</row>")
            }
        }
    }

    private fun writeReadingsSheet(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        rows: List<BackupReadingRow>
    ) {
        writeSheet(
            zip = zip,
            writer = writer,
            entryName = "xl/worksheets/sheet3.xml",
            tabSelected = false,
            columnWidths = READING_WIDTHS,
            headers = READING_COLUMNS
        ) { out ->
            var rowNum = 1
            for (item in rows) {
                rowNum++
                out.write("<row r=\"")
                out.write(rowNum.toString())
                out.write("\">")
                writeStringCell(out, 0, rowNum, item.recordId)
                writeIntCell(out, 1, rowNum, item.orderIndex)
                writeIntCell(out, 2, rowNum, item.systolic)
                writeIntCell(out, 3, rowNum, item.diastolic)
                item.pulse?.let { writeIntCell(out, 4, rowNum, it) }
                out.write("</row>")
            }
        }
    }

    private fun writeMedicationsSheet(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        rows: List<BackupMedicationRow>
    ) {
        writeSheet(
            zip = zip,
            writer = writer,
            entryName = "xl/worksheets/sheet4.xml",
            tabSelected = false,
            columnWidths = MEDICATION_WIDTHS,
            headers = MEDICATION_COLUMNS
        ) { out ->
            for (index in rows.indices) {
                val rowNum = index + 2
                val item = rows[index]
                out.write("<row r=\"")
                out.write(rowNum.toString())
                out.write("\">")
                writeStringCell(out, 0, rowNum, item.backupId)
                writeStringCell(out, 1, rowNum, item.name)
                writeStringCell(out, 2, rowNum, item.dosage)
                writeBooleanCell(out, 3, rowNum, item.enabled)
                writeLongCell(out, 4, rowNum, item.createdAt)
                out.write("</row>")
            }
        }
    }

    private fun writeMedicationTimesSheet(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        rows: List<BackupMedicationTimeRow>
    ) {
        writeSheet(
            zip = zip,
            writer = writer,
            entryName = "xl/worksheets/sheet5.xml",
            tabSelected = false,
            columnWidths = MEDICATION_TIME_WIDTHS,
            headers = MEDICATION_TIME_COLUMNS
        ) { out ->
            for (index in rows.indices) {
                val rowNum = index + 2
                val item = rows[index]
                out.write("<row r=\"")
                out.write(rowNum.toString())
                out.write("\">")
                writeStringCell(out, 0, rowNum, item.backupId)
                writeStringCell(out, 1, rowNum, item.medicationBackupId)
                writeStringCell(out, 2, rowNum, item.timeText)
                writeBooleanCell(out, 3, rowNum, item.active)
                out.write("</row>")
            }
        }
    }

    private fun writeMedicationLogsSheet(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        rows: List<BackupMedicationLogRow>
    ) {
        writeSheet(
            zip = zip,
            writer = writer,
            entryName = "xl/worksheets/sheet6.xml",
            tabSelected = false,
            columnWidths = MEDICATION_LOG_WIDTHS,
            headers = MEDICATION_LOG_COLUMNS
        ) { out ->
            for (index in rows.indices) {
                val rowNum = index + 2
                val item = rows[index]
                out.write("<row r=\"")
                out.write(rowNum.toString())
                out.write("\">")
                writeStringCell(out, 0, rowNum, item.timeBackupId)
                writeLongCell(out, 1, rowNum, item.epochDay)
                writeLongCell(out, 2, rowNum, item.takenAt)
                out.write("</row>")
            }
        }
    }

    private fun <T> writeKeyValueSheet(
        zip: ZipOutputStream,
        writer: BufferedWriter,
        entryName: String,
        rows: List<T>,
        keyOf: (T) -> String,
        valueOf: (T) -> String
    ) {
        writeSheet(
            zip = zip,
            writer = writer,
            entryName = entryName,
            tabSelected = false,
            columnWidths = KEY_VALUE_WIDTHS,
            headers = KEY_VALUE_COLUMNS
        ) { out ->
            for (index in rows.indices) {
                val rowNum = index + 2
                val item = rows[index]
                out.write("<row r=\"")
                out.write(rowNum.toString())
                out.write("\">")
                writeStringCell(out, 0, rowNum, keyOf(item))
                writeStringCell(out, 1, rowNum, valueOf(item))
                out.write("</row>")
            }
        }
    }

    private fun writeCellRef(out: BufferedWriter, colIndex: Int, rowNum: Int) {
        out.write(columnName(colIndex))
        out.write(rowNum.toString())
    }

    private fun writeStringCell(
        out: BufferedWriter,
        colIndex: Int,
        rowNum: Int,
        value: String,
        headerStyle: Boolean = false
    ) {
        out.write("<c r=\"")
        writeCellRef(out, colIndex, rowNum)
        if (headerStyle) out.write("\" s=\"1")
        out.write("\" t=\"inlineStr\"><is><t")
        if (needsSpacePreserve(value)) out.write(" xml:space=\"preserve\"")
        out.write(">")
        writeXmlEscaped(out, value)
        out.write("</t></is></c>")
    }

    private fun writeIntCell(out: BufferedWriter, colIndex: Int, rowNum: Int, value: Int) {
        out.write("<c r=\"")
        writeCellRef(out, colIndex, rowNum)
        out.write("\"><v>")
        out.write(value.toString())
        out.write("</v></c>")
    }

    private fun writeLongCell(out: BufferedWriter, colIndex: Int, rowNum: Int, value: Long) {
        out.write("<c r=\"")
        writeCellRef(out, colIndex, rowNum)
        out.write("\"><v>")
        out.write(value.toString())
        out.write("</v></c>")
    }

    private fun writeBooleanCell(out: BufferedWriter, colIndex: Int, rowNum: Int, value: Boolean) {
        out.write("<c r=\"")
        writeCellRef(out, colIndex, rowNum)
        out.write("\" t=\"b\"><v>")
        out.write(if (value) "1" else "0")
        out.write("</v></c>")
    }

    private fun needsSpacePreserve(value: String): Boolean {
        if (value.isEmpty()) return false
        val first = value[0]
        val last = value[value.length - 1]
        if (first <= ' ' || last <= ' ') return true
        for (i in value.indices) {
            val ch = value[i]
            if (ch == '\n' || ch == '\r' || ch == '\t') return true
        }
        return false
    }

    private fun writeXmlEscaped(out: BufferedWriter, value: String) {
        var chunkStart = 0
        for (i in value.indices) {
            val ch = value[i]
            val replacement = when {
                ch == '&' -> "&amp;"
                ch == '<' -> "&lt;"
                ch == '>' -> "&gt;"
                ch == '\r' -> "&#13;"
                isInvalidXml10Char(ch) -> ""
                else -> null
            }
            if (replacement != null) {
                if (i > chunkStart) out.write(value, chunkStart, i - chunkStart)
                if (replacement.isNotEmpty()) out.write(replacement)
                chunkStart = i + 1
            }
        }
        if (chunkStart < value.length) {
            out.write(value, chunkStart, value.length - chunkStart)
        }
    }

    private fun isInvalidXml10Char(ch: Char): Boolean {
        val code = ch.code
        return (code < 0x20 && code != 0x09 && code != 0x0A && code != 0x0D) ||
            code == 0xFFFE || code == 0xFFFF
    }

    private fun columnName(index: Int): String {
        if (index in COLUMN_LETTERS.indices) return COLUMN_LETTERS[index]
        val sb = StringBuilder(3)
        var n = index + 1
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.append(('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    companion object {
        const val TEMPLATE_ASSET_NAME = "backup_template_v1.xlsx"
        private const val BUFFER_SIZE = 16 * 1024

        private val COLUMN_LETTERS = Array(26) { ('A'.code + it).toChar().toString() }

        private val INSTRUCTION_COLUMNS = listOf("项目", "说明")
        private val INSTRUCTION_WIDTHS = intArrayOf(18, 68)
        private val KEY_VALUE_COLUMNS = listOf("key", "value")
        private val KEY_VALUE_WIDTHS = intArrayOf(28, 34)

        val MEASUREMENT_COLUMNS = listOf(
            "record_id",
            "measured_at",
            "date",
            "time",
            "group_count",
            "avg_sys",
            "avg_dia",
            "avg_pulse",
            "level",
            "high_alert",
            "scene",
            "symptoms_json",
            "note",
            "created_at",
            "updated_at",
            "average_strategy",
            "time_period",
            "symptom_note",
            "factor_note"
        )
        private val MEASUREMENT_WIDTHS = intArrayOf(
            38, 21, 13, 13, 13, 13, 13, 13, 13, 13, 13, 13, 36, 21, 21, 13, 13, 36, 36
        )

        val READING_COLUMNS = listOf(
            "record_id",
            "order_index",
            "systolic",
            "diastolic",
            "pulse"
        )
        private val READING_WIDTHS = intArrayOf(38, 14, 14, 14, 14)

        val MEDICATION_COLUMNS = listOf("backup_id", "name", "dosage", "enabled", "created_at")
        private val MEDICATION_WIDTHS = intArrayOf(24, 24, 24, 24, 24)

        val MEDICATION_TIME_COLUMNS = listOf("backup_id", "medication_backup_id", "time_text", "active")
        private val MEDICATION_TIME_WIDTHS = intArrayOf(24, 24, 24, 24)

        val MEDICATION_LOG_COLUMNS = listOf("time_backup_id", "epoch_day", "taken_at")
        private val MEDICATION_LOG_WIDTHS = intArrayOf(24, 24, 24)

        private const val CONTENT_TYPES_XML =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
                "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
                "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
                "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
                "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet2.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet3.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet4.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet5.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet6.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet7.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "<Override PartName=\"/xl/worksheets/sheet8.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
                "</Types>"

        private const val ROOT_RELS_XML =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>" +
                "</Relationships>"

        private const val WORKBOOK_XML =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
                "<sheets>" +
                "<sheet name=\"使用说明\" sheetId=\"1\" r:id=\"rId1\"/>" +
                "<sheet name=\"测量记录\" sheetId=\"2\" r:id=\"rId2\"/>" +
                "<sheet name=\"原始读数\" sheetId=\"3\" r:id=\"rId3\"/>" +
                "<sheet name=\"药品\" sheetId=\"4\" r:id=\"rId4\"/>" +
                "<sheet name=\"服药时间\" sheetId=\"5\" r:id=\"rId5\"/>" +
                "<sheet name=\"服药打卡\" sheetId=\"6\" r:id=\"rId6\"/>" +
                "<sheet name=\"用户资料\" sheetId=\"7\" r:id=\"rId7\"/>" +
                "<sheet name=\"导出信息\" sheetId=\"8\" r:id=\"rId8\"/>" +
                "</sheets>" +
                "</workbook>"

        private const val WORKBOOK_RELS_XML =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
                "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet2.xml\"/>" +
                "<Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet3.xml\"/>" +
                "<Relationship Id=\"rId4\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet4.xml\"/>" +
                "<Relationship Id=\"rId5\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet5.xml\"/>" +
                "<Relationship Id=\"rId6\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet6.xml\"/>" +
                "<Relationship Id=\"rId7\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet7.xml\"/>" +
                "<Relationship Id=\"rId8\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet8.xml\"/>" +
                "<Relationship Id=\"rId9\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>" +
                "</Relationships>"

        /** 与 backup_template_v1.xlsx 的 xl/styles.xml 完全一致：索引 0 正文，索引 1 蓝底白字加粗表头。 */
        private const val STYLES_XML =
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" +
                "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">" +
                "<fonts count=\"2\">" +
                "<font><sz val=\"11\"/><name val=\"Calibri\"/></font>" +
                "<font><b/><sz val=\"11\"/><color rgb=\"FFFFFFFF\"/><name val=\"Calibri\"/></font>" +
                "</fonts>" +
                "<fills count=\"3\">" +
                "<fill><patternFill patternType=\"none\"/></fill>" +
                "<fill><patternFill patternType=\"gray125\"/></fill>" +
                "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF2563EB\"/><bgColor indexed=\"64\"/></patternFill></fill>" +
                "</fills>" +
                "<borders count=\"1\"><border><left/><right/><top/><bottom/><diagonal/></border></borders>" +
                "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>" +
                "<cellXfs count=\"2\">" +
                "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>" +
                "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"0\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\"/>" +
                "</cellXfs>" +
                "</styleSheet>"
    }
}
