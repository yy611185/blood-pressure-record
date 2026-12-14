package com.example.bloodpressurerecord.ui.history

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.ui.LocalReducedMotion
import com.example.bloodpressurerecord.ui.common.CategoryPresentation
import com.example.bloodpressurerecord.ui.common.SegmentedPillSize
import com.example.bloodpressurerecord.ui.theme.AppMotion
import com.example.bloodpressurerecord.ui.theme.NumberFontFamily
import com.example.bloodpressurerecord.ui.theme.TabularFeatureSettings

/** 同一导航项内切换全屏，旋转与返回继续使用原趋势状态；根容器显式填充背景色防转场透底。 */
@Composable
internal fun TrendFullscreenScreen(
    uiState: TrendUiState,
    viewModel: TrendViewModel,
    onOpenRecord: (String) -> Unit
) {
    val reducedMotion = LocalReducedMotion.current
    BindTrendChartController(viewModel.chartController)
    BackHandler {
        if (uiState.dayDetails != null) viewModel.dismissDayDetails() else viewModel.setFullscreen(false)
    }
    val chartIndex = uiState.chartIndex
    val selected = remember(chartIndex, uiState.selectedPointId) {
        val idx = chartIndex.indexOfId(uiState.selectedPointId)
        if (idx >= 0) chartIndex.points[idx] else null
    }
    val displayed = selected ?: uiState.series.points.lastOrNull()
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .safeDrawingPadding()
            .testTag("fullscreenTrend")
    ) {
        val sideDetails = maxWidth / fontScale >= 650.dp
        if (!sideDetails) uiState.dayDetails?.let { details ->
            TrendDayDetailsSheet(details, viewModel::dismissDayDetails, onOpenRecord)
        }
        Row(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .padding(horizontal = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TrendFullscreenToolbar(uiState, viewModel, displayed)
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                    val pulseHeight = if (uiState.fullscreenShowPulse) maxHeight * 0.26f else 0.dp
                    val pressureHeight = maxHeight - pulseHeight
                    Column(Modifier.fillMaxSize()) {
                        SessionTimeSeriesDualLineChart(
                            series = uiState.series,
                            selectedPoint = selected,
                            onPointSelected = viewModel::selectPoint,
                            controller = viewModel.chartController,
                            targetSystolic = uiState.targetSystolic,
                            targetDiastolic = uiState.targetDiastolic,
                            showSystolic = uiState.metric != TrendMetricType.DIASTOLIC,
                            showDiastolic = uiState.metric != TrendMetricType.SYSTOLIC,
                            chartHeight = pressureHeight,
                            showHint = false,
                            showTimeLabels = uiState.showTimeLabels,
                            denseYAxis = true,
                            precomputedIndex = chartIndex,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(pressureHeight)
                                .testTag("fullscreenPressureChart")
                        )
                        if (uiState.fullscreenShowPulse) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            SessionTimeSeriesPulseChart(
                                series = uiState.series,
                                selectedPoint = selected,
                                onPointSelected = viewModel::selectPoint,
                                controller = viewModel.chartController,
                                chartHeight = (pulseHeight - 1.dp).coerceAtLeast(0.dp),
                                showTimeLabels = uiState.showTimeLabels,
                                precomputedIndex = chartIndex,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height((pulseHeight - 1.dp).coerceAtLeast(0.dp))
                            )
                        }
                    }
                }
            }
            AnimatedVisibility(
                visible = sideDetails && uiState.dayDetails != null,
                enter = if (reducedMotion) EnterTransition.None else {
                    slideInHorizontally(initialOffsetX = { it }) + fadeIn(AppMotion.floatFast)
                },
                exit = if (reducedMotion) ExitTransition.None else {
                    slideOutHorizontally(targetOffsetX = { it }) + fadeOut(AppMotion.floatFast)
                }
            ) {
                uiState.dayDetails?.let { details ->
                    Column(
                        Modifier
                            .width(320.dp)
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                            .padding(12.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("测量明细", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                            IconButton(onClick = viewModel::dismissDayDetails) {
                                Icon(Icons.Default.Close, contentDescription = "关闭明细")
                            }
                        }
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            TrendDayDetailsContent(
                                details,
                                onOpenRecord = { id -> viewModel.dismissDayDetails(); onOpenRecord(id) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrendFullscreenToolbar(uiState: TrendUiState, viewModel: TrendViewModel, displayed: TrendPoint?) {
    val points = uiState.series.points
    val index = remember(uiState.chartIndex, displayed?.id) {
        uiState.chartIndex.indexOfId(displayed?.id)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val readoutWidth = minOf(maxWidth * 0.42f, 340.dp * LocalDensity.current.fontScale)
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            IconButton(onClick = { viewModel.setFullscreen(false) }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "退出全屏")
            }
            Row(
                Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                TrendMenu(uiState.range.label, TrendRange.entries, { it.label }, viewModel::setRange)
                TrendAggregationControl(
                    selected = uiState.aggregation,
                    onSelected = viewModel::setAggregation,
                    size = SegmentedPillSize.Compact,
                    modifier = Modifier.width(196.dp * LocalDensity.current.fontScale)
                )
                TrendMenu(uiState.metric.label, TrendMetricType.entries, { it.label }, viewModel::setMetric)
                if (uiState.aggregation == TrendAggregation.RAW) {
                    val active = uiState.showTimeLabels
                    TextButton(
                        onClick = { viewModel.setShowTimeLabels(!active) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .semantics {
                                contentDescription = "${if (active) "隐藏" else "显示"}横轴具体时分"
                            },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            "时分",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                            color = if (active) MaterialTheme.colorScheme.onPrimaryContainer
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            softWrap = false
                        )
                    }
                }
                // 高频查数操作直接外露在横屏工具栏（O-06）
                TextButton(
                    onClick = viewModel::selectPrevious,
                    enabled = index > 0,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) { Text("上一条", style = MaterialTheme.typography.labelLarge, softWrap = false) }
                TextButton(
                    onClick = viewModel::selectNext,
                    enabled = index >= 0 && index < points.lastIndex,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) { Text("下一条", style = MaterialTheme.typography.labelLarge, softWrap = false) }
                TextButton(
                    onClick = { displayed?.let(viewModel::openPointDetails) },
                    enabled = displayed != null,
                    modifier = Modifier.heightIn(min = 48.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                ) { Text("明细", style = MaterialTheme.typography.labelLarge, softWrap = false) }
                val fullscreenTargetSummary = buildTrendTargetSummary(
                    showSystolic = uiState.metric != TrendMetricType.DIASTOLIC,
                    showDiastolic = uiState.metric != TrendMetricType.SYSTOLIC,
                    targetSystolic = uiState.targetSystolic,
                    targetDiastolic = uiState.targetDiastolic
                )
                if (fullscreenTargetSummary != null) {
                    Text(
                        text = fullscreenTargetSummary,
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularFeatureSettings),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                }

                TrendFullscreenActionsMenu(uiState, viewModel)
            }
            TrendFullscreenReadout(displayed, Modifier.width(readoutWidth))
        }
    }
}

private val TrendMetricType.label: String
    get() = when (this) {
        TrendMetricType.BOTH -> "双指标"
        TrendMetricType.SYSTOLIC -> "收缩压"
        TrendMetricType.DIASTOLIC -> "舒张压"
    }

@Composable
private fun <T> TrendMenu(value: String, items: List<T>, label: (T) -> String, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(value, style = MaterialTheme.typography.labelLarge, maxLines = 1, softWrap = false)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            items.forEach { item ->
                DropdownMenuItem(text = { Text(label(item)) }, onClick = { expanded = false; onSelect(item) })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrendFullscreenReadout(point: TrendPoint?, modifier: Modifier = Modifier) {
    if (point == null) {
        Text("暂无测量记录", modifier.testTag("fullscreenReadout"), style = MaterialTheme.typography.labelMedium)
        return
    }
    val daily = point.aggregation != TrendAggregation.RAW
    val date = formatTrendPointDate(point)
    val pressure = "${if (daily) "平均 " else ""}${point.systolic}/${point.diastolic} mmHg"
    val pulse = trendPointPulseText(point)
    val categoryText = CategoryPresentation.label(point.category)
    Column(
        modifier
            .testTag("fullscreenReadout")
            .semantics(mergeDescendants = true) {
                contentDescription = "$date，${if (daily) "当日平均" else ""}收缩压 ${point.systolic}，舒张压 ${point.diastolic}，$categoryText，$pulse" +
                    (if (daily) "，${point.recordCount} 次测量" else "") +
                    (if (point.containsHighRiskReading) "，含高风险读数" else "")
            },
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            "$date · $categoryText",
            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = TabularFeatureSettings),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                pressure,
                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = TabularFeatureSettings),
                fontFamily = NumberFontFamily,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                pulse,
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = TabularFeatureSettings),
                color = MaterialTheme.colorScheme.onSurface
            )
            if (daily) Text("${point.recordCount} 次测量", style = MaterialTheme.typography.labelMedium)
            if (point.containsHighRiskReading) Text(
                if (daily) "当天含高风险记录" else "含高风险读数",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun TrendFullscreenActionsMenu(uiState: TrendUiState, viewModel: TrendViewModel) {
    var expanded by remember { mutableStateOf(false) }
    val points = uiState.series.points
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = "趋势操作")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            Modifier
                                .width(8.dp)
                                .height(8.dp)
                                .background(trendChartPalette().pulse, CircleShape)
                        )
                        Text("脉搏副图")
                    }
                },
                trailingIcon = { if (uiState.fullscreenShowPulse) Icon(Icons.Default.Check, contentDescription = "已显示") },
                onClick = { expanded = false; viewModel.setFullscreenShowPulse(!uiState.fullscreenShowPulse) }
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text("复位视野") },
                enabled = points.isNotEmpty(),
                onClick = { expanded = false; viewModel.resetChart() }
            )
            DropdownMenuItem(
                text = { Text("回到最新") },
                enabled = points.isNotEmpty(),
                onClick = { expanded = false; viewModel.moveToLatest() }
            )
        }
    }
}

@Composable
internal fun TrendFullscreenOrientation(fullscreen: Boolean) {
    val activity = LocalContext.current.findActivity() ?: return
    var previousOrientation by rememberSaveable { mutableStateOf<Int?>(null) }
    DisposableEffect(activity, fullscreen) {
        if (fullscreen) {
            if (previousOrientation == null) previousOrientation = activity.requestedOrientation
            if (activity.resources.configuration.smallestScreenWidthDp < 600 && !activity.isInMultiWindowMode) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        } else {
            previousOrientation?.let { activity.requestedOrientation = it }
            previousOrientation = null
        }
        onDispose {
            if (fullscreen && !activity.isChangingConfigurations) {
                previousOrientation?.let { activity.requestedOrientation = it }
            }
        }
    }
}

private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
