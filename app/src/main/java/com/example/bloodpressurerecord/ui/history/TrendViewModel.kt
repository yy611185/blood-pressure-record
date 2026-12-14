package com.example.bloodpressurerecord.ui.history

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.bloodpressurerecord.data.repository.SettingsRepository
import com.example.bloodpressurerecord.data.repository.TargetPressure
import com.example.bloodpressurerecord.data.repository.TrendRepository
import com.example.bloodpressurerecord.domain.calculator.TrendSeriesCalculator
import com.example.bloodpressurerecord.domain.calculator.TrendAggregationCalculator
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.domain.model.TrendRecord
import com.example.bloodpressurerecord.domain.model.TrendSeries
import com.example.bloodpressurerecord.domain.model.TrendYAxis
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import com.example.bloodpressurerecord.domain.time.toEpochMillisRange
import java.time.ZoneId
import java.time.Instant
import java.time.LocalDate
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Immutable
data class TrendDayDetails(
    val point: TrendPoint,
    val records: List<TrendRecord> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val selectedRecordId: String? = null,
    val title: String = "测量记录"
)

@Immutable
data class TrendUiState(
    val range: TrendRange = TrendRange.DAYS_30,
    val metric: TrendMetricType = TrendMetricType.BOTH,
    val aggregation: TrendAggregation = TrendAggregation.RAW,
    val selectedPointId: String? = null,
    val showPulse: Boolean = true,
    val fullscreenShowPulse: Boolean = false,
    val showTimeLabels: Boolean = false,
    val fullscreen: Boolean = false,
    val series: TrendSeries = TrendSeries(
        range = TrendRange.DAYS_30,
        points = emptyList(),
        rawRecordCount = 0,
        averageSystolic = null,
        averageDiastolic = null,
        yAxis = TrendYAxis(70, 150, 10),
        rangeStart = 0L,
        rangeEnd = 1L
    ),
    val targetSystolic: Int? = null,
    val targetDiastolic: Int? = null,
    val dayDetails: TrendDayDetails? = null,
    val insights: TrendInsights = TrendInsights(),
    val zoneId: ZoneId = ZoneId.systemDefault(),
    val chartIndex: TrendChartIndex = TrendChartIndex.Empty
)

@OptIn(ExperimentalCoroutinesApi::class)
class TrendViewModel(
    private val trendRepository: TrendRepository,
    private val settingsRepository: SettingsRepository,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    computeContext: CoroutineContext = Dispatchers.Default,
    todayTicks: Flow<LocalDate> = flow {
        emit(Instant.ofEpochMilli(clockMillis()).atZone(zoneId).toLocalDate())
    },
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val zoneProvider: () -> ZoneId = { zoneId },
    timeChangeSignal: Flow<Unit> = emptyFlow()
) : ViewModel() {
    private val activeZoneFlow = timeChangeSignal
        .onStart { emit(Unit) }
        .map { zoneProvider() }
    private val selectedRange = MutableStateFlow(
        restoredEnum("trend.range", TrendRange.DAYS_30)
    )
    private val restoredAggregation = restoredEnum("trend.aggregation", defaultAggregation(selectedRange.value))
    private var hasAggregationPreference = savedStateHandle.get<Boolean>("trend.aggregationExplicit") == true
    private val preferenceReady = MutableStateFlow(false)
    private val preferenceWriteMutex = Mutex()
    private val selectedAggregation = MutableStateFlow(
        restoredAggregation.takeUnless { it == TrendAggregation.DAILY_RANGE } ?: TrendAggregation.RAW
    ).also {
        savedStateHandle["trend.aggregation"] = it.value.name
    }
    val fullscreen: StateFlow<Boolean> = savedStateHandle.getStateFlow("trend.fullscreen", false)

    private val displayOptions = MutableStateFlow(DisplayOptions(
        metric = restoredEnum("trend.metric", TrendMetricType.BOTH),
        selectedPointId = savedStateHandle["trend.selectedPointId"],
        showPulse = savedStateHandle["trend.showPulse"] ?: true,
        fullscreenShowPulse = savedStateHandle["trend.fullscreenShowPulse"] ?: false,
        showTimeLabels = savedStateHandle["trend.showTimeLabels"] ?: false
    ))
    private val details = MutableStateFlow<TrendDayDetails?>(null)
    private var detailsJob: Job? = null
    private var detailsRequest = 0L
    private var selectionTimestamp: Long? = savedStateHandle["trend.selectedTimestamp"]
    private var originalRawRecordId: String? = savedStateHandle.get<String>("trend.originalRawRecordId")
        ?: savedStateHandle.get<String>("trend.selectedPointId")
            .takeIf { restoredAggregation == TrendAggregation.RAW }
    private var pendingSelectionMapping: Pair<TrendAggregation, Long>? =
        (savedStateHandle.get<Long>("trend.selectionMappingTimestamp")
            ?: selectionTimestamp.takeIf { restoredAggregation == TrendAggregation.DAILY_RANGE })
            ?.let { selectedAggregation.value to it }
            .also { mapping ->
                // 聚合名迁移先写入；记录还未加载时重建也不能丢失待恢复的选择。
                if (mapping != null) savedStateHandle["trend.selectionMappingTimestamp"] = mapping.second
            }

    val chartController = TrendChartController(
        initialViewport = restoredViewport(),
        onViewportChanged = { start, end ->
            savedStateHandle["trend.viewportStart"] = start
            savedStateHandle["trend.viewportEnd"] = end
        }
    )

    private val targetPressureFlow: Flow<Pair<Int?, Int?>> = settingsRepository.observeSettings()
        .map { it.userProfile.targetSystolic to it.userProfile.targetDiastolic }
        .distinctUntilChanged()

    // 查询边界随“今天”和系统时区滚动：上界取当天结束（半开区间），
    // 每日模式只读取自然日汇总，逐次模式保留原始记录。
    private val rangeDataFlow: Flow<RangeData> = combine(
        selectedRange,
        todayTicks.distinctUntilChanged(),
        activeZoneFlow,
        preferenceReady,
        targetPressureFlow
    ) { range, _, activeZone, ready, targets ->
        val today = Instant.ofEpochMilli(clockMillis()).atZone(activeZone).toLocalDate()
        if (ready) RangeQuery(range, today, activeZone, targets.first, targets.second) else null
    }
        .filterNotNull()
        // An explicit clock change must refresh the cutoff even within the same date and zone.
        .combine(selectedAggregation) { query, aggregation -> query to aggregation }
        .flatMapLatest { (query, aggregation) ->
            val (range, today, activeZone, targetSystolic, targetDiastolic) = query
            val anchorMillis = today.atStartOfDay(activeZone).toInstant().toEpochMilli()
            val start = TrendSeriesCalculator.rangeStart(range, anchorMillis, activeZone)
            // 录入容差可能跨过零点，查询需预留这段时间，再按当前时钟过滤。
            val tomorrowStart = today.plusDays(1).atStartOfDay(activeZone).toInstant().toEpochMilli()
            val endExclusive = MeasurementTimestampValidator.latestAllowed(tomorrowStart)
            val previousStart = if (targetSystolic != null && targetDiastolic != null) {
                previousRangeStart(range, start, activeZone)
            } else {
                null
            }
            if (aggregation == TrendAggregation.DAILY) {
                val snapshots = trendRepository.dailyTrend(
                    start, endExclusive, previousStart, activeZone, TargetPressure(targetSystolic, targetDiastolic)
                )
                if (snapshots != null) return@flatMapLatest snapshots.map { snapshot ->
                    val projection = snapshot.project(range, activeZone, targetSystolic, targetDiastolic)
                    RangeData(range, emptyList(), projection.insights, snapshot.now, targetSystolic,
                        targetDiastolic, activeZone, aggregation, projection.series)
                }.flowOn(computeContext)
            }
            combine(
                trendRepository.observeRecords(start, endExclusive),
                if (previousStart == null) {
                    kotlinx.coroutines.flow.flowOf(emptyList<TrendRecord>())
                } else {
                    trendRepository.observeRecords(previousStart, start)
                }
            ) { records, previousRecords ->
                val now = clockMillis()
                val currentRecords = records.filter {
                    it.measuredAt in start until endExclusive && !MeasurementTimestampValidator.isFuture(it.measuredAt, now)
                }
                val insights = TrendInsightCalculator.calculate(
                    records = currentRecords,
                    previousRecords = previousRecords,
                    targetSystolic = targetSystolic,
                    targetDiastolic = targetDiastolic,
                    zoneId = activeZone
                )
                RangeData(
                    range = range,
                    records = currentRecords,
                    insights = insights,
                    nowMillis = now,
                    targetSystolic = targetSystolic,
                    targetDiastolic = targetDiastolic,
                    zoneId = activeZone,
                    aggregation = aggregation
                )
            }.flowOn(computeContext)
        }

    private val seriesState = rangeDataFlow.map { rangeData ->
        val series = rangeData.projected ?: TrendAggregationCalculator.build(
            records = rangeData.records,
            range = rangeData.range,
            nowMillis = rangeData.nowMillis,
            zoneId = rangeData.zoneId,
            aggregation = rangeData.aggregation,
            targetSystolic = rangeData.targetSystolic,
            targetDiastolic = rangeData.targetDiastolic
        ).copy(zoneId = rangeData.zoneId)
        val index = TrendChartIndex.build(series.points)
        TrendSeriesState(
            series = series,
            chartIndex = index,
            insights = rangeData.insights,
            targetSystolic = rangeData.targetSystolic,
            targetDiastolic = rangeData.targetDiastolic,
            zoneId = rangeData.zoneId
        )
    }.flowOn(computeContext).onEach { seriesState ->
        reconcileSelection(seriesState.series, seriesState.chartIndex)
    }

    val uiState: StateFlow<TrendUiState> = combine(
        selectedRange,
        selectedAggregation,
        combine(displayOptions, fullscreen, ::Pair),
        seriesState,
        details
    ) { range, aggregation, (options, isFullscreen), seriesState, dayDetails ->
        TrendUiState(
            range = range,
            metric = options.metric,
            aggregation = aggregation,
            selectedPointId = options.selectedPointId,
            showPulse = options.showPulse,
            fullscreenShowPulse = options.fullscreenShowPulse,
            showTimeLabels = options.showTimeLabels,
            fullscreen = isFullscreen,
            series = seriesState.series,
            targetSystolic = seriesState.targetSystolic,
            targetDiastolic = seriesState.targetDiastolic,
            dayDetails = dayDetails,
            insights = seriesState.insights,
            zoneId = seriesState.zoneId,
            chartIndex = seriesState.chartIndex
        )
    }.filter { state ->
        // 范围或粒度刚切换时等待对应计算结果，避免新控件与旧图表短暂混用。
        state.series.range == state.range && state.series.aggregation == state.aggregation
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TrendUiState(
            range = selectedRange.value,
            aggregation = selectedAggregation.value,
            series = TrendUiState().series.copy(
                range = selectedRange.value,
                aggregation = selectedAggregation.value
            ),
            metric = displayOptions.value.metric,
            selectedPointId = displayOptions.value.selectedPointId,
            showPulse = displayOptions.value.showPulse,
            fullscreenShowPulse = displayOptions.value.fullscreenShowPulse,
            showTimeLabels = displayOptions.value.showTimeLabels,
            fullscreen = fullscreen.value,
            zoneId = zoneProvider()
        )
    )

    init {
        viewModelScope.launch {
            val preference = settingsRepository.observeTrendAggregationPreference().first()
                ?.takeIf { it == TrendAggregation.RAW || it == TrendAggregation.DAILY }
            // 读取期间的主动选择与旋转恢复优先，旧异步读取不能覆盖刚点击的控件。
            if (!hasAggregationPreference) {
                if (preference != null) {
                    hasAggregationPreference = true
                    savedStateHandle["trend.aggregationExplicit"] = true
                    applyAggregation(preference)
                } else if (pendingSelectionMapping == null && restoredAggregation != TrendAggregation.DAILY_RANGE) {
                    applyAggregation(defaultAggregation(selectedRange.value))
                }
            }
            preferenceReady.value = true
        }
    }

    fun setRange(range: TrendRange) {
        if (selectedRange.value == range) return
        clearSelectionMapping()
        writeSelection(null)
        dismissDayDetails()
        chartController.clearSavedViewport()
        savedStateHandle.remove<Long>("trend.viewportStart")
        savedStateHandle.remove<Long>("trend.viewportEnd")
        savedStateHandle["trend.range"] = range.name
        selectedRange.value = range
        if (!hasAggregationPreference) applyAggregation(defaultAggregation(range))
    }

    fun setMetric(metric: TrendMetricType) {
        savedStateHandle["trend.metric"] = metric.name
        displayOptions.update { it.copy(metric = metric) }
    }

    fun setAggregation(aggregation: TrendAggregation) {
        if (aggregation == TrendAggregation.DAILY_RANGE) return
        // 点击已经选中的默认项也建立偏好，之后切换范围不再改写。
        hasAggregationPreference = true
        savedStateHandle["trend.aggregationExplicit"] = true
        applyAggregation(aggregation)
        viewModelScope.launch {
            // 串行落盘，快速切换时最终选择不会被较早的写入覆盖。
            preferenceWriteMutex.withLock {
                settingsRepository.setTrendAggregationPreference(aggregation)
            }
        }
    }

    private fun applyAggregation(aggregation: TrendAggregation) {
        if (selectedAggregation.value == aggregation) return
        val currentState = uiState.value
        val selectedIdx = currentState.chartIndex.indexOfId(displayOptions.value.selectedPointId)
        val selected = if (selectedIdx >= 0) currentState.chartIndex.points[selectedIdx] else null
        if (selected?.aggregation == TrendAggregation.RAW) rememberRawRecord(selected.id)
        val timestamp = pendingSelectionMapping?.second ?: selectionTimestamp ?: selected?.timestamp
        pendingSelectionMapping = timestamp?.let { aggregation to it }
        if (timestamp != null) savedStateHandle["trend.selectionMappingTimestamp"] = timestamp
        dismissDayDetails()
        savedStateHandle["trend.aggregation"] = aggregation.name
        selectedAggregation.value = aggregation
    }

    fun selectPoint(point: TrendPoint?) {
        clearSelectionMapping()
        val hadDetails = details.value != null
        writeSelection(point)
        if (hadDetails) {
            if (point == null) dismissDayDetails() else openPointDetails(point)
        }
    }

    fun setShowPulse(showPulse: Boolean) {
        savedStateHandle["trend.showPulse"] = showPulse
        displayOptions.update { it.copy(showPulse = showPulse) }
    }

    fun setFullscreenShowPulse(showPulse: Boolean) {
        savedStateHandle["trend.fullscreenShowPulse"] = showPulse
        displayOptions.update { it.copy(fullscreenShowPulse = showPulse) }
    }

    fun setShowTimeLabels(showTimeLabels: Boolean) {
        savedStateHandle["trend.showTimeLabels"] = showTimeLabels
        displayOptions.update { it.copy(showTimeLabels = showTimeLabels) }
    }

    fun setFullscreen(fullscreen: Boolean) {
        savedStateHandle["trend.fullscreen"] = fullscreen
    }

    fun selectPrevious() = selectAdjacent(-1)

    fun selectNext() = selectAdjacent(1)

    private fun selectAdjacent(direction: Int) {
        val currentState = uiState.value
        val points = currentState.series.points
        if (points.isEmpty()) return
        val currentIndex = currentState.chartIndex.indexOfId(displayOptions.value.selectedPointId)
            .takeIf { it >= 0 } ?: points.lastIndex
        val target = points.getOrNull(currentIndex + direction) ?: return
        selectPoint(target)
        chartController.ensureVisible(target.timestamp)
    }

    fun resetChart() {
        selectPoint(null)
        chartController.reset()
    }

    fun moveToLatest() {
        chartController.moveToLatest()
    }

    /**
     * 打开某一点所属日期的原始测量明细。
     *
     * 每次测量定位原记录；每日平均只展示实际参与统计的记录。
     */
    fun openPointDetails(point: TrendPoint) {
        val timestamp = selectionTimestamp.takeIf { displayOptions.value.selectedPointId == point.id }
            ?: point.timestamp
        writeSelection(point, timestamp)
        detailsJob?.cancel()
        val request = ++detailsRequest
        val currentZone = zoneProvider()
        val date = Instant.ofEpochMilli(point.timestamp).atZone(currentZone).toLocalDate()
        details.value = TrendDayDetails(
            point = point,
            selectedRecordId = point.id.takeIf { point.aggregation == TrendAggregation.RAW },
            title = "$date ${if (point.aggregation == TrendAggregation.RAW) "当天记录" else "每日平均记录"}"
        )
        detailsJob = viewModelScope.launch {
            val (startInclusive, endExclusive) = dayRangeOf(point, currentZone)
            try {
                val now = clockMillis()
                val sourceIds = point.sourceRecordIds.toSet()
                val records = trendRepository.getRecords(startInclusive, endExclusive)
                    .filter { record ->
                        record.measuredAt in startInclusive until endExclusive && !MeasurementTimestampValidator.isFuture(record.measuredAt, now) &&
                            (point.aggregation == TrendAggregation.RAW || sourceIds.isEmpty() || record.id in sourceIds)
                    }.sortedWith(compareBy<TrendRecord> { it.measuredAt }.thenBy { it.id })
                details.update { current ->
                    if (request != detailsRequest || current?.point?.id != point.id) current else current.copy(
                        records = records, loading = false, error = null
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (throwable: Exception) {
                details.update { current ->
                    if (request != detailsRequest || current?.point?.id != point.id) current else current.copy(
                        loading = false, error = throwable.message ?: "无法读取当天记录"
                    )
                }
            }
        }
    }

    /** 节点所属自然日的半开区间。 */
    private fun dayRangeOf(point: TrendPoint, activeZone: ZoneId = zoneProvider()): Pair<Long, Long> {
        if (point.aggregation != TrendAggregation.RAW) {
            return point.intervalStart to point.intervalEndExclusive
        }
        val date = Instant.ofEpochMilli(point.timestamp).atZone(activeZone).toLocalDate()
        val range = date.toEpochMillisRange(activeZone)
        return range.startInclusive to range.endExclusive
    }

    fun dismissDayDetails() {
        ++detailsRequest
        detailsJob?.cancel()
        detailsJob = null
        details.value = null
    }

    private fun writeSelection(point: TrendPoint?, timestamp: Long? = point?.timestamp) {
        when {
            point == null -> rememberRawRecord(null)
            point.aggregation == TrendAggregation.RAW -> rememberRawRecord(point.id)
            point.sourceRecordIds.isEmpty() && selectionTimestamp?.let { it in point.intervalStart until point.intervalEndExclusive } == true -> Unit
            originalRawRecordId !in point.sourceRecordIds -> rememberRawRecord(null)
        }
        selectionTimestamp = timestamp
        savedStateHandle["trend.selectedPointId"] = point?.id
        savedStateHandle["trend.selectedTimestamp"] = timestamp
        displayOptions.update { it.copy(selectedPointId = point?.id) }
    }

    private fun reconcileSelection(series: TrendSeries, chartIndex: TrendChartIndex) {
        if (series.range != selectedRange.value || series.aggregation != selectedAggregation.value) return
        val mapping = pendingSelectionMapping
        if (mapping != null && mapping.first == series.aggregation) {
            // 初次订阅可能先收到空序列，等实际记录到达后再恢复旧日桶选择。
            if (series.points.isEmpty()) return
            val timestamp = mapping.second
            val target = if (series.aggregation == TrendAggregation.RAW) {
                val rawIdx = chartIndex.indexOfId(originalRawRecordId)
                (if (rawIdx >= 0) chartIndex.points[rawIdx] else null)
                    ?: series.points.minByOrNull { kotlin.math.abs(it.timestamp - timestamp) }
            } else {
                series.points.firstOrNull { timestamp in it.intervalStart until it.intervalEndExclusive }
                    ?: series.points.minByOrNull { kotlin.math.abs(it.timestamp - timestamp) }
            }
            clearSelectionMapping()
            writeSelection(target, timestamp.takeIf { target != null })
            if (target != null) {
                // 每日节点的绘图中点可能在原 Session 的窄窗口外；先恢复/更新
                // 同一绝对视窗，再仅在必要时平移，保持缩放跨度与历史日期。
                chartController.updateSeries(series)
                chartController.ensureVisible(target.timestamp)
            }
        } else {
            val selectedId = displayOptions.value.selectedPointId ?: return
            val selectedIdx = chartIndex.indexOfId(selectedId)
            val selected = if (selectedIdx >= 0) chartIndex.points[selectedIdx] else null
            if (selected == null) {
                writeSelection(null)
                dismissDayDetails()
            } else if (details.value?.point != null && details.value?.point != selected) {
                openPointDetails(selected)
            }
        }
    }

    private fun restoredViewport(): Pair<Long, Long>? {
        val start = savedStateHandle.get<Long>("trend.viewportStart") ?: return null
        val end = savedStateHandle.get<Long>("trend.viewportEnd") ?: return null
        return (start to end).takeIf { end > start }
    }

    private fun clearSelectionMapping() {
        pendingSelectionMapping = null
        savedStateHandle.remove<Long>("trend.selectionMappingTimestamp")
    }

    private fun rememberRawRecord(id: String?) {
        originalRawRecordId = id
        savedStateHandle["trend.originalRawRecordId"] = id
    }

    private fun defaultAggregation(range: TrendRange): TrendAggregation =
        if (range == TrendRange.DAYS_7) TrendAggregation.RAW else TrendAggregation.DAILY

    private inline fun <reified T : Enum<T>> restoredEnum(key: String, fallback: T): T =
        savedStateHandle.get<String>(key)?.let { name -> enumValues<T>().firstOrNull { it.name == name } }
            ?: fallback

    private data class DisplayOptions(
        val metric: TrendMetricType,
        val selectedPointId: String?,
        val showPulse: Boolean,
        val fullscreenShowPulse: Boolean,
        val showTimeLabels: Boolean
    )

    private data class RangeQuery(
        val range: TrendRange,
        val today: LocalDate,
        val zone: ZoneId,
        val targetSystolic: Int?,
        val targetDiastolic: Int?
    )

    private data class RangeData(
        val range: TrendRange,
        val records: List<TrendRecord>,
        val insights: TrendInsights,
        val nowMillis: Long,
        val targetSystolic: Int?,
        val targetDiastolic: Int?,
        val zoneId: ZoneId,
        val aggregation: TrendAggregation,
        val projected: TrendSeries? = null
    )

    private data class TrendSeriesState(
        val series: TrendSeries,
        val chartIndex: TrendChartIndex,
        val insights: TrendInsights,
        val targetSystolic: Int?,
        val targetDiastolic: Int?,
        val zoneId: ZoneId
    )

    private fun previousRangeStart(
        range: TrendRange,
        currentStart: Long,
        activeZone: ZoneId = zoneProvider()
    ): Long? {
        val days = when (range) {
            TrendRange.DAYS_7 -> 7L
            TrendRange.DAYS_30 -> 30L
            TrendRange.DAYS_180 -> 180L
            TrendRange.DAYS_365 -> 365L
            TrendRange.ALL -> return null
        }
        return Instant.ofEpochMilli(currentStart).atZone(activeZone)
            .toLocalDate().minusDays(days).atStartOfDay(activeZone)
            .toInstant().toEpochMilli()
    }
}
