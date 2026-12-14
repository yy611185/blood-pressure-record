package com.example.bloodpressurerecord.data.repository.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureTimeMillis

class BackupFileWriterTest {
    @Test
    fun repetitivePrefixIsRejectedEvenWhenTheTailLowersTheOverallRatio() {
        val random = kotlin.random.Random(42)
        val prefix = List(60) { "key" to "a".repeat(20000) }
        val tail = List(20) {
            "key" to CharArray(10000) { random.nextInt(65, 91).toChar() }.concatToString()
        }
        val payload = samplePayload().copy(instructions = prefix + tail)
        assertThrows(BackupFormatException::class.java) { writeToBytes(payload) }
    }

    @Test
    fun exportRejectsAnEntryBeyondTheImportCompressionLimit() {
        val payload = samplePayload().copy(instructions = List(100) { "key" to "a".repeat(20000) })
        assertThrows(BackupFormatException::class.java) { writeToBytes(payload) }
    }


    @Test
    fun readXlsx_preservesMedicationTimestampsFromNumericScientificAndTextCellsAcrossLocales() {
        val createdAt = 1_795_432_167_891L
        val takenAt = 1_795_432_234_567L
        val payload = samplePayload().copy(
            medications = listOf(BackupMedicationRow("med", "药品", "1片", true, createdAt)),
            medicationTimes = listOf(BackupMedicationTimeRow("time", "med", "08:00")),
            medicationLogs = listOf(BackupMedicationLogRow("time", 20_780, takenAt))
        )
        val streamingBytes = writeToBytes(payload)

        // 模拟 Excel/POI 写出科学计数法数值与带空格文本单元格的场景。
        val scientificBytes = rewriteZipEntry(streamingBytes, "xl/worksheets/sheet4.xml") { xml ->
            xml.replace("<v>$createdAt</v>", "<v>1.795432167891E12</v>")
        }.let { bytes ->
            rewriteZipEntry(bytes, "xl/worksheets/sheet6.xml") { xml ->
                xml.replace("<v>$takenAt</v>", "<v>1.795432234567E12</v>")
            }
        }
        val textBytes = rewriteZipEntry(streamingBytes, "xl/worksheets/sheet4.xml") { xml ->
            xml.replace("<c r=\"E2\"><v>$createdAt</v></c>", "<c r=\"E2\" t=\"inlineStr\"><is><t xml:space=\"preserve\"> $createdAt </t></is></c>")
        }.let { bytes ->
            rewriteZipEntry(bytes, "xl/worksheets/sheet6.xml") { xml ->
                xml.replace("<c r=\"C2\"><v>$takenAt</v></c>", "<c r=\"C2\" t=\"inlineStr\"><is><t>$takenAt</t></is></c>")
            }
        }

        val previousLocale = Locale.getDefault()
        try {
            for (locale in listOf(Locale.US, Locale.GERMANY)) {
                Locale.setDefault(locale)
                for (bytes in listOf(streamingBytes, scientificBytes, textBytes)) {
                    val document = BackupFileReader().readXlsx(ByteArrayInputStream(bytes))
                    assertEquals(payload.medications, document.medications)
                    assertEquals(payload.medicationLogs, document.medicationLogs)
                }
            }
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun writeXlsx_createsVersion6SheetsWithExplicitAverageStrategyAndNotes() {
        val bytes = writeToBytes(samplePayload())
        assertWorkbookContainsExportedMeasurement(bytes)
    }

    @Test
    fun writeXlsx_acceptsTemplateStreamForBackwardCompatibility() {
        val template = listOf(
            File("app/src/main/assets/${BackupFileWriter.TEMPLATE_ASSET_NAME}"),
            File("src/main/assets/${BackupFileWriter.TEMPLATE_ASSET_NAME}")
        ).firstOrNull { it.exists() }

        val bytes = ByteArrayOutputStream().use { output ->
            if (template != null) {
                FileInputStream(template).use { input ->
                    BackupFileWriter().writeXlsx(samplePayload(), output, input)
                }
            } else {
                BackupFileWriter().writeXlsx(samplePayload(), output)
            }
            output.toByteArray()
        }

        assertWorkbookContainsExportedMeasurement(bytes)
    }

    @Test
    fun readXlsx_preservesSpecialXmlCharsAndWhitespaceInNotes() {
        val specialNote = "  收缩压 < 140 & 舒张压 > 80\n第二行\t带制表符  "
        val payload = samplePayload().copy(
            measurements = listOf(
                samplePayload().measurements.single().copy(
                    note = specialNote,
                    symptomNote = "头晕&心悸<轻度>",
                    factorNote = "运动后\u0000\u0007恢复"
                )
            )
        )
        val bytes = writeToBytes(payload)
        val imported = BackupFileReader().readXlsx(ByteArrayInputStream(bytes)).measurements.single()
        assertEquals(specialNote.trim(), imported.note)
        assertEquals("头晕&心悸<轻度>", imported.symptomNote)
        assertEquals("运动后恢复", imported.factorNote)
    }

    @Test
    fun readXlsx_preservesNewFieldsAndAcceptsV5WithoutNewColumns() {
        val bytes = writeToBytes(samplePayload())
        val imported = BackupFileReader().readXlsx(ByteArrayInputStream(bytes)).measurements.single()
        assertEquals("清晨", imported.timePeriod)
        assertEquals("有点头晕", imported.symptomNote)
        assertEquals("睡眠不足", imported.factorNote)
        assertEquals(119, imported.backupAvgSystolic)
        assertEquals("DISCARD_FIRST", imported.backupAverageStrategy)

        // 构造 v5 兼容文件：降级版本号并移除 Q/R/S 三列（time_period / symptom_note / factor_note）。
        val v5Bytes = rewriteZipEntry(bytes, "xl/worksheets/sheet8.xml") { xml ->
            xml.replace("<t>6</t>", "<t>5</t>")
        }.let { b ->
            rewriteZipEntry(b, "xl/worksheets/sheet2.xml") { xml ->
                xml.replace(Regex("<c r=\"[QRS][12]\"[^>]*>.*?</c>"), "")
            }
        }
        val legacy = BackupFileReader().readXlsx(ByteArrayInputStream(v5Bytes)).measurements.single()
        assertNull(legacy.timePeriod)
        assertNull(legacy.symptomNote)
        assertNull(legacy.factorNote)
        assertEquals(119, legacy.backupAvgSystolic)
        assertEquals("晨起", legacy.scene)
    }

    @Test
    fun readXlsx_supportsExcelSharedStringsPlacedAfterWorksheetsAndIgnoresPhoneticRuns() {
        // 构造由 Excel/WPS 重存的典型结构：worksheet 使用 t="s" 且 sharedStrings.xml 排在 ZIP 末尾。
        val xlsx = buildCustomZip(
            "[Content_Types].xml" to "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"/>",
            "xl/worksheets/sheet1.xml" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>" +
                "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>1</v></c></row>" +
                "<row r=\"2\"><c r=\"A2\" t=\"s\"><v>2</v></c><c r=\"B2\"><v>3</v></c></row>" +
                "</sheetData></worksheet>",
            "xl/worksheets/sheet2.xml" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>" +
                "<row r=\"1\">" +
                "<c r=\"A1\" t=\"s\"><v>3</v></c><c r=\"B1\" t=\"s\"><v>4</v></c>" +
                "<c r=\"C1\" t=\"s\"><v>5</v></c><c r=\"D1\" t=\"s\"><v>6</v></c>" +
                "<c r=\"E1\" t=\"s\"><v>7</v></c><c r=\"F1\" t=\"s\"><v>8</v></c>" +
                "<c r=\"G1\" t=\"s\"><v>9</v></c><c r=\"H1\" t=\"s\"><v>10</v></c>" +
                "<c r=\"I1\" t=\"s\"><v>11</v></c><c r=\"J1\" t=\"s\"><v>12</v></c>" +
                "</row>" +
                "<row r=\"2\">" +
                "<c r=\"A2\" t=\"s\"><v>13</v></c><c r=\"B2\" t=\"s\"><v>14</v></c>" +
                "<c r=\"C2\"><v>1.0</v></c><c r=\"D2\"><v>125.0</v></c>" +
                "<c r=\"E2\"><v>82</v></c><c r=\"F2\"><v>68</v></c>" +
                "<c r=\"G2\" t=\"s\"><v>15</v></c><c r=\"H2\" t=\"b\"><v>0</v></c>" +
                "<c r=\"I2\" t=\"s\"><v>16</v></c><c r=\"J2\" t=\"s\"><v>17</v></c>" +
                "</row>" +
                "</sheetData></worksheet>",
            "xl/worksheets/sheet3.xml" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\"><sheetData>" +
                "<row r=\"1\">" +
                "<c r=\"A1\" t=\"s\"><v>3</v></c><c r=\"B1\" t=\"s\"><v>18</v></c>" +
                "<c r=\"C1\" t=\"s\"><v>19</v></c><c r=\"D1\" t=\"s\"><v>20</v></c><c r=\"E1\" t=\"s\"><v>21</v></c>" +
                "</row>" +
                "<row r=\"2\">" +
                "<c r=\"A2\" t=\"s\"><v>13</v></c><c r=\"B2\"><v>1</v></c>" +
                "<c r=\"C2\"><v>125</v></c><c r=\"D2\"><v>82</v></c><c r=\"E2\"><v>68</v></c>" +
                "</row>" +
                "</sheetData></worksheet>",
            "xl/workbook.xml" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>" +
                "<sheet name=\"导出信息\" sheetId=\"1\" r:id=\"rId1\"/>" +
                "<sheet name=\"测量记录\" sheetId=\"2\" r:id=\"rId2\"/>" +
                "<sheet name=\"原始读数\" sheetId=\"3\" r:id=\"rId3\"/>" +
                "</sheets></workbook>",
            "xl/_rels/workbook.xml.rels" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
                "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
                "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet2.xml\"/>" +
                "<Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet3.xml\"/>" +
                "</Relationships>",
            "xl/sharedStrings.xml" to
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" count=\"22\" uniqueCount=\"22\">" +
                "<si><t>key</t></si><si><t>value</t></si><si><t>export_format_version</t></si>" +
                "<si><t>record_id</t></si><si><t>measured_at</t></si><si><t>group_count</t></si>" +
                "<si><t>avg_sys</t></si><si><t>avg_dia</t></si><si><t>avg_pulse</t></si>" +
                "<si><t>level</t></si><si><t>high_alert</t></si><si><t>average_strategy</t></si><si><t>note</t></si>" +
                "<si><t>excel-rec-1</t></si><si><t>2026-04-23 09:00:00</t></si><si><t>HIGH_NORMAL</t></si>" +
                "<si><t>ALL</t></si><si><r><t>富文本</t></r><r><t>备注</t></r><rPh sb=\"0\" eb=\"2\"><t>PHONETIC</t></rPh></si>" +
                "<si><t>order_index</t></si><si><t>systolic</t></si><si><t>diastolic</t></si><si><t>pulse</t></si>" +
                "</sst>"
        )

        val document = BackupFileReader().readXlsx(ByteArrayInputStream(xlsx))
        assertEquals("3", document.meta["export_format_version"])
        val m = document.measurements.single()
        assertEquals("excel-rec-1", m.recordId)
        assertEquals(1, m.backupGroupCount)
        assertEquals(125, m.backupAvgSystolic)
        assertEquals(82, m.backupAvgDiastolic)
        assertEquals(68, m.backupAvgPulse)
        assertEquals(false, m.backupHighAlert)
        assertEquals("富文本备注", m.note)
        assertEquals(1, m.readings.size)
    }

    @Test
    fun readXlsx_rejectsDtdXxePathTraversalDuplicateEntriesAndZipBomb() {
        val valid = writeToBytes(samplePayload())

        val withDtd = rewriteZipEntry(valid, "xl/workbook.xml") { xml ->
            xml.replace(
                "<workbook",
                "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><workbook"
            )
        }
        assertThrows(BackupFormatException::class.java) {
            BackupFileReader().readXlsx(ByteArrayInputStream(withDtd))
        }

        val withTraversal = buildCustomZip(
            "../evil.xml" to "<root/>"
        )
        assertThrows(BackupFormatException::class.java) {
            BackupFileReader().readXlsx(ByteArrayInputStream(withTraversal))
        }

        val withDuplicate = ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("xl/workbook.xml"))
                zos.write("<workbook/>".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("xl\\workbook.xml"))
                zos.write("<workbook/>".toByteArray())
                zos.closeEntry()
            }
            out.toByteArray()
        }
        assertThrows(BackupFormatException::class.java) {
            BackupFileReader().readXlsx(ByteArrayInputStream(withDuplicate))
        }

        // 高压缩比炸弹：2 MB 零字节压成 ~2 KB（膨胀比 ~1000x > 100x 上限）。
        val bomb = ByteArrayOutputStream().use { out ->
            ZipOutputStream(out).use { zos ->
                zos.putNextEntry(ZipEntry("xl/bomb.bin"))
                zos.write(ByteArray(2 * 1024 * 1024))
                zos.closeEntry()
            }
            out.toByteArray()
        }
        assertThrows(BackupFormatException::class.java) {
            BackupFileReader().readXlsx(ByteArrayInputStream(bomb))
        }
    }

    @Test
    fun streamingExportAndSinglePassImport_handlesFiveThousandRecordsFastAndLosslessly() {
        val measurements = ArrayList<BackupMeasurementRow>(5_000)
        val readings = ArrayList<BackupReadingRow>(15_000)
        for (i in 0 until 5_000) {
            val id = "rec-$i"
            val r1 = BackupReadingValue(115 + (i % 45), 72 + (i % 25), if (i % 5 == 0) null else 65 + (i % 25))
            val r2 = BackupReadingValue(118 + (i % 40), 74 + (i % 20), 68 + (i % 20))
            val r3 = BackupReadingValue(116 + (i % 42), 73 + (i % 22), 66 + (i % 22))
            measurements += BackupMeasurementRow(
                recordId = id,
                measuredAt = "2026-04-23 08:30:00",
                date = "2026-04-23",
                time = "08:30",
                groupCount = 3,
                readings = listOf(r1, r2, r3),
                avgSystolic = 117 + (i % 40),
                avgDiastolic = 73 + (i % 22),
                avgPulse = 67 + (i % 20),
                level = "NORMAL",
                highAlert = i % 50 == 0,
                scene = "晨起",
                symptomsJson = null,
                note = if (i % 3 == 0) "备注 #$i <正常>" else null,
                createdAt = "2026-04-23 08:31:00",
                updatedAt = "2026-04-23 08:31:00",
                averageStrategy = "ALL"
            )
            readings += BackupReadingRow(id, 1, r1.systolic, r1.diastolic, r1.pulse)
            readings += BackupReadingRow(id, 2, r2.systolic, r2.diastolic, r2.pulse)
            readings += BackupReadingRow(id, 3, r3.systolic, r3.diastolic, r3.pulse)
        }
        val payload = samplePayload().copy(
            measurements = measurements,
            readings = readings,
            medications = listOf(BackupMedicationRow("medication:1", "氨氯地平", "5mg", true, 1_700_000_000_000L)),
            medicationTimes = listOf(BackupMedicationTimeRow("medication_time:1", "medication:1", "08:00", true)),
            medicationLogs = (0 until 10_000).map { BackupMedicationLogRow("medication_time:1", 20_000L + it, 1_700_000_000_000L + it * 1000L) }
        )

        lateinit var xlsxBytes: ByteArray
        val writeMs = measureTimeMillis {
            xlsxBytes = writeToBytes(payload)
        }
        lateinit var doc: BackupImportDocument
        val readMs = measureTimeMillis {
            doc = BackupFileReader().readXlsx(ByteArrayInputStream(xlsxBytes))
        }

        assertEquals(5_000, doc.measurements.size)
        assertEquals(15_000, doc.measurements.sumOf { it.readings.size })
        assertEquals(10_000, doc.medicationLogs.size)
        assertEquals("备注 #0 <正常>", doc.measurements[0].note)
        assertEquals(true, doc.measurements[0].backupHighAlert)
        assertEquals(false, doc.measurements[1].backupHighAlert)
        assertTrue("5k streaming write took ${writeMs}ms", writeMs < 3_000)
        assertTrue("5k single-pass read took ${readMs}ms", readMs < 3_000)
        assertTrue("5k xlsx size=${xlsxBytes.size} should stay well under 2 MB", xlsxBytes.size < 2 * 1024 * 1024)
    }

    private fun writeToBytes(payload: BackupExportPayload): ByteArray =
        ByteArrayOutputStream().use { output ->
            BackupFileWriter().writeXlsx(payload, output)
            output.toByteArray()
        }

    private fun buildCustomZip(vararg entries: Pair<String, String>): ByteArray =
        ByteArrayOutputStream().use { out ->
            ZipOutputStream(out, StandardCharsets.UTF_8).use { zos ->
                for ((name, content) in entries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(content.toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
            }
            out.toByteArray()
        }

    private fun rewriteZipEntry(zipBytes: ByteArray, targetName: String, transform: (String) -> String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipInputStream(ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8).use { zis ->
            ZipOutputStream(out, StandardCharsets.UTF_8).use { zos ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val data = zis.readBytes()
                    zos.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == targetName) {
                        val updated = transform(String(data, StandardCharsets.UTF_8))
                        zos.write(updated.toByteArray(StandardCharsets.UTF_8))
                    } else {
                        zos.write(data)
                    }
                    zos.closeEntry()
                    zis.closeEntry()
                }
            }
        }
        return out.toByteArray()
    }

    private fun readZipEntriesAsText(zipBytes: ByteArray): Map<String, String> {
        val entries = linkedMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entries[entry.name] = String(zis.readBytes(), StandardCharsets.UTF_8)
                zis.closeEntry()
            }
        }
        return entries
    }

    private fun samplePayload(): BackupExportPayload {
        return BackupExportPayload(
            instructions = listOf("文件用途" to "本地备份"),
            measurements = listOf(
                BackupMeasurementRow(
                    recordId = "record-1",
                    measuredAt = "2026-04-23 08:30:00",
                    date = "2026-04-23",
                    time = "08:30",
                    groupCount = 7,
                    readings = listOf(
                        BackupReadingValue(120, 80, 72),
                        BackupReadingValue(118, 78, null)
                    ),
                    avgSystolic = 119,
                    avgDiastolic = 79,
                    avgPulse = 72,
                    averageStrategy = "DISCARD_FIRST",
                    level = "NORMAL",
                    highAlert = false,
                    scene = "晨起",
                    symptomsJson = "[\"头晕\"]",
                    note = "morning",
                    createdAt = "2026-04-23 08:31:00",
                    updatedAt = "2026-04-23 08:31:00",
                    timePeriod = "清晨",
                    symptomNote = "有点头晕",
                    factorNote = "睡眠不足"
                )
            ),
            readings = (1..7).map { index ->
                BackupReadingRow(
                    recordId = "record-1",
                    orderIndex = index,
                    systolic = 118 + index,
                    diastolic = 78 + index,
                    pulse = 70 + index
                )
            },
            userProfile = listOf(BackupUserProfileItem("target_sys", "120")),
            meta = listOf(
                BackupMetaItem("export_format_version", "6"),
                BackupMetaItem("total_records", "1"),
                BackupMetaItem("measurement_sessions_count", "1"),
                BackupMetaItem("measurement_readings_count", "7"),
                BackupMetaItem("timezone", "Asia/Taipei")
            ),
            diagnostics = BackupExportDiagnostics(
                sessionCount = 1,
                readingCount = 7
            )
        )
    }

    private fun assertWorkbookContainsExportedMeasurement(bytes: ByteArray) {
        val entries = readZipEntriesAsText(bytes)
        val workbookXml = requireNotNull(entries["xl/workbook.xml"])
        val sheetNames = Regex("<sheet name=\"([^\"]+)\"").findAll(workbookXml).map { it.groupValues[1] }.toList()
        assertEquals(
            listOf("使用说明", "测量记录", "原始读数", "药品", "服药时间", "服药打卡", "用户资料", "导出信息"),
            sheetNames
        )
        assertTrue(requireNotNull(entries["xl/styles.xml"]).contains("FF2563EB"))
        val sheet2Xml = requireNotNull(entries["xl/worksheets/sheet2.xml"])
        assertTrue(sheet2Xml.contains("state=\"frozen\""))
        BackupFileWriter.MEASUREMENT_COLUMNS.forEach { name ->
            assertTrue("Missing header column $name", sheet2Xml.contains("<t>$name</t>"))
        }

        // 通过 BackupFileReader 完整读回并核对每个字段。
        val document = BackupFileReader().readXlsx(ByteArrayInputStream(bytes))
        val m = document.measurements.single()
        assertEquals("record-1", m.recordId)
        assertEquals(7, m.backupGroupCount)
        assertEquals(119, m.backupAvgSystolic)
        assertEquals(79, m.backupAvgDiastolic)
        assertEquals(72, m.backupAvgPulse)
        assertEquals(false, m.backupHighAlert)
        assertEquals("晨起", m.scene)
        assertEquals("[\"头晕\"]", m.symptomsJson)
        assertEquals("DISCARD_FIRST", m.backupAverageStrategy)
        assertEquals("清晨", m.timePeriod)
        assertEquals("有点头晕", m.symptomNote)
        assertEquals("睡眠不足", m.factorNote)
        assertEquals(7, m.readings.size)
        assertEquals(7, m.readings.last().orderIndex)
        assertEquals("6", document.meta["export_format_version"])
        assertEquals("1", document.meta["measurement_sessions_count"])
        assertEquals("7", document.meta["measurement_readings_count"])
        assertEquals("120", document.userProfile["target_sys"])
        assertFalse(entries.keys.any { it.contains('\\') })
    }
}
