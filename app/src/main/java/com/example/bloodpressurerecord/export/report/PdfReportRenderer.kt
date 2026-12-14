package com.example.bloodpressurerecord.export.report

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import androidx.core.graphics.withRotation
import com.example.bloodpressurerecord.domain.model.BloodPressureCategory
import com.example.bloodpressurerecord.domain.report.*
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.roundToInt

/** Android drawing only: statistics, text wrapping and page breaks are planned in the domain layer. */
class PdfReportRenderer(private val appName: String) {
    private val regular = Typeface.DEFAULT
    private val bold = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.SIMPLIFIED_CHINESE)
    private val detailDate = DateTimeFormatter.ofPattern("MM-dd E", Locale.SIMPLIFIED_CHINESE)
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.SIMPLIFIED_CHINESE)
    private val boundaries: FloatArray = FloatArray(ReportTheme.TABLE_WIDTHS.size).also { xs ->
        var x = ReportTheme.MARGIN
        for (i in ReportTheme.TABLE_WIDTHS.indices) {
            xs[i] = x
            x += ReportTheme.TABLE_WIDTHS[i]
        }
    }

    /**
     * 返回复用的原生 Paint 文本测量器，并用 Paint.breakText 实现 O(L) 单次换行/截断，
     * 避免为每个字符分配 Paint 与子串。每次调用独立实例化，确保并发渲染线程安全。
     */
    fun textMetrics(): ReportTextMetrics {
        val regularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ReportTheme.TEXT
            typeface = regular
        }
        val boldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ReportTheme.TEXT
            typeface = bold
        }
        return object : ReportTextMetrics {
            private fun paintFor(size: Float, isBold: Boolean): Paint {
                val p = if (isBold) boldPaint else regularPaint
                if (p.textSize != size) p.textSize = size
                return p
            }

            override fun width(text: String, size: Float, bold: Boolean): Float =
                paintFor(size, bold).measureText(text)

            override fun breakText(
                text: String,
                start: Int,
                end: Int,
                maxWidth: Float,
                size: Float,
                bold: Boolean
            ): Int {
                if (start >= end || maxWidth <= 0f) return 0
                val paint = paintFor(size, bold)
                var count = paint.breakText(text, start, end, true, maxWidth, null)
                if (count > 0 && start + count < end && Character.isLowSurrogate(text[start + count])) {
                    count--
                }
                return count
            }
        }
    }

    /** Publish only a complete PDF. A failed render cannot leave a readable partial report. */
    fun render(
        plan: ReportLayoutPlan,
        target: File,
        pageIndices: List<Int>? = null,
        isCancelled: () -> Boolean = { false }
    ) {
        require(!target.exists()) { "Report destination already exists" }
        val parent = requireNotNull(target.parentFile)
        check(parent.mkdirs() || parent.isDirectory)
        val partial = File(parent, "${target.name}.partial")
        try {
            renderInternal(plan, pageIndices, isCancelled) { document ->
                BufferedOutputStream(partial.outputStream(), IO_BUFFER_BYTES).use { out ->
                    document.writeTo(out)
                    out.flush()
                }
            }
            check(partial.renameTo(target)) { "Unable to publish report" }
        } finally {
            partial.delete()
        }
    }

    /** 直接向输出流写出已渲染完成的 PDF；取消时不会向 [output] 写入任何字节。 */
    internal fun renderToStream(
        plan: ReportLayoutPlan,
        output: () -> OutputStream,
        pageIndices: List<Int>? = null,
        isCancelled: () -> Boolean = { false }
    ) {
        renderInternal(plan, pageIndices, isCancelled) { document ->
            BufferedOutputStream(output(), IO_BUFFER_BYTES).use { buffered ->
                document.writeTo(buffered)
                buffered.flush()
            }
        }
    }

    private fun renderInternal(
        plan: ReportLayoutPlan,
        pageIndices: List<Int>?,
        isCancelled: () -> Boolean,
        writeDocument: (PdfDocument) -> Unit
    ) {
        val indices = pageIndices ?: plan.pages.indices.toList()
        require(indices.isNotEmpty() && indices.distinct().size == indices.size)
        require(indices.all { it in plan.pages.indices })
        val paints = RenderPaints(regular, bold)
        val document = PdfDocument()
        try {
            indices.forEachIndexed { outputIndex, pageIndex ->
                checkCancellation(isCancelled)
                val info = PdfDocument.PageInfo.Builder(
                    ReportTheme.PAGE_WIDTH, ReportTheme.PAGE_HEIGHT, outputIndex + 1
                ).create()
                val page = document.startPage(info)
                try {
                    val canvas = page.canvas
                    canvas.drawColor(ReportTheme.WHITE)
                    when (val content = plan.pages[pageIndex]) {
                        is ReportPage.Summary -> drawSummary(canvas, paints, plan.report, content)
                        is ReportPage.DailyDetail -> drawDaily(canvas, paints, plan.report, content)
                        is ReportPage.Supplement -> drawSupplement(canvas, paints, plan.report, content)
                    }
                    drawFooter(canvas, paints, pageIndex + 1, plan.pageCount)
                } finally {
                    document.finishPage(page)
                }
            }
            checkCancellation(isCancelled)
            writeDocument(document)
            checkCancellation(isCancelled)
        } finally {
            document.close()
        }
    }

    /** Draw the same planned summary at an export resolution independent of display density. */
    fun summaryBitmap(plan: ReportLayoutPlan): Bitmap {
        val summary = plan.pages.firstOrNull() as? ReportPage.Summary
            ?: error("Report has no summary page")
        val scale = ReportTheme.SUMMARY_IMAGE_DPI / ReportTheme.POINTS_PER_INCH
        val bitmap = createBitmap(
            (ReportTheme.A4_WIDTH * scale).roundToInt(),
            (ReportTheme.A4_HEIGHT * scale).roundToInt(),
            Bitmap.Config.ARGB_8888
        )
        bitmap.density = ReportTheme.SUMMARY_IMAGE_DPI
        val paints = RenderPaints(regular, bold)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(ReportTheme.WHITE)
            canvas.scale(scale, scale)
            drawSummary(canvas, paints, plan.report, summary)
            drawFooter(canvas, paints, 1, plan.pageCount)
            return bitmap
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    private fun checkCancellation(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("Report output cancelled")
    }

    private fun drawSummary(canvas: Canvas, paints: RenderPaints, report: BpReport, summary: ReportPage.Summary): Float {
        drawSummaryHeader(canvas, paints, report)
        drawCore(canvas, paints, report)
        drawTrend(canvas, paints, report, summary)
        drawDistribution(canvas, paints, report)
        drawMedications(canvas, paints, summary)
        drawNotes(canvas, paints, summary)
        return ReportTheme.FOOTER_LINE_Y - ReportTheme.MARGIN
    }

    private fun drawSummaryHeader(canvas: Canvas, paints: RenderPaints, report: BpReport): Float {
        text(canvas, paints, report.template.title, ReportTheme.MARGIN, ReportTheme.HEADER_TITLE_Y,
            ReportTheme.TITLE_SIZE, bold = true)
        text(canvas, paints, appName, ReportTheme.MARGIN, ReportTheme.HEADER_APP_Y,
            ReportTheme.CAPTION_SIZE, ReportTheme.SECONDARY_TEXT)
        if (report.template == ReportTemplate.HOME_SEVEN_DAY) {
            text(canvas, paints, ReportPolicy.SEVEN_DAY_RULES, ReportTheme.MARGIN,
                ReportTheme.SEVEN_DAY_RULES_Y, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        }
        text(canvas, paints, "统计周期  ${periodText(report)}", right, ReportTheme.HEADER_PERIOD_Y,
            ReportTheme.HEADER_META_SIZE, align = Paint.Align.RIGHT)
        val generated = Instant.ofEpochMilli(report.generatedAtMillis).atZone(report.period.zoneId)
        text(canvas, paints, "生成日期  ${dateFormat.format(generated)}", right, ReportTheme.HEADER_GENERATED_Y,
            ReportTheme.HEADER_META_SIZE, align = Paint.Align.RIGHT)
        report.profile?.let { profile ->
            val name = profile.name?.takeIf { it.isNotBlank() } ?: "未填写"
            val age = profile.age?.let { "$it 岁" } ?: "未填写"
            clippedText(canvas, paints, "姓名  $name    年龄  $age", ReportTheme.MARGIN,
                ReportTheme.HEADER_IDENTITY_Y, ReportTheme.CONTENT_WIDTH, ReportTheme.BODY_SIZE)
        }
        line(canvas, paints, ReportTheme.MARGIN, ReportTheme.HEADER_LINE_Y, right, ReportTheme.HEADER_LINE_Y)
        return ReportTheme.HEADER_LINE_Y - ReportTheme.MARGIN
    }

    private fun drawCore(canvas: Canvas, paints: RenderPaints, report: BpReport): Float {
        val values = arrayOf(
            bp(report.average),
            bp(report.morningAverage),
            bp(report.eveningAverage),
            report.average.pulse?.toString() ?: "—",
            "${report.validDays}/${report.period.dayCount}"
        )
        val units = arrayOf("mmHg", "mmHg", "mmHg", "次/分", "天 · 共 ${report.measurementCount} 次")
        var x = ReportTheme.MARGIN
        for (index in CORE_LABELS.indices) {
            val inset = if (index == 0) 0f else ReportTheme.CORE_CELL_INSET
            text(canvas, paints, CORE_LABELS[index], x + inset, ReportTheme.CORE_TOP + ReportTheme.CORE_LABEL_OFFSET,
                ReportTheme.CAPTION_SIZE, ReportTheme.SECONDARY_TEXT)
            text(canvas, paints, values[index], x + inset, ReportTheme.CORE_TOP + ReportTheme.CORE_VALUE_OFFSET,
                if (index == 0) ReportTheme.CORE_SIZE else ReportTheme.SECONDARY_SIZE, bold = true)
            text(canvas, paints, units[index], x + inset, ReportTheme.CORE_TOP + ReportTheme.CORE_UNIT_OFFSET,
                ReportTheme.CAPTION_SIZE, ReportTheme.SECONDARY_TEXT)
            x += ReportTheme.CORE_WIDTHS[index]
            if (index < CORE_LABELS.lastIndex) line(canvas, paints, x, ReportTheme.CORE_TOP, x,
                ReportTheme.CORE_TOP + ReportTheme.CORE_HEIGHT - ReportTheme.CORE_VERTICAL_BOTTOM_INSET)
        }
        line(canvas, paints, ReportTheme.MARGIN, ReportTheme.CORE_TOP + ReportTheme.CORE_HEIGHT,
            right, ReportTheme.CORE_TOP + ReportTheme.CORE_HEIGHT)
        var highRiskCount = 0
        for (day in report.days) {
            for (m in day.morning) if (m.containsHighRiskReading) highRiskCount++
            for (m in day.evening) if (m.containsHighRiskReading) highRiskCount++
            for (m in day.other) if (m.containsHighRiskReading) highRiskCount++
        }
        val riskSummary = if (highRiskCount > 0) " 含高风险读数：$highRiskCount 次。" else ""
        text(canvas, paints, "数据覆盖：有效测量 ${report.validDays}/${report.period.dayCount} 天，共 ${report.measurementCount} 次。$riskSummary",
            ReportTheme.MARGIN, ReportTheme.COVERAGE_Y, ReportTheme.CAPTION_SIZE, ReportTheme.SECONDARY_TEXT)
        if (report.insufficientData) text(canvas, paints, ReportPolicy.INSUFFICIENT_DATA,
            ReportTheme.MARGIN, ReportTheme.INSUFFICIENT_Y, ReportTheme.CAPTION_SIZE, ReportTheme.SECONDARY_TEXT)
        return ReportTheme.COVERAGE_Y - ReportTheme.CORE_TOP
    }

    private fun drawTrend(canvas: Canvas, paints: RenderPaints, report: BpReport, summary: ReportPage.Summary): Float {
        text(canvas, paints, "血压趋势", ReportTheme.MARGIN, ReportTheme.TREND_TITLE_Y,
            ReportTheme.SECTION_SIZE, bold = true)
        drawLegend(canvas, paints, report.template)
        val left = ReportTheme.MARGIN + ReportTheme.PLOT_LEFT_INSET
        val plotRight = right - ReportTheme.PLOT_RIGHT_INSET
        val bottom = ReportTheme.PLOT_TOP + ReportTheme.PLOT_HEIGHT
        text(canvas, paints, "mmHg", left - ReportTheme.PLOT_LEFT_INSET,
            ReportTheme.PLOT_TOP - ReportTheme.AXIS_UNIT_OFFSET, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        for (value in ReportTheme.AXIS_MIN..ReportTheme.AXIS_MAX step ReportTheme.AXIS_STEP) {
            val y = valueY(value)
            line(canvas, paints, left, y, plotRight, y, ReportTheme.GRID)
            text(canvas, paints, value.toString(), left - ReportTheme.AXIS_LABEL_OFFSET,
                y + ReportTheme.AXIS_LABEL_BASELINE_OFFSET, ReportTheme.TINY_SIZE,
                ReportTheme.SECONDARY_TEXT, align = Paint.Align.RIGHT)
        }
        line(canvas, paints, left, bottom, plotRight, bottom, ReportTheme.AXIS)
        for (reference in REFERENCE_LINES) {
            val refY = valueY(reference)
            line(canvas, paints, left, refY, plotRight, refY, ReportTheme.REFERENCE, dashed = true)
            text(canvas, paints, "参考 $reference", plotRight + ReportTheme.REFERENCE_LABEL_OFFSET,
                refY + ReportTheme.AXIS_LABEL_BASELINE_OFFSET,
                ReportTheme.TINY_SIZE, ReportTheme.REFERENCE)
        }
        val slot = (plotRight - left) / report.period.dayCount
        fun pointX(index: Int) = left + (index + 0.5f) * slot
        for (label in summary.dateLabels) {
            val tickX = pointX(label.dayIndex)
            val x = tickX + label.xOffset
            line(canvas, paints, tickX, bottom, tickX, bottom + ReportTheme.AXIS_TICK_LENGTH, ReportTheme.AXIS)
            if (label.vertical) {
                val anchorY = bottom + ReportTheme.X_VERTICAL_LABEL_OFFSET
                canvas.withRotation(ReportTheme.X_LABEL_ROTATION, x, anchorY) {
                    text(this, paints, label.text, x, anchorY, ReportTheme.TINY_SIZE,
                        ReportTheme.SECONDARY_TEXT, align = Paint.Align.RIGHT)
                }
            } else {
                text(canvas, paints, label.text, x, bottom + ReportTheme.X_LABEL_OFFSET,
                    ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT, align = Paint.Align.CENTER)
            }
        }
        var hasPrevSys = false
        var prevSysX = 0f
        var prevSysY = 0f
        var hasPrevDia = false
        var prevDiaX = 0f
        var prevDiaY = 0f
        var hasOverflow = false
        val connectLines = report.validDays > 1

        report.days.forEachIndexed { index, day ->
            val x = pointX(index)
            if (drawRange(canvas, paints, x, day.systolicMin, day.systolicMax, ReportTheme.SYSTOLIC)) hasOverflow = true
            if (drawRange(canvas, paints, x, day.diastolicMin, day.diastolicMax, ReportTheme.DIASTOLIC)) hasOverflow = true
            day.average.systolic?.let { value ->
                val y = valueY(value)
                if (hasPrevSys && connectLines) {
                    line(canvas, paints, prevSysX, prevSysY, x, y, ReportTheme.SYSTOLIC,
                        ReportTheme.CONNECTOR_WIDTH, ReportTheme.CONNECTOR_ALPHA)
                }
                hasPrevSys = true
                prevSysX = x
                prevSysY = y
                marker(canvas, paints, x, y, ReportTheme.SYSTOLIC, true)
                if (overflow(canvas, paints, x, value, ReportTheme.SYSTOLIC)) hasOverflow = true
            }
            day.average.diastolic?.let { value ->
                val y = valueY(value)
                if (hasPrevDia && connectLines) {
                    line(canvas, paints, prevDiaX, prevDiaY, x, y, ReportTheme.DIASTOLIC,
                        ReportTheme.CONNECTOR_WIDTH, ReportTheme.CONNECTOR_ALPHA)
                }
                hasPrevDia = true
                prevDiaX = x
                prevDiaY = y
                marker(canvas, paints, x, y, ReportTheme.DIASTOLIC, false)
                if (overflow(canvas, paints, x, value, ReportTheme.DIASTOLIC)) hasOverflow = true
            }
        }
        if (hasOverflow) {
            text(canvas, paints, "箭头表示超出图示范围，完整读数见明细。", ReportTheme.OVERFLOW_NOTICE_X,
                ReportTheme.OVERFLOW_NOTICE_Y, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        }
        var labelExtent = ReportTheme.X_LABEL_OFFSET
        for (label in summary.dateLabels) {
            val extent = if (label.vertical) {
                ReportTheme.X_VERTICAL_LABEL_OFFSET +
                    paints.measureText(label.text, ReportTheme.TINY_SIZE, false)
            } else {
                ReportTheme.X_LABEL_OFFSET
            }
            if (extent > labelExtent) labelExtent = extent
        }
        return bottom + labelExtent - ReportTheme.TREND_TITLE_Y
    }

    private fun drawLegend(canvas: Canvas, paints: RenderPaints, template: ReportTemplate) {
        val baseline = ReportTheme.LEGEND_BASELINE
        val centerY = baseline - ReportTheme.LEGEND_CENTER_OFFSET
        marker(canvas, paints, ReportTheme.LEGEND_CIRCLE_X, centerY, ReportTheme.SYSTOLIC, true)
        text(canvas, paints, "日均收缩压", ReportTheme.LEGEND_CIRCLE_X + ReportTheme.LEGEND_LABEL_GAP,
            baseline, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        marker(canvas, paints, ReportTheme.LEGEND_DIAMOND_X, centerY, ReportTheme.DIASTOLIC, false)
        text(canvas, paints, "日均舒张压", ReportTheme.LEGEND_DIAMOND_X + ReportTheme.LEGEND_LABEL_GAP,
            baseline, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        line(canvas, paints, ReportTheme.LEGEND_RANGE_X, centerY - ReportTheme.LEGEND_RANGE_HALF_HEIGHT,
            ReportTheme.LEGEND_RANGE_X, centerY + ReportTheme.LEGEND_RANGE_HALF_HEIGHT,
            ReportTheme.AXIS, ReportTheme.RANGE_WIDTH)
        val rangeLabel = if (template == ReportTemplate.HOME_SEVEN_DAY) "早晚均值范围" else "全天范围"
        text(canvas, paints, rangeLabel, ReportTheme.LEGEND_RANGE_X + ReportTheme.LEGEND_LABEL_GAP,
            baseline, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        line(canvas, paints, ReportTheme.LEGEND_REFERENCE_X, centerY,
            ReportTheme.LEGEND_REFERENCE_X + ReportTheme.LEGEND_SAMPLE_LENGTH, centerY,
            ReportTheme.REFERENCE, dashed = true)
        text(canvas, paints, "参考线（诊室标准）",
            ReportTheme.LEGEND_REFERENCE_X + ReportTheme.LEGEND_SAMPLE_LENGTH + ReportTheme.CELL_PADDING,
            baseline, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
    }

    private fun drawRange(canvas: Canvas, paints: RenderPaints, x: Float, minimum: Int?, maximum: Int?, color: Int): Boolean {
        if (minimum == null || maximum == null) return false
        line(canvas, paints, x, valueY(minimum), x, valueY(maximum), color,
            ReportTheme.RANGE_WIDTH, ReportTheme.RANGE_ALPHA)
        var didOverflow = overflow(canvas, paints, x, minimum, color)
        if (minimum != maximum && overflow(canvas, paints, x, maximum, color)) didOverflow = true
        return didOverflow
    }

    private fun marker(canvas: Canvas, paints: RenderPaints, x: Float, y: Float, color: Int, systolic: Boolean) {
        if (systolic) {
            canvas.drawCircle(x, y, ReportTheme.SYSTOLIC_RADIUS, paints.fill(color))
        } else {
            val radius = ReportTheme.DIASTOLIC_RADIUS
            val diamond = paints.path.apply {
                rewind()
                moveTo(x, y - radius)
                lineTo(x + radius, y)
                lineTo(x, y + radius)
                lineTo(x - radius, y)
                close()
            }
            canvas.drawPath(diamond, paints.fill(ReportTheme.WHITE))
            canvas.drawPath(diamond, paints.stroke(color, ReportTheme.DIASTOLIC_STROKE))
        }
    }

    private fun overflow(canvas: Canvas, paints: RenderPaints, x: Float, value: Int, color: Int): Boolean {
        if (value in ReportTheme.AXIS_MIN..ReportTheme.AXIS_MAX) return false
        val y = valueY(value)
        val direction = if (value > ReportTheme.AXIS_MAX) 1 else -1
        val arrow = ReportTheme.OVERFLOW_ARROW
        val path = paints.path.apply {
            rewind()
            moveTo(x, y)
            lineTo(x - arrow, y + direction * arrow * 2)
            lineTo(x + arrow, y + direction * arrow * 2)
            close()
        }
        canvas.drawPath(path, paints.fill(color))
        return true
    }

    private fun drawDistribution(canvas: Canvas, paints: RenderPaints, report: BpReport): Float {
        text(canvas, paints, "分级分布（按日均值）", ReportTheme.MARGIN, ReportTheme.DISTRIBUTION_TITLE_Y,
            ReportTheme.SECTION_SIZE, bold = true)
        val width = ReportTheme.CONTENT_WIDTH / 2 - ReportTheme.HALF_GAP
        val barX = ReportTheme.MARGIN + ReportTheme.DISTRIBUTION_BAR_INSET
        val barWidth = width - ReportTheme.DISTRIBUTION_BAR_INSET - ReportTheme.DISTRIBUTION_COUNT_WIDTH
        BloodPressureCategory.entries.forEachIndexed { index, category ->
            val top = ReportTheme.DISTRIBUTION_ROW_TOP + index * ReportTheme.DISTRIBUTION_ROW_HEIGHT
            text(canvas, paints, CATEGORY_LABELS[index], ReportTheme.MARGIN, top + ReportTheme.CELL_BASELINE_OFFSET,
                ReportTheme.BODY_SIZE)
            val barTop = top + ReportTheme.DISTRIBUTION_BAR_TOP_OFFSET
            rect(canvas, paints, barX, barTop, barWidth, ReportTheme.DISTRIBUTION_BAR_HEIGHT,
                ReportTheme.PROGRESS_BACKGROUND, rounded = true)
            val count = report.categoryDays[category] ?: 0
            if (count > 0 && report.validDays > 0) rect(canvas, paints, barX, barTop,
                barWidth * count / report.validDays, ReportTheme.DISTRIBUTION_BAR_HEIGHT,
                ReportTheme.CATEGORY_COLORS[index], rounded = true)
            text(canvas, paints, "$count 天", ReportTheme.MARGIN + width, top + ReportTheme.CELL_BASELINE_OFFSET,
                ReportTheme.BODY_SIZE, align = Paint.Align.RIGHT)
        }
        text(canvas, paints, "分级复用应用成人诊室标准，按日均值统计。", ReportTheme.MARGIN,
            ReportTheme.DISTRIBUTION_NOTICE_Y, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        text(canvas, paints, ReportPolicy.SCENE_NOTICE, ReportTheme.MARGIN,
            ReportTheme.DISTRIBUTION_NOTICE_Y + ReportTheme.NOTICE_LINE_HEIGHT,
            ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        return ReportTheme.DISTRIBUTION_NOTICE_Y - ReportTheme.DISTRIBUTION_TITLE_Y
    }

    private fun drawMedications(canvas: Canvas, paints: RenderPaints, summary: ReportPage.Summary): Float {
        val x = ReportTheme.MARGIN + ReportTheme.CONTENT_WIDTH / 2 + ReportTheme.HALF_GAP
        val width = right - x
        text(canvas, paints, "服药情况", x, ReportTheme.MEDICATION_TITLE_Y, ReportTheme.SECTION_SIZE, bold = true)
        if (summary.medications.isEmpty()) text(canvas, paints, "未提供药品资料", x,
            ReportTheme.MEDICATION_FIRST_Y, ReportTheme.BODY_SIZE, ReportTheme.SECONDARY_TEXT)
        summary.medications.forEachIndexed { index, medication ->
            val y = ReportTheme.MEDICATION_FIRST_Y + index * ReportTheme.MEDICATION_BLOCK_HEIGHT
            val label = "${medication.name} ${medication.dosage}"
            val times = medication.activeTimes.joinToString("、").ifEmpty { "未设置" }
            clippedText(canvas, paints, label, x, y, ReportTheme.MEDICATION_LABEL_WIDTH,
                ReportTheme.BODY_SIZE, bold = true)
            clippedText(canvas, paints, times, right - ReportTheme.MEDICATION_TIME_WIDTH,
                y, ReportTheme.MEDICATION_TIME_WIDTH, ReportTheme.CAPTION_SIZE,
                ReportTheme.SECONDARY_TEXT, align = Paint.Align.RIGHT)
            clippedText(canvas, paints, "当前${if (medication.enabled) "启用" else "停用"} · 保留打卡 ${medication.intakeCount} 次",
                x, y + ReportTheme.MEDICATION_INFO_OFFSET, width, ReportTheme.BODY_SIZE)
            if (paints.measureText(label, ReportTheme.BODY_SIZE, true) > ReportTheme.MEDICATION_LABEL_WIDTH ||
                paints.measureText(times, ReportTheme.CAPTION_SIZE, false) > ReportTheme.MEDICATION_TIME_WIDTH) {
                text(canvas, paints, "完整药品信息详见补充页", x, y + ReportTheme.MEDICATION_STATUS_OFFSET,
                    ReportTheme.CAPTION_SIZE, ReportTheme.SECONDARY_TEXT)
            }
        }
        if (summary.hiddenMedicationCount > 0) text(canvas, paints,
            "另有 ${summary.hiddenMedicationCount} 种药品见补充明细", x, ReportTheme.MEDICATION_MORE_Y,
            ReportTheme.CAPTION_SIZE, ReportTheme.SECONDARY_TEXT)
        text(canvas, paints, "仅列当前药品及保留的打卡次数；历史计划不足，", x,
            ReportTheme.MEDICATION_NOTICE_Y, ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        text(canvas, paints, "无法统计依从率、漏服或调药。", x,
            ReportTheme.MEDICATION_NOTICE_Y + ReportTheme.NOTICE_LINE_HEIGHT,
            ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        return ReportTheme.MEDICATION_NOTICE_Y - ReportTheme.MEDICATION_TITLE_Y
    }

    private fun drawNotes(canvas: Canvas, paints: RenderPaints, summary: ReportPage.Summary): Float {
        text(canvas, paints, "备注", ReportTheme.MARGIN, ReportTheme.NOTES_TITLE_Y, ReportTheme.SECTION_SIZE, bold = true)
        if (summary.noteLines.isEmpty()) text(canvas, paints, "未提供备注", ReportTheme.MARGIN,
            ReportTheme.NOTES_FIRST_Y, ReportTheme.BODY_SIZE, ReportTheme.SECONDARY_TEXT)
        summary.noteLines.forEachIndexed { index, planned ->
            drawTextLine(canvas, paints, planned, ReportTheme.MARGIN,
                ReportTheme.NOTES_FIRST_Y + index * ReportTheme.NOTES_LINE_HEIGHT)
        }
        if (summary.hiddenNoteCount > 0) text(canvas, paints,
            "另有 ${summary.hiddenNoteCount} 条备注见明细页", ReportTheme.MARGIN,
            ReportTheme.NOTES_FIRST_Y + ReportTheme.SUMMARY_NOTE_LINES * ReportTheme.NOTES_LINE_HEIGHT,
            ReportTheme.CAPTION_SIZE, ReportTheme.SECONDARY_TEXT)
        return ReportTheme.SUMMARY_NOTE_LINES * ReportTheme.NOTES_LINE_HEIGHT
    }

    private fun drawDetailHeader(canvas: Canvas, paints: RenderPaints, report: BpReport, supplement: Boolean): Float {
        text(canvas, paints, "${report.template.title} · ${if (supplement) "补充明细" else "逐日明细"}",
            ReportTheme.MARGIN, ReportTheme.DETAIL_TITLE_Y, ReportTheme.SECTION_SIZE, bold = true)
        val identity = report.profile?.name?.takeIf { it.isNotBlank() }?.let { "$it  " }.orEmpty()
        clippedText(canvas, paints, identity + periodText(report), ReportTheme.DETAIL_METADATA_X,
            ReportTheme.DETAIL_TITLE_Y, right - ReportTheme.DETAIL_METADATA_X,
            ReportTheme.CAPTION_SIZE, align = Paint.Align.RIGHT)
        line(canvas, paints, ReportTheme.MARGIN, ReportTheme.DETAIL_LINE_Y, right, ReportTheme.DETAIL_LINE_Y)
        return ReportTheme.DETAIL_LINE_Y - ReportTheme.MARGIN
    }

    private fun drawDaily(canvas: Canvas, paints: RenderPaints, report: BpReport, detail: ReportPage.DailyDetail): Float {
        drawDetailHeader(canvas, paints, report, false)
        drawTableHeader(canvas, paints)
        detail.rows.forEachIndexed { rowIndex, row ->
            val top = ReportTheme.TABLE_ROW_TOP + rowIndex * ReportTheme.TABLE_ROW_HEIGHT
            if (rowIndex % 2 == 0) rect(canvas, paints, ReportTheme.MARGIN, top,
                ReportTheme.CONTENT_WIDTH, ReportTheme.TABLE_ROW_HEIGHT, ReportTheme.ZEBRA)
            cell(canvas, paints, detailDate.format(row.date).replace("星期", "周"), boundaries[0], top,
                ReportTheme.TABLE_WIDTHS[0])
            drawReadingCells(canvas, paints, row.morning, report, 1, top, row.morningTimeLabel)
            drawReadingCells(canvas, paints, row.evening, report, 4, top, row.eveningTimeLabel)
            cell(canvas, paints, row.noteText, boundaries[7], top, ReportTheme.TABLE_WIDTHS[7])
        }
        line(canvas, paints, ReportTheme.MARGIN,
            ReportTheme.TABLE_ROW_TOP + detail.rows.size * ReportTheme.TABLE_ROW_HEIGHT, right,
            ReportTheme.TABLE_ROW_TOP + detail.rows.size * ReportTheme.TABLE_ROW_HEIGHT)
        val legend = "加粗并带底色：达到或超过诊室参考线（≥${ReportTheme.REFERENCE_SYSTOLIC} 或 ≥${ReportTheme.REFERENCE_DIASTOLIC} mmHg）。—：该时段无记录。"
        text(canvas, paints, legend + if (report.template == ReportTemplate.HOME_SEVEN_DAY) ""
                else "每个时段为当次多组读数的平均值。",
            ReportTheme.MARGIN, ReportTheme.DETAIL_LEGEND_Y,
            ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        val extraHeight = if (report.template == ReportTemplate.HOME_SEVEN_DAY) {
            text(canvas, paints, ReportPolicy.SEVEN_DAY_DETAIL_LEGEND, ReportTheme.MARGIN,
                ReportTheme.DETAIL_LEGEND_Y + ReportTheme.DETAIL_LEGEND_LINE_HEIGHT,
                ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
            ReportTheme.DETAIL_LEGEND_LINE_HEIGHT
        } else 0f
        val hasRisk = detail.rows.any { it.morning?.containsHighRiskReading == true || it.evening?.containsHighRiskReading == true }
        val riskHeight = if (hasRisk) ReportTheme.DETAIL_LEGEND_LINE_HEIGHT else 0f
        if (hasRisk) {
            text(canvas, paints, "* 含高风险读数", ReportTheme.MARGIN,
                ReportTheme.DETAIL_LEGEND_Y + extraHeight + riskHeight,
                ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        }
        return ReportTheme.DETAIL_LEGEND_Y + extraHeight + riskHeight - ReportTheme.DETAIL_TITLE_Y
    }

    private fun drawTableHeader(canvas: Canvas, paints: RenderPaints): Float {
        rect(canvas, paints, ReportTheme.MARGIN, ReportTheme.TABLE_TOP, ReportTheme.CONTENT_WIDTH,
            ReportTheme.TABLE_HEADER_HEIGHT * 2, ReportTheme.TABLE_HEADER)
        val firstBaseline = ReportTheme.TABLE_TOP + ReportTheme.CELL_BASELINE_OFFSET
        val secondBaseline = firstBaseline + ReportTheme.TABLE_HEADER_HEIGHT
        text(canvas, paints, "日期", boundaries[0] + ReportTheme.TABLE_WIDTHS[0] / 2, firstBaseline,
            ReportTheme.BODY_SIZE, bold = true, align = Paint.Align.CENTER)
        text(canvas, paints, "早", (boundaries[1] + boundaries[4]) / 2, firstBaseline,
            ReportTheme.BODY_SIZE, bold = true, align = Paint.Align.CENTER)
        text(canvas, paints, "晚", (boundaries[4] + boundaries[7]) / 2, firstBaseline,
            ReportTheme.BODY_SIZE, bold = true, align = Paint.Align.CENTER)
        text(canvas, paints, "备注", (boundaries[7] + right) / 2, firstBaseline,
            ReportTheme.BODY_SIZE, bold = true, align = Paint.Align.CENTER)
        for (start in READING_COLUMN_STARTS) {
            for (offset in READING_SUB_HEADERS.indices) {
                val index = start + offset
                text(canvas, paints, READING_SUB_HEADERS[offset],
                    boundaries[index] + ReportTheme.TABLE_WIDTHS[index] / 2,
                    secondBaseline, ReportTheme.BODY_SIZE, bold = true, align = Paint.Align.CENTER)
            }
        }
        return ReportTheme.TABLE_HEADER_HEIGHT * 2
    }

    private fun drawReadingCells(
        canvas: Canvas,
        paints: RenderPaints,
        record: ReportMeasurement?,
        report: BpReport,
        start: Int,
        top: Float,
        timeLabel: String?
    ) {
        val high = record != null && (record.systolic >= ReportTheme.REFERENCE_SYSTOLIC ||
            record.diastolic >= ReportTheme.REFERENCE_DIASTOLIC)
        if (high) rect(canvas, paints, boundaries[start], top, ReportTheme.TABLE_WIDTHS[start],
            ReportTheme.TABLE_ROW_HEIGHT, ReportTheme.HIGH_BACKGROUND)
        val reading = record?.let {
            val riskMarker = if (it.containsHighRiskReading) "*" else ""
            "${it.systolic}/${it.diastolic}$riskMarker"
        } ?: "—"
        cell(canvas, paints, reading, boundaries[start], top, ReportTheme.TABLE_WIDTHS[start], bold = high)
        cell(canvas, paints, record?.pulse?.toString() ?: "—", boundaries[start + 1], top,
            ReportTheme.TABLE_WIDTHS[start + 1])
        val time = timeLabel ?: record?.let {
            timeFormat.format(Instant.ofEpochMilli(it.measuredAt).atZone(report.period.zoneId))
        } ?: "—"
        cell(canvas, paints, time, boundaries[start + 2], top, ReportTheme.TABLE_WIDTHS[start + 2])
    }

    private fun drawSupplement(canvas: Canvas, paints: RenderPaints, report: BpReport, supplement: ReportPage.Supplement): Float {
        drawDetailHeader(canvas, paints, report, true)
        supplement.lines.forEachIndexed { index, planned ->
            drawTextLine(canvas, paints, planned, ReportTheme.MARGIN,
                ReportTheme.SUPPLEMENT_TOP + index * ReportTheme.SUPPLEMENT_LINE_HEIGHT)
        }
        return supplement.lines.size * ReportTheme.SUPPLEMENT_LINE_HEIGHT
    }

    private fun drawTextLine(canvas: Canvas, paints: RenderPaints, line: ReportTextLine, x: Float, y: Float) {
        var bodyX = x
        line.prefix?.let { prefix ->
            text(canvas, paints, prefix, x, y, ReportTheme.BODY_SIZE, bold = true)
            bodyX += paints.measureText(prefix, ReportTheme.BODY_SIZE, true)
        }
        text(canvas, paints, line.text, bodyX, y, ReportTheme.BODY_SIZE, bold = line.bold)
    }

    private fun drawFooter(canvas: Canvas, paints: RenderPaints, page: Int, total: Int): Float {
        line(canvas, paints, ReportTheme.MARGIN, ReportTheme.FOOTER_LINE_Y, right, ReportTheme.FOOTER_LINE_Y)
        text(canvas, paints, ReportPolicy.DISCLAIMER, ReportTheme.MARGIN, ReportTheme.FOOTER_BASELINE,
            ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT)
        text(canvas, paints, "$appName  第 $page 页 / 共 $total 页", right, ReportTheme.FOOTER_BASELINE,
            ReportTheme.TINY_SIZE, ReportTheme.SECONDARY_TEXT, align = Paint.Align.RIGHT)
        return ReportTheme.FOOTER_BASELINE - ReportTheme.FOOTER_LINE_Y
    }

    private fun cell(
        canvas: Canvas,
        paints: RenderPaints,
        value: String,
        x: Float,
        top: Float,
        width: Float,
        bold: Boolean = false
    ) {
        canvas.withClip(x + ReportTheme.CELL_PADDING, top, x + width - ReportTheme.CELL_PADDING,
            top + ReportTheme.TABLE_ROW_HEIGHT) {
            text(this, paints, value, x + ReportTheme.CELL_PADDING, top + ReportTheme.CELL_BASELINE_OFFSET,
                ReportTheme.BODY_SIZE, bold = bold)
        }
    }

    private fun clippedText(
        canvas: Canvas,
        paints: RenderPaints,
        value: String,
        x: Float,
        y: Float,
        width: Float,
        size: Float,
        color: Int = ReportTheme.TEXT,
        bold: Boolean = false,
        align: Paint.Align = Paint.Align.LEFT
    ) {
        val paint = paints.text(size, color, bold, align)
        var display = if ('\n' in value || '\r' in value) value.replace('\n', ' ').replace('\r', ' ') else value
        if (paint.measureText(display) > width) {
            val ellipsisWidth = paint.measureText("…")
            val available = (width - ellipsisWidth).coerceAtLeast(0f)
            var end = paint.breakText(display, 0, display.length, true, available, null)
            if (end > 0 && end < display.length && Character.isLowSurrogate(display[end])) {
                end--
            }
            while (end > 0 && paint.measureText(display.substring(0, end) + "…") > width) {
                end = display.offsetByCodePoints(end, -1)
            }
            display = display.substring(0, end) + "…"
        }
        canvas.drawText(display, if (align == Paint.Align.RIGHT) x + width else x, y, paint)
    }

    private fun text(
        canvas: Canvas,
        paints: RenderPaints,
        value: String,
        x: Float,
        y: Float,
        size: Float,
        color: Int = ReportTheme.TEXT,
        bold: Boolean = false,
        align: Paint.Align = Paint.Align.LEFT
    ) {
        canvas.drawText(value, x, y, paints.text(size, color, bold, align))
    }

    private fun line(
        canvas: Canvas,
        paints: RenderPaints,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        color: Int = ReportTheme.SEPARATOR,
        width: Float = ReportTheme.THIN_LINE,
        alpha: Int = ReportTheme.OPAQUE,
        dashed: Boolean = false
    ) {
        canvas.drawLine(x1, y1, x2, y2, paints.stroke(color, width, alpha, dashed))
    }

    private fun rect(
        canvas: Canvas,
        paints: RenderPaints,
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        color: Int,
        rounded: Boolean = false
    ) {
        val fill = paints.fill(color)
        if (rounded) canvas.drawRoundRect(x, y, x + width, y + height,
            ReportTheme.CORNER_RADIUS, ReportTheme.CORNER_RADIUS, fill)
        else canvas.drawRect(x, y, x + width, y + height, fill)
    }

    private fun valueY(value: Int): Float = ReportTheme.PLOT_TOP + ReportTheme.PLOT_HEIGHT *
        (ReportTheme.AXIS_MAX - value.coerceIn(ReportTheme.AXIS_MIN, ReportTheme.AXIS_MAX)) /
        (ReportTheme.AXIS_MAX - ReportTheme.AXIS_MIN)

    private fun bp(average: ReportAverage): String = if (average.systolic == null || average.diastolic == null)
        "—" else "${average.systolic}/${average.diastolic}"

    private fun periodText(report: BpReport) = "${dateFormat.format(report.period.startDate)} 至 " +
        "${dateFormat.format(report.period.endDate)}（${report.period.dayCount} 天）"

    private val right: Float get() = ReportTheme.MARGIN + ReportTheme.CONTENT_WIDTH

    private class RenderPaints(
        private val regular: Typeface,
        private val bold: Typeface
    ) {
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val dashedEffect = DashPathEffect(
            floatArrayOf(ReportTheme.REFERENCE_DASH, ReportTheme.REFERENCE_DASH_GAP),
            0f
        )
        val path = Path()

        fun text(size: Float, color: Int, isBold: Boolean, align: Paint.Align): Paint = textPaint.apply {
            textSize = size
            this.color = color
            typeface = if (isBold) bold else regular
            textAlign = align
        }

        fun measureText(value: String, size: Float, isBold: Boolean): Float =
            text(size, ReportTheme.TEXT, isBold, Paint.Align.LEFT).measureText(value)

        fun fill(color: Int): Paint = fillPaint.apply {
            this.color = color
        }

        fun stroke(
            color: Int,
            width: Float,
            alpha: Int = ReportTheme.OPAQUE,
            dashed: Boolean = false
        ): Paint = strokePaint.apply {
            this.color = color
            this.alpha = alpha
            strokeWidth = width
            pathEffect = if (dashed) dashedEffect else null
        }
    }

    companion object {
        private const val IO_BUFFER_BYTES = 16 * 1024
        private val CORE_LABELS = arrayOf("平均血压", "早间均值", "晚间均值", "平均脉搏", "有效测量")
        private val CATEGORY_LABELS = arrayOf("偏低", "正常", "正常高值", "1 级", "2 级", "3 级")
        private val REFERENCE_LINES = intArrayOf(ReportTheme.REFERENCE_SYSTOLIC, ReportTheme.REFERENCE_DIASTOLIC)
        private val READING_COLUMN_STARTS = intArrayOf(1, 4)
        private val READING_SUB_HEADERS = arrayOf("血压", "脉搏", "时间")
    }
}
