package com.example.bloodpressurerecord.ui.history

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.bloodpressurerecord.domain.calculator.TrendSeriesCalculator
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.domain.model.TrendSeries
import com.example.bloodpressurerecord.domain.model.TrendYAxis
import com.example.bloodpressurerecord.domain.model.displayLabel
import com.example.bloodpressurerecord.ui.LocalReducedMotion
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope

/**
 * 趋势图的复位入口。
 *
 * 「双击图表」和操作区里的「恢复」按钮共用同一个复位信号：两条路径各写一套
 * 重置逻辑迟早会漏掉某项状态（缩放、平移、视窗、Inspect、选中高亮），
 * 因此这里只保留一个版本计数，由图表内部统一消费。
 */
class TrendChartController(
    initialViewport: Pair<Long, Long>? = null,
    onViewportChanged: (Long, Long) -> Unit = { _, _ -> }
) {
    private data class ScopeBinding(
        val owner: Any,
        val scope: CoroutineScope,
        val reducedMotion: Boolean
    )

    private var range: TrendRange? = null
    private var appliedSeries: TrendSeries? = null
    private var pendingViewport = initialViewport
    private var initialized = false
    private var latestMeasuredAt: Long? = null
    private val sharedViewport = TrendTimeViewportState(onViewportChanged)
    private val scopeBindings = ArrayList<ScopeBinding>(3)

    private val activeUiScope: CoroutineScope?
        get() = scopeBindings.firstOrNull()?.scope

    private val activeReducedMotion: Boolean
        get() = scopeBindings.firstOrNull()?.reducedMotion ?: false

    internal fun attachUiScope(owner: Any, scope: CoroutineScope, reduced: Boolean) {
        val index = scopeBindings.indexOfFirst { it.owner === owner }
        val binding = ScopeBinding(owner, scope, reduced)
        if (index >= 0) {
            scopeBindings[index] = binding
        } else {
            scopeBindings.add(binding)
        }
        if (activeReducedMotion) sharedViewport.finishAnimation()
    }

    internal fun detachUiScope(owner: Any) {
        val wasActive = scopeBindings.firstOrNull()?.owner === owner
        scopeBindings.removeAll { it.owner === owner }
        if (wasActive) sharedViewport.finishAnimation()
    }

    @Suppress("UNUSED_PARAMETER")
    internal fun viewportFor(requestedRange: TrendRange): TrendTimeViewportState = sharedViewport

    /** 两个面板、布局重建和数据刷新共用一次绝对时间窗口更新路径；相同 series 重复挂载不打断在途视窗动画。 */
    internal fun updateSeries(series: TrendSeries) {
        if (initialized && appliedSeries == series) return
        sharedViewport.cancelAnimation()
        val defaults = TrendChartMath.defaultViewport(
            series.points, series.range, series.rangeStart, series.rangeEnd
        )
        latestMeasuredAt = series.lastMeasuredAt ?: series.points.maxOfOrNull { it.timestamp }
        if (!initialized || (range != null && range != series.range)) {
            sharedViewport.reset(
                series.rangeStart, series.rangeEnd, defaults.first, defaults.second,
                restoredViewport = pendingViewport
            )
            pendingViewport = null
            initialized = true
        } else {
            sharedViewport.updateDomain(
                series.rangeStart, series.rangeEnd, defaults.first, defaults.second
            )
        }
        range = series.range
        appliedSeries = series
    }

    internal var resetToken by mutableIntStateOf(0)
        private set

    fun reset() {
        if (initialized) {
            sharedViewport.animateWindowTo(
                sharedViewport.defaultStartRatio,
                sharedViewport.defaultEndRatio,
                activeUiScope,
                activeReducedMotion
            )
        }
        resetToken++
    }

    fun moveToLatest() {
        if (initialized) {
            latestMeasuredAt?.let { ts ->
                val (s, e) = sharedViewport.targetRangeForLatest(ts)
                sharedViewport.animateWindowTo(s, e, activeUiScope, activeReducedMotion)
            }
        }
    }

    fun ensureVisible(timestamp: Long) {
        if (!initialized) return
        sharedViewport.cancelAnimation()
        if (timestamp !in sharedViewport.startMillis()..sharedViewport.endMillis()) {
            sharedViewport.targetRangeForCenterOn(timestamp)?.let { (s, e) ->
                sharedViewport.animateWindowTo(s, e, activeUiScope, activeReducedMotion)
            }
        }
    }

    fun clearSavedViewport() {
        sharedViewport.cancelAnimation()
        pendingViewport = null
        appliedSeries = null
        initialized = false
    }
}

/**
 * 将控制器绑定到页面级协程作用域（优先于子图面板），
 * 确保全屏开闭或脉搏副图收起不会取消血压主图的在途动画或清空共享作用域。
 */
@Composable
internal fun BindTrendChartController(controller: TrendChartController?) {
    if (controller == null) return
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val owner = remember { Any() }
    SideEffect { controller.attachUiScope(owner, scope, reducedMotion) }
    DisposableEffect(controller, owner, scope) {
        onDispose { controller.detachUiScope(owner) }
    }
}

/**
 * Draw-phase mutable cache for a chart panel. Holds reusable scratch buffers,
 * hysteresis Y-axis, cached Y/X axis TextLayoutResults, and crosshair cache so
 * 120Hz pan/zoom executes purely in DrawScope with 0 Compose recompositions.
 */
internal class ChartDrawPhaseCache(initialYAxis: TrendYAxis) {
    var currentYAxis: TrendYAxis = initialYAxis
    val samples = ChartSamples()
    val visibleRange = IntArray(2)
    val strictRange = IntArray(2)
    val bounds = IntArray(2)
    val crosshairCache = CrosshairLabelCache()

    // Cached Y-axis labels
    private var cachedYAxis: TrendYAxis? = null
    private var cachedPlotHeight: Float = -1f
    private var cachedYColor: Color = Color.Unspecified
    private var cachedDense: Boolean = false
    private var cachedYDensity: Float = -1f
    private var cachedYFontScale: Float = -1f
    private var cachedYLabels: List<Pair<Int, TextLayoutResult>> = emptyList()

    // Cached threshold lines
    private var cachedThreshAxis: TrendYAxis? = null
    private var cachedTargetSys: Int? = null
    private var cachedTargetDia: Int? = null
    private var cachedShowSys: Boolean = true
    private var cachedShowDia: Boolean = true
    private var cachedThresholds: List<ChartThresholdLine> = emptyList()

    // Cached X-axis ticks + TextLayoutResult pool (keyed by formatted label text)
    private var cachedTickStart: Long = Long.MIN_VALUE
    private var cachedTickEnd: Long = Long.MIN_VALUE
    private var cachedMaxTicks: Int = -1
    private var cachedZoneId: ZoneId? = null
    private var cachedShowTimeLabels: Boolean = false
    private var cachedAggregation: TrendAggregation? = null
    private var cachedTickColor: Color = Color.Unspecified
    private var cachedTickDensity: Float = -1f
    private var cachedTickFontScale: Float = -1f
    private var cachedTicks: List<TrendTimeTick> = emptyList()
    private var cachedTickLayouts: List<TextLayoutResult> = emptyList()
    private val tickTextLayoutPool = HashMap<String, TextLayoutResult>(32)

    fun resetAxis(axis: TrendYAxis) {
        currentYAxis = axis
        cachedYAxis = null
        cachedThreshAxis = null
    }

    fun getYAxisLabels(
        plotHeight: Float,
        yAxis: TrendYAxis,
        textMeasurer: TextMeasurer,
        color: Color,
        dense: Boolean,
        density: Float,
        fontScale: Float,
        minGapPx: Float
    ): List<Pair<Int, TextLayoutResult>> {
        if (cachedYAxis == yAxis &&
            cachedPlotHeight == plotHeight &&
            cachedYColor == color &&
            cachedDense == dense &&
            cachedYDensity == density &&
            cachedYFontScale == fontScale
        ) {
            return cachedYLabels
        }
        val style = TextStyle(color = color, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        val height = textMeasurer.measure(yAxis.max.toString(), style, softWrap = false).size.height
        val labels = TrendChartMath.yAxisTickValues(
            yAxis, plotHeight, height.toFloat(), minGapPx, dense
        ).map { it to textMeasurer.measure(it.toString(), style, softWrap = false) }
        cachedYAxis = yAxis
        cachedPlotHeight = plotHeight
        cachedYColor = color
        cachedDense = dense
        cachedYDensity = density
        cachedYFontScale = fontScale
        cachedYLabels = labels
        return labels
    }

    fun getThresholdLines(
        yAxis: TrendYAxis,
        targetSystolic: Int?,
        targetDiastolic: Int?,
        showSystolic: Boolean,
        showDiastolic: Boolean
    ): List<ChartThresholdLine> {
        if (cachedThreshAxis == yAxis &&
            cachedTargetSys == targetSystolic &&
            cachedTargetDia == targetDiastolic &&
            cachedShowSys == showSystolic &&
            cachedShowDia == showDiastolic
        ) {
            return cachedThresholds
        }
        val lines = buildThresholdLines(yAxis, targetSystolic, targetDiastolic, showSystolic, showDiastolic)
        cachedThreshAxis = yAxis
        cachedTargetSys = targetSystolic
        cachedTargetDia = targetDiastolic
        cachedShowSys = showSystolic
        cachedShowDia = showDiastolic
        cachedThresholds = lines
        return lines
    }

    fun getTimeAxis(
        startMillis: Long,
        endMillis: Long,
        maxTicks: Int,
        zoneId: ZoneId,
        showTimeLabels: Boolean,
        aggregation: TrendAggregation,
        axisColor: Color,
        density: Float,
        fontScale: Float,
        textMeasurer: TextMeasurer
    ): Pair<List<TrendTimeTick>, List<TextLayoutResult>> {
        if (cachedTickColor != axisColor || cachedTickDensity != density || cachedTickFontScale != fontScale) {
            tickTextLayoutPool.clear()
            cachedTickColor = axisColor
            cachedTickDensity = density
            cachedTickFontScale = fontScale
            cachedTickStart = Long.MIN_VALUE
        }
        if (cachedTickStart == startMillis &&
            cachedTickEnd == endMillis &&
            cachedMaxTicks == maxTicks &&
            cachedZoneId == zoneId &&
            cachedShowTimeLabels == showTimeLabels &&
            cachedAggregation == aggregation
        ) {
            return cachedTicks to cachedTickLayouts
        }
        val ticks = TrendChartMath.timeTicks(
            startMillis = startMillis,
            endMillis = endMillis,
            zoneId = zoneId,
            maxTicks = maxTicks,
            showTimeLabels = showTimeLabels,
            aggregation = aggregation
        )
        if (tickTextLayoutPool.size > 96) tickTextLayoutPool.clear()
        val style = TextStyle(color = axisColor, fontSize = 12.sp, lineHeight = 16.sp)
        val layouts = ArrayList<TextLayoutResult>(ticks.size)
        for (i in ticks.indices) {
            val t = ticks[i]
            val key = if (t.secondary != null) "${t.primary}\n${t.secondary}" else t.primary
            val existing = tickTextLayoutPool[key]
            val measured = existing ?: textMeasurer.measure(
                text = key,
                style = style,
                softWrap = false
            ).also { tickTextLayoutPool[key] = it }
            layouts.add(measured)
        }
        cachedTickStart = startMillis
        cachedTickEnd = endMillis
        cachedMaxTicks = maxTicks
        cachedZoneId = zoneId
        cachedShowTimeLabels = showTimeLabels
        cachedAggregation = aggregation
        cachedTicks = ticks
        cachedTickLayouts = layouts
        return ticks to layouts
    }
}

@Composable
fun SessionTimeSeriesDualLineChart(
    series: TrendSeries,
    selectedPoint: TrendPoint?,
    onPointSelected: (TrendPoint?) -> Unit,
    modifier: Modifier = Modifier,
    controller: TrendChartController? = null,
    targetSystolic: Int? = null,
    targetDiastolic: Int? = null,
    showSystolic: Boolean = true,
    showDiastolic: Boolean = true,
    emptyTitle: String = "暂无趋势数据",
    chartHeight: androidx.compose.ui.unit.Dp = 252.dp,
    showHint: Boolean = true,
    showTimeLabels: Boolean = false,
    denseYAxis: Boolean = false,
    precomputedIndex: TrendChartIndex? = null
) {
    val chartIndex = precomputedIndex ?: remember(series.points) {
        TrendChartIndex.build(series.points)
    }
    if (chartIndex.size == 0) {
        TrendEmptyState(title = emptyTitle, modifier = modifier)
        return
    }

    val density = LocalDensity.current
    val palette = trendChartPalette()
    BindTrendChartController(controller)
    val zoneId = series.zoneId
    val textMeasurer = rememberTextMeasurer()
    val viewport = controller?.viewportFor(series.range)
        ?: remember(series.range) { TrendTimeViewportState() }
    val gestureConfig = rememberChartGestureConfig()
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val sysPath = remember { Path() }
    val diaPath = remember { Path() }
    val haptics = LocalHapticFeedback.current

    val domainStart = series.rangeStart
    val domainEnd = series.rangeEnd
    val domainSpanMillis = (domainEnd - domainStart).coerceAtLeast(1L)

    val drawCache = remember(series.range, series.aggregation) {
        ChartDrawPhaseCache(series.yAxis)
    }

    var localInitialized by remember(series.range) { mutableStateOf(false) }

    LaunchedEffect(controller, series) {
        if (controller != null) {
            controller.updateSeries(series)
        } else {
            val defaults = TrendChartMath.defaultViewport(chartIndex.points, series.range, domainStart, domainEnd)
            if (!localInitialized) {
                viewport.reset(domainStart, domainEnd, defaults.first, defaults.second)
                localInitialized = true
            } else {
                viewport.updateDomain(domainStart, domainEnd, defaults.first, defaults.second)
            }
        }
    }

    val latestSelectedPoint by rememberUpdatedState(selectedPoint)
    val selectedIndex = remember(chartIndex, selectedPoint?.id) {
        chartIndex.indexOfId(selectedPoint?.id)
    }
    val maxDrawPoints = remember(canvasSize.width) {
        (canvasSize.width / 2).coerceIn(MIN_DRAW_POINTS, MAX_DRAW_POINTS)
    }
    val maxTicks = remember(canvasSize.width, density) {
        val plotWidthPx = if (canvasSize.width > 0) {
            (canvasSize.width - 52f * density.density).coerceAtLeast(40f)
        } else {
            0f
        }
        TrendChartMath.maxTickCount((plotWidthPx / (density.density * density.fontScale)).roundToInt())
    }
    val axisLabelStyle = remember(palette.axis) {
        TextStyle(color = palette.axis, fontSize = 12.sp, lineHeight = 16.sp)
    }
    val axisBottomPadding = remember(axisLabelStyle, density) {
        with(density) {
            textMeasurer.measure("00:00\n00-00", axisLabelStyle, softWrap = false).size.height +
                16.dp.toPx()
        }
    }
    val unitLabelStyle = MaterialTheme.typography.labelSmall
    val yTickMeasureStyle = remember(palette.axis) {
        TextStyle(color = palette.axis, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
    val (axisLeftPadding, idealTopPadding) = remember(series.yAxis.max, unitLabelStyle, yTickMeasureStyle, density) {
        with(density) {
            val unitSize = textMeasurer.measure("mmHg", unitLabelStyle, softWrap = false).size
            val tickSample = textMeasurer.measure(maxOf(series.yAxis.max, 200).toString(), yTickMeasureStyle, softWrap = false).size
            val leftPx = maxOf(38.dp.toPx(), tickSample.width + 10.dp.toPx())
            val topPx = maxOf(20.dp.toPx(), 2.dp.toPx() + unitSize.height + 4.dp.toPx() + tickSample.height / 2f)
            leftPx to topPx
        }
    }
    val axisTopPadding = remember(canvasSize.height, axisBottomPadding, idealTopPadding, density) {
        if (canvasSize.height <= 0) {
            idealTopPadding
        } else {
            val maxAllowedTop = (canvasSize.height - axisBottomPadding - with(density) { 48.dp.toPx() })
                .coerceAtLeast(with(density) { 20.dp.toPx() })
            idealTopPadding.coerceAtMost(maxAllowedTop)
        }
    }
    val unitStartPadding = remember(axisTopPadding, idealTopPadding, axisLeftPadding, density) {
        if (axisTopPadding + 0.5f < idealTopPadding) {
            with(density) { axisLeftPadding.toDp() } + 4.dp
        } else {
            4.dp
        }
    }
    val chartDescription = remember(series, showSystolic, showDiastolic) {
        buildChartDescription(series, showSystolic, showDiastolic)
    }

    val geometry = remember(canvasSize, density, axisBottomPadding, axisLeftPadding, axisTopPadding) {
        ChartGeometry.create(
            size = canvasSize,
            density = density.density,
            bottomPadding = axisBottomPadding,
            leftPadding = axisLeftPadding,
            topPadding = axisTopPadding
        )
    }
    val nodeTouchRadiusPx = remember(density) {
        with(density) { NODE_TOUCH_RADIUS.dp.toPx() }
    }
    val minSpanRatio = remember(series.range, domainSpanMillis, geometry.plotWidth) {
        TrendChartMath.minSpanRatio(series.range, domainSpanMillis, geometry.plotWidth)
    }

    val dashes = rememberChartDashes()
    val latestGeometry by rememberUpdatedState(geometry)
    val latestMinSpanRatio by rememberUpdatedState(minSpanRatio)

    Column(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(chartHeight)
                .background(palette.nodeBackground, RoundedCornerShape(18.dp))
                .onSizeChanged { canvasSize = it }
                .semantics { contentDescription = chartDescription }
                .trendChartPointerInput(
                    chartIndex = chartIndex,
                    range = series.range,
                    domainStart = domainStart,
                    domainEnd = domainEnd,
                    viewport = viewport,
                    densityScale = density.density,
                    chartGeometry = { latestGeometry },
                    yAxis = { drawCache.currentYAxis },
                    selectedPoint = { latestSelectedPoint },
                    onPointSelected = onPointSelected,
                    controller = controller,
                    gestureConfig = gestureConfig,
                    haptics = haptics,
                    showSystolic = showSystolic,
                    showDiastolic = showDiastolic,
                    pulseMode = false,
                    nodeTouchRadiusPx = nodeTouchRadiusPx,
                    minSpanRatio = { latestMinSpanRatio }
                )
        ) {
            // Viewport state (startRatio/endRatio/revision) is read EXCLUSIVELY inside DrawScope ->
            // 0 Compose recompositions during 120Hz pan, zoom, and viewport animations!
            Canvas(modifier = Modifier.fillMaxSize()) {
                val viewportStart = viewport.startMillis()
                val viewportEnd = viewport.endMillis()
                val hasVisible = chartIndex.visibleRangeExpanded(viewportStart, viewportEnd, drawCache.visibleRange)
                val visStart = if (hasVisible) drawCache.visibleRange[0] else 0
                val visEnd = if (hasVisible) drawCache.visibleRange[1] else 0

                if (hasVisible && chartIndex.queryBpBounds(visStart, visEnd, drawCache.bounds)) {
                    drawCache.currentYAxis = TrendChartMath.stableYAxisFromBounds(
                        previous = drawCache.currentYAxis,
                        pointsMin = drawCache.bounds[0],
                        pointsMax = drawCache.bounds[1],
                        targetSystolic = targetSystolic,
                        targetDiastolic = targetDiastolic
                    )
                }
                val activeYAxis = drawCache.currentYAxis

                val currentGeometry = ChartGeometry.create(
                    size = IntSize(size.width.roundToInt(), size.height.roundToInt()),
                    density = this.density,
                    bottomPadding = axisBottomPadding,
                    leftPadding = axisLeftPadding,
                    topPadding = axisTopPadding
                )
                val scaler = ChartProjection(
                    geometry = currentGeometry,
                    domainStart = domainStart,
                    domainEnd = domainEnd,
                    startRatio = viewport.startRatio,
                    endRatio = viewport.endRatio,
                    yAxis = activeYAxis
                )
                val yAxisLabels = drawCache.getYAxisLabels(
                    plotHeight = currentGeometry.plotHeight,
                    yAxis = activeYAxis,
                    textMeasurer = textMeasurer,
                    color = palette.axis,
                    dense = denseYAxis,
                    density = this.density,
                    fontScale = this.fontScale,
                    minGapPx = 7.dp.toPx()
                )
                drawYAxisGrid(currentGeometry, scaler, yAxisLabels, palette)

                val thresholdLines = drawCache.getThresholdLines(
                    yAxis = activeYAxis,
                    targetSystolic = targetSystolic,
                    targetDiastolic = targetDiastolic,
                    showSystolic = showSystolic,
                    showDiastolic = showDiastolic
                )

                val renderCount = if (hasVisible) {
                    drawCache.samples.update(chartIndex, visStart, visEnd, maxDrawPoints, selectedIndex, forPulse = false)
                } else 0
                val renderIndices = drawCache.samples.indices

                clipRect(
                    left = currentGeometry.left,
                    top = currentGeometry.top,
                    right = currentGeometry.right,
                    bottom = currentGeometry.bottom
                ) {
                    drawThresholdLines(
                        geometry = currentGeometry,
                        scaler = scaler,
                        lines = thresholdLines,
                        palette = palette,
                        dashes = dashes
                    )

                    if (showSystolic) {
                        drawSeriesLineIndexed(chartIndex, renderIndices, renderCount, scaler, palette.systolic, systolic = true, path = sysPath)
                    }
                    if (showDiastolic) {
                        drawSeriesLineIndexed(chartIndex, renderIndices, renderCount, scaler, palette.diastolic, systolic = false, path = diaPath)
                    }

                    val selectedVisible = selectedPoint?.takeIf { point ->
                        point.timestamp in viewportStart..viewportEnd
                    }
                    selectedVisible?.let { point ->
                        drawCrosshair(
                            point = point,
                            scaler = scaler,
                            palette = palette,
                            textMeasurer = textMeasurer,
                            showSystolic = showSystolic,
                            showDiastolic = showDiastolic,
                            crosshairDash = dashes.crosshair,
                            cache = drawCache.crosshairCache
                        )
                    }

                    // Strict viewport count via O(log N) bounds (0 list allocations).
                    val strictCount = if (chartIndex.strictViewportRange(viewportStart, viewportEnd, drawCache.strictRange)) {
                        drawCache.strictRange[1] - drawCache.strictRange[0]
                    } else 0
                    val nodeSpacing = currentGeometry.plotWidth / strictCount.coerceAtLeast(1)
                    val minNodeSpacingPx = MIN_NODE_SPACING_DP.dp.toPx()
                    val showAllNodes = strictCount <= MAX_NODE_POINTS && nodeSpacing >= minNodeSpacingPx
                    val minTimeSpacingMillis = ((viewportEnd - viewportStart) *
                        minNodeSpacingPx / currentGeometry.plotWidth).toLong()

                    val timestamps = chartIndex.timestamps
                    val systolics = chartIndex.systolics
                    val diastolics = chartIndex.diastolics
                    val highRisks = chartIndex.highRiskFlags
                    var prevNodeTs = Long.MIN_VALUE
                    for (i in 0 until renderCount) {
                        val idx = renderIndices[i]
                        if (idx == selectedIndex) continue
                        val ts = timestamps[idx]
                        if (ts < viewportStart || ts > viewportEnd) continue
                        val isHighRisk = highRisks[idx]
                        if (!isHighRisk && !(showAllNodes && (prevNodeTs == Long.MIN_VALUE || ts - prevNodeTs >= minTimeSpacingMillis))) {
                            continue
                        }
                        prevNodeTs = ts
                        val x = scaler.xOfTime(ts)
                        if (showSystolic) {
                            val sys = systolics[idx]
                            drawPointNode(
                                x = x,
                                y = scaler.yOfValue(sys),
                                color = valueColor(
                                    sys,
                                    palette.systolic,
                                    palette.outlier,
                                    TrendSeriesCalculator.CHART_SAFE_MIN..TrendSeriesCalculator.CHART_SAFE_MAX
                                ),
                                backgroundColor = palette.nodeBackground,
                                ringColor = palette.selectionRing,
                                selected = false,
                                highRisk = isHighRisk,
                                highRiskColor = palette.outlier
                            )
                        }
                        if (showDiastolic) {
                            val dia = diastolics[idx]
                            drawPointNode(
                                x = x,
                                y = scaler.yOfValue(dia),
                                color = valueColor(
                                    dia,
                                    palette.diastolic,
                                    palette.outlier,
                                    20..200
                                ),
                                backgroundColor = palette.nodeBackground,
                                ringColor = palette.selectionRing,
                                selected = false,
                                highRisk = isHighRisk,
                                highRiskColor = palette.outlier
                            )
                        }
                    }

                    // Draw selected node last on top.
                    selectedVisible?.let { point ->
                        val x = scaler.xOfTime(point.timestamp)
                        if (showSystolic) {
                            drawPointNode(
                                x = x,
                                y = scaler.yOfValue(point.systolic),
                                color = valueColor(
                                    point.systolic,
                                    palette.systolic,
                                    palette.outlier,
                                    TrendSeriesCalculator.CHART_SAFE_MIN..TrendSeriesCalculator.CHART_SAFE_MAX
                                ),
                                backgroundColor = palette.nodeBackground,
                                ringColor = palette.selectionRing,
                                selected = true,
                                highRisk = point.containsHighRiskReading,
                                highRiskColor = palette.outlier
                            )
                        }
                        if (showDiastolic) {
                            drawPointNode(
                                x = x,
                                y = scaler.yOfValue(point.diastolic),
                                color = valueColor(
                                    point.diastolic,
                                    palette.diastolic,
                                    palette.outlier,
                                    20..200
                                ),
                                backgroundColor = palette.nodeBackground,
                                ringColor = palette.selectionRing,
                                selected = true,
                                highRisk = point.containsHighRiskReading,
                                highRiskColor = palette.outlier
                            )
                        }
                    }
                }

                val (axisTicks, axisLabelLayouts) = drawCache.getTimeAxis(
                    startMillis = viewportStart,
                    endMillis = viewportEnd,
                    maxTicks = maxTicks,
                    zoneId = zoneId,
                    showTimeLabels = showTimeLabels,
                    aggregation = series.aggregation,
                    axisColor = palette.axis,
                    density = this.density,
                    fontScale = this.fontScale,
                    textMeasurer = textMeasurer
                )
                drawTimeAxisLabels(axisTicks, axisLabelLayouts, scaler, currentGeometry, palette)
            }
            Text(
                text = "mmHg",
                modifier = Modifier.align(Alignment.TopStart).padding(start = unitStartPadding, top = 2.dp),
                style = unitLabelStyle,
                color = palette.axis
            )
        }

        if (showHint) {
            val hintText = remember(series.aggregation, chartIndex.hasAnyHighRisk) {
                buildHint(series.aggregation, chartIndex.hasAnyHighRisk)
            }
            Text(
                text = hintText,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                style = MaterialTheme.typography.labelSmall,
                color = palette.hint
            )
        }
    }
}

/** 独立脉搏图，共用控制器时间窗口和图表手势，不把脉搏映射到血压 Y 轴。 */
@Composable
fun SessionTimeSeriesPulseChart(
    series: TrendSeries,
    selectedPoint: TrendPoint?,
    onPointSelected: (TrendPoint?) -> Unit,
    controller: TrendChartController,
    modifier: Modifier = Modifier,
    chartHeight: androidx.compose.ui.unit.Dp = 252.dp,
    showTimeLabels: Boolean = false,
    precomputedIndex: TrendChartIndex? = null
) {
    val chartIndex = precomputedIndex ?: remember(series.points) {
        TrendChartIndex.build(series.points)
    }
    if (!chartIndex.hasAnyPulse) {
        TrendEmptyState(title = "这段时间暂无脉搏记录", modifier = modifier)
        return
    }
    val density = LocalDensity.current
    val palette = trendChartPalette()
    BindTrendChartController(controller)
    val zoneId = series.zoneId
    val textMeasurer = rememberTextMeasurer()
    val viewport = controller.viewportFor(series.range)
    LaunchedEffect(controller, series) { controller.updateSeries(series) }
    val gestureConfig = rememberChartGestureConfig()
    val haptics = LocalHapticFeedback.current
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val pulsePath = remember { Path() }

    val initialPulseAxis = remember(series.range, series.aggregation, chartIndex) {
        val bounds = IntArray(2)
        if (chartIndex.queryPulseBounds(0, chartIndex.size, bounds)) {
            TrendChartMath.pulseYAxis(bounds[0], bounds[1])
        } else {
            TrendChartMath.pulseYAxis(chartIndex.firstPulseValue, chartIndex.firstPulseValue)
        }
    }
    val drawCache = remember(series.range, series.aggregation) {
        ChartDrawPhaseCache(initialPulseAxis)
    }

    val latestSelectedPoint by rememberUpdatedState(selectedPoint)
    val selectedIndex = remember(chartIndex, selectedPoint?.id) {
        chartIndex.indexOfId(selectedPoint?.id)
    }
    val maxDrawPoints = remember(canvasSize.width) {
        (canvasSize.width / 2).coerceIn(MIN_DRAW_POINTS, MAX_DRAW_POINTS)
    }
    val maxTicks = remember(canvasSize.width, density) {
        val plotWidthPx = if (canvasSize.width > 0) {
            (canvasSize.width - 52f * density.density).coerceAtLeast(40f)
        } else 0f
        TrendChartMath.maxTickCount((plotWidthPx / (density.density * density.fontScale)).roundToInt())
    }
    val axisLabelStyle = remember(palette.axis) {
        TextStyle(color = palette.axis, fontSize = 12.sp, lineHeight = 16.sp)
    }
    val axisBottomPadding = remember(axisLabelStyle, density) {
        with(density) {
            textMeasurer.measure("00:00\n00-00", axisLabelStyle, softWrap = false).size.height +
                16.dp.toPx()
        }
    }
    val compactPulseAxis = canvasSize.height > 0 &&
        canvasSize.height < axisBottomPadding + with(density) { 46.dp.toPx() }
    val pulseAxisBottomPadding = if (compactPulseAxis) with(density) { 8.dp.toPx() } else axisBottomPadding
    val pulseUnitStyle = MaterialTheme.typography.labelSmall
    val pulseTickMeasureStyle = remember(palette.axis) {
        TextStyle(color = palette.axis, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
    val (axisLeftPadding, idealTopPadding) = remember(initialPulseAxis.max, pulseUnitStyle, pulseTickMeasureStyle, density) {
        with(density) {
            val unitSize = textMeasurer.measure("次/分", pulseUnitStyle, softWrap = false).size
            val tickSample = textMeasurer.measure(maxOf(initialPulseAxis.max, 160).toString(), pulseTickMeasureStyle, softWrap = false).size
            val leftPx = maxOf(38.dp.toPx(), tickSample.width + 10.dp.toPx())
            val topPx = maxOf(20.dp.toPx(), 2.dp.toPx() + unitSize.height + 4.dp.toPx() + tickSample.height / 2f)
            leftPx to topPx
        }
    }
    val axisTopPadding = remember(canvasSize.height, pulseAxisBottomPadding, idealTopPadding, density) {
        if (canvasSize.height <= 0) {
            idealTopPadding
        } else {
            val maxAllowedTop = (canvasSize.height - pulseAxisBottomPadding - with(density) { 48.dp.toPx() })
                .coerceAtLeast(with(density) { 20.dp.toPx() })
            idealTopPadding.coerceAtMost(maxAllowedTop)
        }
    }
    val pulseUnitStartPadding = remember(axisTopPadding, idealTopPadding, axisLeftPadding, density) {
        if (axisTopPadding + 0.5f < idealTopPadding) {
            with(density) { axisLeftPadding.toDp() } + 4.dp
        } else {
            4.dp
        }
    }
    val geometry = remember(canvasSize, density, pulseAxisBottomPadding, axisLeftPadding, axisTopPadding) {
        ChartGeometry.create(canvasSize, density.density, pulseAxisBottomPadding, axisLeftPadding, axisTopPadding)
    }
    val minSpanRatio = remember(series.range, series.rangeStart, series.rangeEnd, geometry.plotWidth) {
        TrendChartMath.minSpanRatio(
            series.range,
            (series.rangeEnd - series.rangeStart).coerceAtLeast(1L),
            geometry.plotWidth
        )
    }
    val nodeTouchRadiusPx = remember(density) {
        with(density) { NODE_TOUCH_RADIUS.dp.toPx() }
    }
    val dashes = rememberChartDashes()
    val latestGeometry by rememberUpdatedState(geometry)
    val latestMinSpanRatio by rememberUpdatedState(minSpanRatio)
    val description = remember(series) {
        "脉搏趋势图，${series.range.title}，${series.aggregation.displayLabel()}，${chartIndex.pulseCount} 个脉搏数据点，双指缩放，放大后横向拖动，长按查看数据，双击恢复"
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(chartHeight)
            .background(palette.nodeBackground, RoundedCornerShape(18.dp))
            .onSizeChanged { canvasSize = it }
            .semantics { contentDescription = description }
            .trendChartPointerInput(
                chartIndex = chartIndex,
                range = series.range,
                domainStart = series.rangeStart,
                domainEnd = series.rangeEnd,
                viewport = viewport,
                densityScale = density.density,
                chartGeometry = { latestGeometry },
                yAxis = { drawCache.currentYAxis },
                selectedPoint = { latestSelectedPoint },
                onPointSelected = onPointSelected,
                controller = controller,
                gestureConfig = gestureConfig,
                haptics = haptics,
                showSystolic = false,
                showDiastolic = false,
                pulseMode = true,
                nodeTouchRadiusPx = nodeTouchRadiusPx,
                minSpanRatio = { latestMinSpanRatio }
            )
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val viewportStart = viewport.startMillis()
            val viewportEnd = viewport.endMillis()
            val hasVisible = chartIndex.visibleRangeExpanded(viewportStart, viewportEnd, drawCache.visibleRange)
            val visStart = if (hasVisible) drawCache.visibleRange[0] else 0
            val visEnd = if (hasVisible) drawCache.visibleRange[1] else 0

            if (hasVisible && chartIndex.queryPulseBounds(visStart, visEnd, drawCache.bounds)) {
                drawCache.currentYAxis = TrendChartMath.stablePulseYAxisFromBounds(
                    previous = drawCache.currentYAxis,
                    min = drawCache.bounds[0],
                    max = drawCache.bounds[1]
                )
            }
            val activeYAxis = drawCache.currentYAxis

            val currentGeometry = ChartGeometry.create(
                IntSize(size.width.roundToInt(), size.height.roundToInt()),
                this.density,
                pulseAxisBottomPadding,
                axisLeftPadding,
                axisTopPadding
            )
            val scaler = ChartProjection(
                geometry = currentGeometry,
                domainStart = series.rangeStart,
                domainEnd = series.rangeEnd,
                startRatio = viewport.startRatio,
                endRatio = viewport.endRatio,
                yAxis = activeYAxis
            )
            val yAxisLabels = drawCache.getYAxisLabels(
                plotHeight = currentGeometry.plotHeight,
                yAxis = activeYAxis,
                textMeasurer = textMeasurer,
                color = palette.axis,
                dense = false,
                density = this.density,
                fontScale = this.fontScale,
                minGapPx = 7.dp.toPx()
            )
            drawYAxisGrid(currentGeometry, scaler, yAxisLabels, palette)

            val renderCount = if (hasVisible) {
                drawCache.samples.update(chartIndex, visStart, visEnd, maxDrawPoints, selectedIndex, forPulse = true)
            } else 0
            val renderIndices = drawCache.samples.indices

            clipRect(currentGeometry.left, currentGeometry.top, currentGeometry.right, currentGeometry.bottom) {
                drawPulseSeriesLineIndexed(chartIndex, renderIndices, renderCount, scaler, palette.pulse, pulsePath)
                val selectedVisible = selectedPoint?.takeIf { it.timestamp in viewportStart..viewportEnd }
                selectedVisible?.let { point ->
                    drawCrosshair(
                        point = point,
                        scaler = scaler,
                        palette = palette,
                        textMeasurer = textMeasurer,
                        showSystolic = false,
                        showDiastolic = false,
                        crosshairDash = dashes.crosshair,
                        pulseMode = true,
                        cache = drawCache.crosshairCache
                    )
                }

                val strictCount = if (chartIndex.strictViewportRange(viewportStart, viewportEnd, drawCache.strictRange)) {
                    drawCache.strictRange[1] - drawCache.strictRange[0]
                } else 0
                val minNodeSpacingPx = MIN_NODE_SPACING_DP.dp.toPx()
                val showAllNodes = strictCount <= MAX_NODE_POINTS &&
                    currentGeometry.plotWidth / strictCount.coerceAtLeast(1) >= minNodeSpacingPx
                val minTimeSpacingMillis = ((viewportEnd - viewportStart) *
                    minNodeSpacingPx / currentGeometry.plotWidth).toLong()

                val timestamps = chartIndex.timestamps
                val pulses = chartIndex.pulses
                val highRisks = chartIndex.highRiskFlags
                var prevNodeTs = Long.MIN_VALUE
                for (i in 0 until renderCount) {
                    val idx = renderIndices[i]
                    if (idx == selectedIndex) continue
                    val pulse = pulses[idx]
                    if (pulse == TrendChartIndex.NO_PULSE) continue
                    val ts = timestamps[idx]
                    if (ts < viewportStart || ts > viewportEnd) continue
                    val isHighRisk = highRisks[idx]
                    if (!isHighRisk && !(showAllNodes && (prevNodeTs == Long.MIN_VALUE || ts - prevNodeTs >= minTimeSpacingMillis))) {
                        continue
                    }
                    prevNodeTs = ts
                    drawPointNode(
                        x = scaler.xOfTime(ts),
                        y = scaler.yOfValue(pulse),
                        color = palette.pulse,
                        backgroundColor = palette.nodeBackground,
                        ringColor = palette.pulse,
                        selected = false,
                        highRisk = isHighRisk,
                        highRiskColor = palette.outlier
                    )
                }
                selectedVisible?.let { point ->
                    point.pulse?.let { pulse ->
                        drawPointNode(
                            x = scaler.xOfTime(point.timestamp),
                            y = scaler.yOfValue(pulse),
                            color = palette.pulse,
                            backgroundColor = palette.nodeBackground,
                            ringColor = palette.pulse,
                            selected = true,
                            highRisk = point.containsHighRiskReading,
                            highRiskColor = palette.outlier
                        )
                    }
                }
            }
            if (!compactPulseAxis) {
                val (axisTicks, axisLabelLayouts) = drawCache.getTimeAxis(
                    startMillis = viewportStart,
                    endMillis = viewportEnd,
                    maxTicks = maxTicks,
                    zoneId = zoneId,
                    showTimeLabels = showTimeLabels,
                    aggregation = series.aggregation,
                    axisColor = palette.axis,
                    density = this.density,
                    fontScale = this.fontScale,
                    textMeasurer = textMeasurer
                )
                drawTimeAxisLabels(axisTicks, axisLabelLayouts, scaler, currentGeometry, palette)
            }
        }
        Text(
            text = "次/分",
            modifier = Modifier.align(Alignment.TopStart).padding(start = pulseUnitStartPadding, top = 2.dp),
            style = pulseUnitStyle,
            color = palette.axis
        )
    }
}

private fun buildHint(aggregation: com.example.bloodpressurerecord.domain.model.TrendAggregation, hasHighRisk: Boolean): String {
    val granularity = aggregation.displayLabel()
    return "双指缩放，放大后单指拖动，双击复位；长按滑动逐点查看 · $granularity" +
        if (hasHighRisk) " · 圆环表示含高风险记录" else ""
}

private fun buildChartDescription(
    series: TrendSeries,
    showSystolic: Boolean,
    showDiastolic: Boolean
): String {
    val metric = when {
        showSystolic && showDiastolic -> "收缩压与舒张压"
        showSystolic -> "收缩压"
        else -> "舒张压"
    }
    val granularity = series.aggregation.displayLabel()
    val first = series.firstMeasuredAt?.let { formatReadoutDateTime(it, series.zoneId) } ?: "—"
    val last = series.lastMeasuredAt?.let { formatReadoutDateTime(it, series.zoneId) } ?: "—"
    return "血压趋势折线图，$metric，$granularity，共 ${series.points.size} 个数据点，" +
        "样本区间 $first 至 $last。可双指缩放、放大后单指拖动、双击恢复默认视野，长按滑动逐点读数。"
}

private val chartReadoutFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun formatReadoutDateTime(millis: Long, zoneId: ZoneId): String {
    return Instant.ofEpochMilli(millis)
        .atZone(zoneId)
        .format(chartReadoutFormatter)
}

@Composable
private fun TrendEmptyState(title: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "保持每天固定时间记录，积累记录后即可查看趋势。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 触点命中节点的矩形热区半径：不要求精确点中视觉圆点。 */
private const val NODE_TOUCH_RADIUS = 22

private const val MIN_DRAW_POINTS = 60
private const val MAX_DRAW_POINTS = 900
private const val MIN_NODE_SPACING_DP = 10f
private const val MAX_NODE_POINTS = 80
