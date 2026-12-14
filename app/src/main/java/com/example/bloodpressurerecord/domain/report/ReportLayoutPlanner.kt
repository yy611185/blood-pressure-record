package com.example.bloodpressurerecord.domain.report

import com.example.bloodpressurerecord.domain.calculator.SessionStatisticsCalculator
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter

fun interface ReportTextMetrics {
    fun width(text: String, size: Float, bold: Boolean): Float

    /**
     * 返回 [text] 从 [start] 起在 [maxWidth] 内可容纳的最大字符数（UTF-16 长度），
     * 保证停在合法 Unicode 码点边界，不截断代理对。
     * Android 渲染实现覆写为单次原生 Paint.breakText（O(L)）；JVM 测试走默认二分回退（O(log L)）。
     */
    fun breakText(
        text: String,
        start: Int,
        end: Int,
        maxWidth: Float,
        size: Float,
        bold: Boolean
    ): Int {
        if (start >= end || maxWidth <= 0f) return 0
        if (width(text.substring(start, end), size, bold) <= maxWidth) return end - start
        val boundaries = IntArray(end - start + 1)
        var count = 0
        var cursor = start
        boundaries[count++] = start
        while (cursor < end) {
            cursor = text.offsetByCodePoints(cursor, 1)
            boundaries[count++] = cursor
        }
        var lo = 0
        var hi = count - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (width(text.substring(start, boundaries[mid]), size, bold) <= maxWidth) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        return boundaries[lo] - start
    }
}

/** 由渲染主题注入模板尺寸；领域层不依赖 Android 字体或画布。 */
data class ReportLayoutSpec(
    val pageWidth: Float = 595.28f,
    val pageHeight: Float = 841.89f,
    val margin: Float = 40f,
    val contentWidth: Float = 515.28f,
    val detailRowsPerPage: Int = 30,
    val detailRowHeight: Float = 17.5f,
    val noteColumnWidth: Float = 161.28f,
    val bodySize: Float = 10.5f,
    val smallSize: Float = 8.5f,
    val tinySize: Float = 7.5f,
    val cellPadding: Float = 4f,
    val summaryNoteLines: Int = 5,
    val summaryMedicationCount: Int = 2,
    val summaryMedicationLabelWidth: Float = 150f,
    val summaryMedicationTimeWidth: Float = 95f,
    val supplementLinesPerPage: Int = 30,
    val trendPlotWidth: Float = 449.28f,
    val trendLabelInterval: Int = 5,
    val trendLabelGap: Float = 2f
) {
    init {
        require(detailRowsPerPage > 0 && supplementLinesPerPage > 0)
        require(summaryNoteLines >= 0 && summaryMedicationCount >= 0)
        require(contentWidth > 0 && noteColumnWidth > cellPadding * 2)
        require(trendPlotWidth > 0 && trendLabelInterval > 0 && trendLabelGap >= 0 && tinySize > 0)
    }
}

data class ReportTextLine(val text: String, val bold: Boolean = false, val prefix: String? = null)
/** xOffset only shifts the date label; its measurement point and axis tick stay at the day slot center. */
data class TrendDateLabel(val dayIndex: Int, val text: String, val vertical: Boolean, val xOffset: Float = 0f)
data class ReportDetailRow(
    val date: LocalDate, val morning: ReportMeasurement?, val evening: ReportMeasurement?, val noteText: String,
    val morningCount: Int = if (morning == null) 0 else 1,
    val eveningCount: Int = if (evening == null) 0 else 1,
    val morningTimeLabel: String? = null,
    val eveningTimeLabel: String? = null
)
sealed interface ReportPage {
    data class Summary(
        val noteLines: List<ReportTextLine>,
        val medications: List<ReportMedicationSummary>,
        val hiddenMedicationCount: Int,
        val hiddenNoteCount: Int,
        val dateLabels: List<TrendDateLabel> = emptyList()
    ) : ReportPage
    data class DailyDetail(val rows: List<ReportDetailRow>) : ReportPage
    data class Supplement(val lines: List<ReportTextLine>) : ReportPage
}
data class ReportLayoutPlan(val report: BpReport, val pages: List<ReportPage>) {
    val pageCount: Int get() = pages.size
}

object ReportLayoutPlanner {
    private val dateFormat = DateTimeFormatter.ofPattern("MM-dd")
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")
    private val trendDateFormat = DateTimeFormatter.ofPattern("M/d")

    fun plan(report: BpReport, spec: ReportLayoutSpec, metrics: ReportTextMetrics): ReportLayoutPlan {
        val sevenDay = report.template == ReportTemplate.HOME_SEVEN_DAY
        require(!sevenDay || report.period.dayCount == ReportPolicy.SEVEN_DAY_LENGTH)
        val notesByMeasurement = report.notes.associateBy { it.measurementId }
        val fullNotesNeeded = linkedSetOf<Int>()
        val rows = report.days.flatMap { day ->
            (0 until if (sevenDay) 1 else maxOf(day.morning.size, day.evening.size, 1)).map { index ->
                val morning = if (sevenDay) aggregate(day.morning) else day.morning.getOrNull(index)
                val evening = if (sevenDay) aggregate(day.evening) else day.evening.getOrNull(index)
                val noteMeasurements = if (sevenDay) day.morning + day.evening + day.other else listOfNotNull(morning, evening)
                val notes = noteMeasurements.mapNotNull { notesByMeasurement[it.id] }
                val text = notes.joinToString("；") { "[${it.reference}] ${it.text}" }
                val width = spec.noteColumnWidth - spec.cellPadding * 2
                // The daily table uses the body font; a smaller measurement could hide text without a supplement.
                val display = fitSingleLine(text, width, spec.bodySize, metrics)
                if (display != text) notes.forEach { fullNotesNeeded += it.reference }
                ReportDetailRow(
                    day.date, morning, evening, display,
                    if (sevenDay) day.morning.size else if (morning == null) 0 else 1,
                    if (sevenDay) day.evening.size else if (evening == null) 0 else 1,
                    ReportPolicy.MULTIPLE_MEASUREMENTS.takeIf { sevenDay && day.morning.size > 1 },
                    ReportPolicy.MULTIPLE_MEASUREMENTS.takeIf { sevenDay && day.evening.size > 1 }
                )
            }
        }

        val summaryLines = ArrayList<ReportTextLine>()
        var completedSummaryNotes = 0
        for (note in report.notes) {
            val room = spec.summaryNoteLines - summaryLines.size
            if (room <= 0) break
            val prefix = "${dateFormat.format(note.date)} [${note.reference}] "
            val width = (spec.contentWidth - metrics.width(prefix, spec.bodySize, true)).coerceAtLeast(spec.bodySize)
            // One extra line distinguishes an exact fit from a partially shown note.
            // Full detail and supplement layout remain independent of the summary.
            val lines = wrap(note.text, width, spec.bodySize, metrics, maxLines = room + 1)
            for (index in 0 until minOf(room, lines.size)) {
                summaryLines += ReportTextLine(lines[index], prefix = prefix.takeIf { index == 0 })
            }
            if (lines.size <= room) completedSummaryNotes++
        }

        val supplement = ArrayList<ReportTextLine>()
        fun addWrapped(text: String, bold: Boolean = false) {
            wrap(text, spec.contentWidth, spec.bodySize, metrics, bold).forEach {
                supplement += ReportTextLine(it, bold)
            }
        }
        fun addMeasurement(record: ReportMeasurement, periodLabel: String = "") {
            val local = Instant.ofEpochMilli(record.measuredAt).atZone(report.period.zoneId)
            val note = notesByMeasurement[record.id]
            val riskLabel = if (record.containsHighRiskReading) "  含高风险读数" else ""
            addWrapped("${dateFormat.format(local)} ${timeFormat.format(local)} $periodLabel ${record.systolic}/${record.diastolic} mmHg  脉搏 ${record.pulse?.toString() ?: "—"} 次/分$riskLabel${note?.let { "  备注 [${it.reference}]" } ?: ""}")
            note?.let { fullNotesNeeded += it.reference }
        }
        if (sevenDay) {
            val repeatedPeriods = report.days.flatMap { day ->
                listOf("早" to day.morning, "晚" to day.evening).filter { it.second.size > 1 }
            }
            if (repeatedPeriods.isNotEmpty()) {
                addWrapped(ReportPolicy.MULTIPLE_MEASUREMENTS_DETAIL, true)
                repeatedPeriods.forEach { (label, records) -> records.forEach { addMeasurement(it, label) } }
            }
        }
        val otherRecords = report.days.flatMap { it.other }
        if (otherRecords.isNotEmpty()) {
            addWrapped("其他时段测量", true)
            otherRecords.forEach { addMeasurement(it) }
        }
        val longNotes = report.notes.filter { it.reference in fullNotesNeeded }
        if (longNotes.isNotEmpty()) {
            addWrapped("完整备注", true)
            longNotes.forEach { note -> addWrapped("${dateFormat.format(note.date)} [${note.reference}] ${note.text}") }
        }
        val extraMedications = report.medications.drop(spec.summaryMedicationCount)
        val supplementaryMedications = report.medications.filterIndexed { index, medication ->
            index >= spec.summaryMedicationCount ||
                metrics.width("${medication.name} ${medication.dosage}", spec.bodySize, true) > spec.summaryMedicationLabelWidth ||
                metrics.width(medication.activeTimes.joinToString("、"), spec.smallSize, false) > spec.summaryMedicationTimeWidth
        }
        if (supplementaryMedications.isNotEmpty()) {
            addWrapped("用药补充", true)
            supplementaryMedications.forEach { medication ->
                addWrapped("${medication.name} ${medication.dosage}", true)
                addWrapped("当前${if (medication.enabled) "启用" else "停用"}；时间：${medication.activeTimes.joinToString("、").ifEmpty { "未设置" }}；保留打卡 ${medication.intakeCount} 次")
            }
            addWrapped(ReportPolicy.MEDICATION_NOTICE)
        }
        return ReportLayoutPlan(report, buildList {
            add(ReportPage.Summary(
                summaryLines, report.medications.take(spec.summaryMedicationCount), extraMedications.size,
                report.notes.size - completedSummaryNotes, trendDateLabels(report, spec, metrics)
            ))
            rows.chunked(spec.detailRowsPerPage).forEach { add(ReportPage.DailyDetail(it)) }
            supplement.chunked(spec.supplementLinesPerPage).forEach { add(ReportPage.Supplement(it)) }
        })
    }

    /** 仅合并明细单元格；ReportDay 中的逐次测量及总体统计保持不变。 */
    private fun aggregate(records: List<ReportMeasurement>): ReportMeasurement? {
        if (records.size <= 1) return records.firstOrNull()
        val pressure = requireNotNull(SessionStatisticsCalculator.pressureAverage(records, { it.systolic }, { it.diastolic }))
        return records.first().copy(
            systolic = pressure.first, diastolic = pressure.second,
            pulse = SessionStatisticsCalculator.pulseAverage(records) { it.pulse }, note = null,
            containsHighRiskReading = records.any { it.containsHighRiskReading }
        )
    }

    private fun trendDateLabels(report: BpReport, spec: ReportLayoutSpec, metrics: ReportTextMetrics): List<TrendDateLabel> {
        val indices = report.days.indices.filter { it % spec.trendLabelInterval == 0 || it == report.days.lastIndex }
        val texts = indices.map { trendDateFormat.format(report.days[it].date) }
        val slotWidth = spec.trendPlotWidth / report.period.dayCount
        val labelWidths = texts.map { metrics.width(it, spec.tinySize, false) }
        val maxLabelWidth = labelWidths.maxOrNull() ?: 0f
        val vertical = slotWidth * spec.trendLabelInterval < maxLabelWidth + spec.trendLabelGap
        return indices.mapIndexed { index, dayIndex ->
            val offset = if (index == indices.lastIndex && index > 0) {
                val separation = (dayIndex - indices[index - 1]) * slotWidth
                val minimumSeparation = if (vertical) spec.tinySize + spec.trendLabelGap else
                    (labelWidths[index - 1] + labelWidths[index]) / 2 + spec.trendLabelGap
                (minimumSeparation - separation).coerceAtLeast(0f)
            } else 0f
            TrendDateLabel(dayIndex, texts[index], vertical, offset)
        }
    }

    private fun fitSingleLine(text: String, width: Float, size: Float, metrics: ReportTextMetrics): String {
        val firstLineEnd = findFirstLineEnd(text)
        if (firstLineEnd == text.length && metrics.width(text, size, false) <= width) return text
        val first = if (firstLineEnd == text.length) text else text.substring(0, firstLineEnd)
        val ellipsisWidth = metrics.width("…", size, false)
        val available = (width - ellipsisWidth).coerceAtLeast(0f)
        var end = metrics.breakText(first, 0, first.length, available, size, false)
            .coerceIn(0, first.length)
        // 避免字距调整（kerning）导致省略号拼接后微小偏差：仅做 1–2 个码点修正。
        while (end > 0 && metrics.width(first.substring(0, end) + "…", size, false) > width) {
            end = first.offsetByCodePoints(end, -1)
        }
        while (end < first.length) {
            val next = first.offsetByCodePoints(end, 1)
            if (metrics.width(first.substring(0, next) + "…", size, false) <= width) {
                end = next
            } else {
                break
            }
        }
        return first.substring(0, end) + "…"
    }

    private fun findFirstLineEnd(text: String): Int {
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '\n' || ch == '\r') return i
        }
        return text.length
    }

    private fun wrap(
        text: String, width: Float, size: Float, metrics: ReportTextMetrics, bold: Boolean = false,
        maxLines: Int = Int.MAX_VALUE
    ): List<String> {
        val lines = ArrayList<String>()
        var paragraphStart = 0
        var i = 0
        val length = text.length
        while (i <= length && lines.size < maxLines) {
            val isBreak = i == length || text[i] == '\n' || text[i] == '\r'
            if (isBreak) {
                wrapParagraph(text, paragraphStart, i, width, size, metrics, bold, lines, maxLines)
                if (i < length && text[i] == '\r' && i + 1 < length && text[i + 1] == '\n') {
                    i += 2
                } else {
                    i += 1
                }
                paragraphStart = i
            } else {
                i += 1
            }
        }
        return lines
    }

    private fun wrapParagraph(
        text: String,
        pStart: Int,
        pEnd: Int,
        width: Float,
        size: Float,
        metrics: ReportTextMetrics,
        bold: Boolean,
        out: MutableList<String>,
        maxLines: Int
    ) {
        if (pStart >= pEnd) {
            out += ""
            return
        }
        var start = pStart
        while (start < pEnd && out.size < maxLines) {
            var taken = metrics.breakText(text, start, pEnd, width, size, bold)
                .coerceIn(0, pEnd - start)
            // 确保不落在代理对中间
            if (taken > 0 && start + taken < pEnd && Character.isLowSurrogate(text[start + taken])) {
                taken = text.offsetByCodePoints(start + taken, -1) - start
            }
            // 极窄列宽下至少推进一个完整码点，保证循环终止
            if (taken <= 0) {
                taken = text.offsetByCodePoints(start, 1) - start
            }
            out += text.substring(start, start + taken)
            start += taken
        }
    }
}
