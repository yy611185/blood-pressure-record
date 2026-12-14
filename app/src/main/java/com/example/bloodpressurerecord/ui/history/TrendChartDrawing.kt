package com.example.bloodpressurerecord.ui.history

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.bloodpressurerecord.domain.calculator.TrendSeriesCalculator
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import com.example.bloodpressurerecord.domain.model.TrendYAxis
import com.example.bloodpressurerecord.ui.LocalReducedMotion
import com.example.bloodpressurerecord.ui.common.appMotionColor
import com.example.bloodpressurerecord.ui.theme.LocalBpGradePalette

/**
 * 图表内所有颜色在这里统一取值，绘制函数不再各写各的常量。
 * 收缩压沿用陶土橙（主色），舒张压沿用蓝色（三级容器前景色），脉搏采用独立青绿中性指标色（chartPulse）；
 * 高风险圆环取 scheme.error 适配深浅色。
 */
@Immutable
internal data class TrendChartPalette(
    val systolic: Color,
    val diastolic: Color,
    val pulse: Color,
    val axis: Color,
    val grid: Color,
    val targetDim: Float,
    val nodeBackground: Color,
    val selectionRing: Color,
    val outlier: Color,
    val hint: Color
)

@Composable
internal fun trendChartPalette(): TrendChartPalette {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = LocalReducedMotion.current
    val pulseColor = appMotionColor(
        targetValue = LocalBpGradePalette.current.chartPulse,
        reducedMotion = reducedMotion,
        label = "chartPulseColor",
        duration = 200
    )
    return TrendChartPalette(
        systolic = scheme.primary,
        diastolic = scheme.onTertiaryContainer,
        pulse = pulseColor,
        axis = scheme.onSurfaceVariant,
        grid = scheme.onSurfaceVariant.copy(alpha = 0.16f),
        targetDim = 0.68f,
        nodeBackground = scheme.surface,
        selectionRing = scheme.primary,
        outlier = scheme.error,
        hint = scheme.onSurfaceVariant
    )
}

internal sealed interface ChartThresholdLine {
    val value: Int

    data object SystolicReference : ChartThresholdLine {
        override val value: Int = TrendSeriesCalculator.REFERENCE_SYSTOLIC
    }

    data object DiastolicReference : ChartThresholdLine {
        override val value: Int = TrendSeriesCalculator.REFERENCE_DIASTOLIC
    }

    data class SystolicTarget(override val value: Int) : ChartThresholdLine

    data class DiastolicTarget(override val value: Int) : ChartThresholdLine
}

internal fun DrawScope.drawPulseSeriesLineIndexed(
    index: TrendChartIndex,
    renderIndices: IntArray,
    renderCount: Int,
    scaler: ChartProjection,
    color: Color,
    path: Path
) {
    path.reset()
    val timestamps = index.timestamps
    val pulses = index.pulses
    val segments = index.pulseSegmentIds
    var prevSegment = Int.MIN_VALUE
    for (i in 0 until renderCount) {
        val idx = renderIndices[i]
        val pulse = pulses[idx]
        if (pulse == TrendChartIndex.NO_PULSE) continue
        val x = scaler.xOfTime(timestamps[idx])
        val y = scaler.yOfValue(pulse)
        val seg = segments[idx]
        if (prevSegment == Int.MIN_VALUE || seg != prevSegment) {
            path.moveTo(x, y)
        } else {
            path.lineTo(x, y)
        }
        prevSegment = seg
    }
    drawPath(path, color, style = Stroke(width = SERIES_LINE_WIDTH_DP.dp.toPx(), cap = StrokeCap.Round))
}

internal fun DrawScope.drawSeriesLineIndexed(
    index: TrendChartIndex,
    renderIndices: IntArray,
    renderCount: Int,
    scaler: ChartProjection,
    color: Color,
    systolic: Boolean,
    path: Path
) {
    path.reset()
    if (renderCount < 2) return
    val timestamps = index.timestamps
    val values = if (systolic) index.systolics else index.diastolics
    val segments = index.bpSegmentIds
    var prevSeg = Int.MIN_VALUE
    for (i in 0 until renderCount) {
        val idx = renderIndices[i]
        val x = scaler.xOfTime(timestamps[idx])
        val y = scaler.yOfValue(values[idx])
        val seg = segments[idx]
        if (i == 0 || seg != prevSeg) {
            path.moveTo(x, y)
        } else {
            path.lineTo(x, y)
        }
        prevSeg = seg
    }
    drawPath(
        path,
        color,
        style = Stroke(width = SERIES_LINE_WIDTH_DP.dp.toPx(), cap = StrokeCap.Round)
    )
}

internal fun DrawScope.drawPulseSeriesLine(
    points: List<TrendPoint>,
    segmentIds: Map<String, Int>,
    scaler: ChartProjection,
    color: Color,
    path: Path
) {
    path.reset()
    var previous: TrendPoint? = null
    points.forEach { point ->
        val pulse = point.pulse ?: return@forEach
        val x = scaler.xOfTime(point.timestamp)
        val y = scaler.yOfValue(pulse)
        val earlier = previous
        if (earlier == null || segmentIds[earlier.id] != segmentIds[point.id]) {
            path.moveTo(x, y)
        } else {
            path.lineTo(x, y)
        }
        previous = point
    }
    drawPath(path, color, style = Stroke(width = SERIES_LINE_WIDTH_DP.dp.toPx(), cap = StrokeCap.Round))
}

internal fun buildThresholdLines(
    yAxis: TrendYAxis,
    targetSystolic: Int?,
    targetDiastolic: Int?,
    showSystolic: Boolean,
    showDiastolic: Boolean
): List<ChartThresholdLine> = buildList {
    if (showSystolic && TrendSeriesCalculator.REFERENCE_SYSTOLIC in yAxis.min..yAxis.max) {
        add(ChartThresholdLine.SystolicReference)
    }
    if (showDiastolic && TrendSeriesCalculator.REFERENCE_DIASTOLIC in yAxis.min..yAxis.max) {
        add(ChartThresholdLine.DiastolicReference)
    }
    targetSystolic
        ?.takeIf { showSystolic && it in yAxis.min..yAxis.max }
        ?.let { add(ChartThresholdLine.SystolicTarget(it)) }
    targetDiastolic
        ?.takeIf { showDiastolic && it in yAxis.min..yAxis.max }
        ?.let { add(ChartThresholdLine.DiastolicTarget(it)) }
}

@Composable
internal fun rememberYAxisLabels(
    plotHeight: Float,
    yAxis: TrendYAxis,
    textMeasurer: TextMeasurer,
    color: Color,
    dense: Boolean = false
): List<Pair<Int, TextLayoutResult>> {
    val density = LocalDensity.current
    return remember(plotHeight, yAxis, textMeasurer, color, dense, density) {
        val style = TextStyle(color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        val height = textMeasurer.measure(yAxis.max.toString(), style, softWrap = false).size.height
        TrendChartMath.yAxisTickValues(
            yAxis, plotHeight, height.toFloat(), with(density) { 7.dp.toPx() }, dense
        ).map { it to textMeasurer.measure(it.toString(), style, softWrap = false) }
    }
}

internal fun DrawScope.drawYAxisGrid(
    geometry: ChartGeometry,
    scaler: ChartProjection,
    labels: List<Pair<Int, TextLayoutResult>>,
    palette: TrendChartPalette
) {
    labels.forEach { (value, label) ->
        val y = scaler.yOfValue(value)
        drawLine(
            color = palette.grid,
            start = Offset(geometry.left, y),
            end = Offset(geometry.right, y),
            strokeWidth = 1.dp.toPx()
        )

        drawText(
            textLayoutResult = label,
            topLeft = Offset(
                (geometry.left - 6.dp.toPx() - label.size.width).coerceAtLeast(0f),
                y - label.size.height / 2f
            )
        )
    }
}

/**
 * 横向阈值线：固定的 140/90 长虚线参考线 + 用户个人目标点状虚线。
 * AUD-11 / S11：个人目标具体数值已外置至图表外部图例，画布内仅保留干净参考虚线，避免 10.sp 浮动字压盖折线。
 */
internal data class ChartDashes(val target: PathEffect, val reference: PathEffect, val crosshair: PathEffect)

@Composable
internal fun rememberChartDashes(): ChartDashes {
    val density = LocalDensity.current
    return remember(density) {
        with(density) {
            ChartDashes(
                target = PathEffect.dashPathEffect(floatArrayOf(2.5.dp.toPx(), 3.5.dp.toPx())),
                reference = PathEffect.dashPathEffect(
                    floatArrayOf(THRESHOLD_DASH_DP.dp.toPx(), THRESHOLD_GAP_DP.dp.toPx())
                ),
                crosshair = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))
            )
        }
    }
}

internal fun DrawScope.drawThresholdLines(
    geometry: ChartGeometry,
    scaler: ChartProjection,
    lines: List<ChartThresholdLine>,
    palette: TrendChartPalette,
    dashes: ChartDashes
) {
    lines.forEach { line ->
        val isTarget = line is ChartThresholdLine.SystolicTarget || line is ChartThresholdLine.DiastolicTarget
        val color = when (line) {
            ChartThresholdLine.SystolicReference -> palette.systolic.copy(alpha = REFERENCE_LINE_ALPHA)
            ChartThresholdLine.DiastolicReference -> palette.diastolic.copy(alpha = REFERENCE_LINE_ALPHA)
            is ChartThresholdLine.SystolicTarget -> palette.systolic.copy(alpha = palette.targetDim)
            is ChartThresholdLine.DiastolicTarget -> palette.diastolic.copy(alpha = palette.targetDim)
        }
        val y = scaler.yOfValue(line.value)
        drawLine(
            color = color,
            start = Offset(geometry.left, y),
            end = Offset(geometry.right, y),
            strokeWidth = THRESHOLD_LINE_WIDTH_DP.dp.toPx(),
            pathEffect = if (isTarget) dashes.target else dashes.reference
        )
    }
}

internal fun DrawScope.drawSeriesLine(
    points: List<TrendPoint>,
    segmentIds: Map<String, Int>,
    scaler: ChartProjection,
    color: Color,
    systolic: Boolean,
    path: Path
) {
    path.reset()
    if (points.size < 2) return
    points.forEachIndexed { index, point ->
        val offset = Offset(
            scaler.xOfTime(point.timestamp),
            scaler.yOfValue(if (systolic) point.systolic else point.diastolic)
        )
        if (index == 0 || segmentIds[point.id] != segmentIds[points[index - 1].id]) {
            path.moveTo(offset.x, offset.y)
        } else {
            path.lineTo(offset.x, offset.y)
        }
    }
    drawPath(
        path,
        color,
        style = Stroke(width = SERIES_LINE_WIDTH_DP.dp.toPx(), cap = StrokeCap.Round)
    )
}

internal fun DrawScope.drawTimeAxisLabels(
    ticks: List<TrendTimeTick>,
    layouts: List<TextLayoutResult>,
    scaler: ChartProjection,
    geometry: ChartGeometry,
    palette: TrendChartPalette
) {
    if (ticks.size != layouts.size || ticks.isEmpty()) return
    val centers = ticks.map { scaler.xOfTime(it.timestamp) }
    val visibleIndices = TrendChartMath.nonOverlappingTickIndices(
        centers = centers,
        widths = layouts.map { it.size.width.toFloat() },
        left = geometry.left,
        right = geometry.right,
        minimumGap = 8.dp.toPx()
    )
    visibleIndices.forEach { index ->
        val primaryLayout = layouts[index]
        val centerX = centers[index]
        val labelX = (centerX - primaryLayout.size.width / 2f)
            .coerceIn(
                geometry.left,
                (geometry.right - primaryLayout.size.width).coerceAtLeast(geometry.left)
            )
        drawText(
            textLayoutResult = primaryLayout,
            topLeft = Offset(labelX, geometry.bottom + 8.dp.toPx())
        )
    }
    if (visibleIndices.isEmpty()) return
    drawLine(
        color = palette.grid,
        start = Offset(geometry.left, geometry.bottom),
        end = Offset(geometry.right, geometry.bottom),
        strokeWidth = 1.dp.toPx()
    )
}

internal fun DrawScope.drawPointNode(
    x: Float,
    y: Float,
    color: Color,
    backgroundColor: Color,
    ringColor: Color,
    selected: Boolean,
    highRisk: Boolean = false,
    highRiskColor: Color = ringColor
) {
    if (!selected) {
        if (highRisk) {
            drawCircle(color = backgroundColor, radius = 3.dp.toPx(), center = Offset(x, y))
            drawCircle(
                color = highRiskColor,
                radius = 3.dp.toPx(),
                center = Offset(x, y),
                style = Stroke(width = 1.dp.toPx())
            )
        }
        drawCircle(color = color, radius = 1.dp.toPx(), center = Offset(x, y))
        return
    }
    drawCircle(color = ringColor.copy(alpha = 0.18f), radius = 7.dp.toPx(), center = Offset(x, y))
    drawCircle(color = backgroundColor, radius = 4.4.dp.toPx(), center = Offset(x, y))
    drawCircle(color = color, radius = 3.dp.toPx(), center = Offset(x, y))
    drawCircle(
        color = ringColor,
        radius = 4.4.dp.toPx(),
        center = Offset(x, y),
        style = Stroke(width = 1.2.dp.toPx())
    )
}

internal fun valueColor(
    value: Int,
    normalColor: Color,
    outlierColor: Color,
    validRange: IntRange
): Color = if (value in validRange) normalColor else outlierColor

private const val SERIES_LINE_WIDTH_DP = 1.7f
private const val THRESHOLD_LINE_WIDTH_DP = 1.2f
private const val THRESHOLD_DASH_DP = 6f
private const val THRESHOLD_GAP_DP = 5f
private const val REFERENCE_LINE_ALPHA = 0.42f

internal class CrosshairLabelCache {
    private var lastKey: String? = null
    private var lastColor: Color = Color.Unspecified
    private var lastDensity: Float = -1f
    private var lastFontScale: Float = -1f
    private var sysText: String? = null
    private var sysLayout: TextLayoutResult? = null
    private var diaText: String? = null
    private var diaLayout: TextLayoutResult? = null
    private var pulseText: String? = null
    private var pulseLayout: TextLayoutResult? = null
    private var missingLayout: TextLayoutResult? = null
    private var missingColor: Color = Color.Unspecified
    val occupied = ArrayList<Rect>(3)

    fun invalidateIfMetricsChanged(density: Float, fontScale: Float) {
        if (lastDensity != density || lastFontScale != fontScale) {
            lastDensity = density
            lastFontScale = fontScale
            sysText = null
            sysLayout = null
            diaText = null
            diaLayout = null
            pulseText = null
            pulseLayout = null
            missingLayout = null
            lastKey = null
        }
    }

    fun measureSlot(
        slot: Int,
        text: String,
        color: Color,
        textMeasurer: TextMeasurer
    ): TextLayoutResult {
        when (slot) {
            0 -> {
                if (sysText == text && lastColor == color && sysLayout != null) return sysLayout!!
                val res = textMeasurer.measure(
                    text,
                    TextStyle(color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    softWrap = false
                )
                sysText = text
                lastColor = color
                sysLayout = res
                return res
            }
            1 -> {
                if (diaText == text && diaLayout != null && diaLayout!!.layoutInput.style.color == color) {
                    return diaLayout!!
                }
                val res = textMeasurer.measure(
                    text,
                    TextStyle(color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    softWrap = false
                )
                diaText = text
                diaLayout = res
                return res
            }
            else -> {
                if (pulseText == text && pulseLayout != null && pulseLayout!!.layoutInput.style.color == color) {
                    return pulseLayout!!
                }
                val res = textMeasurer.measure(
                    text,
                    TextStyle(color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    softWrap = false
                )
                pulseText = text
                pulseLayout = res
                return res
            }
        }
    }

    fun measureMissing(color: Color, textMeasurer: TextMeasurer): TextLayoutResult {
        if (missingLayout != null && missingColor == color) return missingLayout!!
        val res = textMeasurer.measure(
            "脉搏 —",
            TextStyle(color = color, fontSize = 12.sp),
            softWrap = false
        )
        missingColor = color
        missingLayout = res
        return res
    }
}

internal fun DrawScope.drawCrosshair(
    point: TrendPoint,
    scaler: ChartProjection,
    palette: TrendChartPalette,
    textMeasurer: TextMeasurer,
    showSystolic: Boolean,
    showDiastolic: Boolean,
    crosshairDash: PathEffect,
    pulseMode: Boolean = false,
    cache: CrosshairLabelCache? = null
) {
    val geometry = scaler.geometry
    val x = scaler.xOfTime(point.timestamp)
    val ringColor = if (pulseMode) palette.pulse else palette.selectionRing
    drawLine(
        ringColor.copy(alpha = 0.6f),
        Offset(x, geometry.top),
        Offset(x, geometry.bottom),
        strokeWidth = 1.dp.toPx()
    )
    val rangeMean = if (point.aggregation != TrendAggregation.RAW) "均" else ""
    cache?.invalidateIfMetricsChanged(density, fontScale)
    val occupied = cache?.occupied?.also { it.clear() } ?: ArrayList(3)
    fun valueLine(slot: Int, value: Int, label: String, color: Color, atRight: Boolean) {
        val y = scaler.yOfValue(value)
        drawLine(
            color.copy(alpha = 0.7f),
            Offset(geometry.left, y),
            Offset(geometry.right, y),
            strokeWidth = 1.dp.toPx(),
            pathEffect = crosshairDash
        )
        val text = "$label$rangeMean $value"
        val layout = cache?.measureSlot(slot, text, color, textMeasurer) ?: textMeasurer.measure(
            text,
            TextStyle(color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
            softWrap = false
        )
        val left = geometry.left + 4.dp.toPx()
        val right = (geometry.right - layout.size.width - 4.dp.toPx()).coerceAtLeast(left)
        val labelY = (y - layout.size.height - 3.dp.toPx()).coerceIn(
            geometry.top,
            (geometry.bottom - layout.size.height).coerceAtLeast(geometry.top)
        )
        val pad = 2.dp.toPx()
        val bottom = (geometry.bottom - layout.size.height).coerceAtLeast(geometry.top)
        val below = (y + 3.dp.toPx()).coerceIn(geometry.top, bottom)
        val primary = if (atRight) right else left
        val opposite = if (atRight) left else right
        val w = layout.size.width.toFloat()
        val h = layout.size.height.toFloat()

        var posX = Float.NaN
        var posY = Float.NaN
        for (attempt in 0 until 4) {
            val cx = if (attempt == 0 || attempt == 2) primary else opposite
            val cy = if (attempt < 2) labelY else below
            val candLeft = cx - pad
            val candRight = cx + w + pad
            val candBottom = cy + h
            var overlaps = false
            for (j in 0 until occupied.size) {
                val r = occupied[j]
                if (candLeft < r.right && candRight > r.left && cy < r.bottom && candBottom > r.top) {
                    overlaps = true
                    break
                }
            }
            if (!overlaps) {
                occupied.add(Rect(candLeft, cy, candRight, candBottom))
                posX = cx
                posY = cy
                break
            }
        }
        if (posX.isNaN()) return
        drawRect(
            palette.nodeBackground.copy(alpha = 0.94f),
            topLeft = Offset(posX - pad, posY),
            size = androidx.compose.ui.geometry.Size(w + 4.dp.toPx(), h)
        )
        drawText(layout, topLeft = Offset(posX, posY))
    }
    if (showSystolic) valueLine(0, point.systolic, "收", palette.systolic, atRight = false)
    if (showDiastolic) valueLine(1, point.diastolic, "舒", palette.diastolic, atRight = true)
    if (pulseMode) {
        point.pulse?.let { valueLine(2, it, "脉搏", palette.pulse, atRight = true) } ?: run {
            val missing = cache?.measureMissing(palette.axis, textMeasurer) ?: textMeasurer.measure(
                "脉搏 —",
                TextStyle(color = palette.axis, fontSize = 12.sp),
                softWrap = false
            )
            drawText(missing, topLeft = Offset(geometry.right - missing.size.width - 4.dp.toPx(), geometry.top))
        }
    }
}
