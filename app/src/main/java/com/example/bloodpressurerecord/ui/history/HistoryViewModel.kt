package com.example.bloodpressurerecord.ui.history

import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.bloodpressurerecord.data.repository.BloodPressureRepository
import com.example.bloodpressurerecord.data.repository.PeriodStatistics
import com.example.bloodpressurerecord.data.repository.SessionSummary
import com.example.bloodpressurerecord.data.repository.SettingsRepository
import com.example.bloodpressurerecord.data.repository.UserProfile
import com.example.bloodpressurerecord.domain.calculator.BloodPressureRules
import com.example.bloodpressurerecord.domain.time.EpochMillisRange
import com.example.bloodpressurerecord.domain.time.toEpochMillisRange
import com.example.bloodpressurerecord.domain.time.toLocalDate
import com.example.bloodpressurerecord.ui.common.CategoryPresentation
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Immutable
sealed interface RecentHistoryListItem {
    val itemKey: String

    @Immutable
    data class DateHeader(
        val date: LocalDate,
        val formattedTitle: String
    ) : RecentHistoryListItem {
        override val itemKey: String get() = "date-$date"
    }

    @Immutable
    data class SessionRow(
        val session: HistorySessionItemUi
    ) : RecentHistoryListItem {
        override val itemKey: String get() = session.id
    }
}

@Immutable
data class HistoryUiState(
    val viewMode: HistoryViewMode = HistoryViewMode.CALENDAR,
    val recentPeriod: RecentPeriod = RecentPeriod.THIS_WEEK,
    val displayedMonth: YearMonth = YearMonth.now(),
    val selectedDate: LocalDate? = null,
    val monthState: CalendarLoadingState = CalendarLoadingState.LOADING,
    val dayState: CalendarLoadingState = CalendarLoadingState.CONTENT,
    val daySummaries: Map<LocalDate, CalendarDaySummary> = emptyMap(),
    val targetSystolic: Int? = null,
    val targetDiastolic: Int? = null,
    val selectedDayRecords: List<HistorySessionItemUi> = emptyList(),
    val selectedDayAverageSystolic: Int? = null,
    val selectedDayAverageDiastolic: Int? = null,
    val recentState: CalendarLoadingState = CalendarLoadingState.LOADING,
    val recentRecords: List<HistorySessionItemUi> = emptyList(),
    val recentGroupedItems: List<RecentHistoryListItem> = emptyList(),
    val recentSummary: RecentSummary? = null,
    val recentError: String? = null,
    val monthError: String? = null,
    val dayError: String? = null,
    val today: LocalDate = LocalDate.now()
) {
    val monthHasRecords: Boolean get() = daySummaries.isNotEmpty()
}

@Immutable
data class HistorySessionItemUi(
    val id: String,
    val measuredAt: Long,
    val measuredDate: LocalDate,
    val measuredAtText: String,
    val avgBloodPressureText: String,
    val avgPulseText: String,
    val scene: String,
    val category: String,
    val categoryText: String,
    val noteSummary: String,
    val containsHighRiskReading: Boolean
)

@Immutable
data class RecentSummary(
    val startDate: LocalDate,
    val endDateInclusive: LocalDate,
    val recordCount: Int,
    val averageSystolic: Int?,
    val averageDiastolic: Int?,
    val averagePulse: Int?,
    val highRiskCount: Int
)

internal sealed interface HistoryLocation {
    data object Idle : HistoryLocation
    data object Loading : HistoryLocation
    data object Unavailable : HistoryLocation
    data class Pending(val sessionId: String, val date: LocalDate) : HistoryLocation
}

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryViewModel(
    private val repository: BloodPressureRepository,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val zoneProvider: () -> ZoneId = { zoneId },
    private val todayProvider: () -> LocalDate = { LocalDate.now(zoneProvider()) },
    todayTicks: Flow<LocalDate> = flow { emit(todayProvider()) },
    settingsRepository: SettingsRepository? = null,
    timeChangeSignal: Flow<Unit> = emptyFlow(),
    computeContext: CoroutineContext = Dispatchers.Default
) : ViewModel() {
    private val activeZoneFlow: Flow<ZoneId> = timeChangeSignal
        .onStart { emit(Unit) }
        .map { zoneProvider() }
        .distinctUntilChanged()
    private val currentDate = todayTicks.stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000), todayProvider()
    )
    private val targetPressure = settingsRepository?.observeSettings()
        ?.map { it.userProfile.targetSystolic to it.userProfile.targetDiastolic }
        ?.distinctUntilChanged()
        ?: flowOf(null to null)
    private val viewMode = MutableStateFlow(
        savedStateHandle.get<String>(KEY_VIEW_MODE)
            ?.let { runCatching { HistoryViewMode.valueOf(it) }.getOrNull() }
            ?: HistoryViewMode.CALENDAR
    )
    private val recentPeriod = MutableStateFlow(
        savedStateHandle.get<String>(KEY_RECENT_PERIOD)
            ?.let { runCatching { RecentPeriod.valueOf(it) }.getOrNull() }
            ?: RecentPeriod.THIS_WEEK
    )
    private val displayedMonth = MutableStateFlow(
        savedStateHandle.get<String>(KEY_MONTH)?.let(YearMonth::parse)
            ?: YearMonth.from(todayProvider())
    )
    private val selectedDate = MutableStateFlow(
        if (savedStateHandle.contains(KEY_SELECTED_DATE)) {
            savedStateHandle.get<String>(KEY_SELECTED_DATE)?.let(LocalDate::parse)
        } else {
            todayProvider()
        }
    )
    private val monthRefresh = MutableStateFlow(0)
    private val dayLimit = MutableStateFlow(50)
    private val dayRefresh = MutableStateFlow(0)
    private val recentLimit = MutableStateFlow(50)
    private val recentRefresh = MutableStateFlow(0)
    private var pendingRequestedDate: LocalDate? = null
    private val locationSessionId = savedStateHandle.get<String>("sessionId")
        ?.takeUnless { savedStateHandle.get<Boolean>(KEY_LOCATION_CANCELLED) == true }
    private val mutableLocation = MutableStateFlow<HistoryLocation>(
        if (locationSessionId == null) HistoryLocation.Idle else HistoryLocation.Loading
    )
    internal val location: StateFlow<HistoryLocation> = mutableLocation

    private val monthResult: Flow<MonthResult> = combine(
        displayedMonth,
        monthRefresh,
        activeZoneFlow
    ) { month, _, activeZone -> month to activeZone }.flatMapLatest { (month, activeZone) ->
        val range = month.toEpochMillisRange(activeZone)
        val projected = repository.observeCalendarDays(
            month.atDay(1).toEpochDay(), month.atEndOfMonth().toEpochDay(), activeZone
        )?.map { days ->
            MonthResult(month, days.associate { day ->
                val date = LocalDate.ofEpochDay(day.epochDay)
                date to CalendarDaySummary(
                    date = date, recordCount = day.sessionCount,
                    containsHighRisk = day.containsHighRiskReading, hasNote = day.hasNote,
                    averageSystolic = day.averageSystolic, averageDiastolic = day.averageDiastolic,
                    category = BloodPressureRules.category(day.averageSystolic, day.averageDiastolic)
                )
            })
        }
        (projected ?: repository.observeSessionSummariesInRange(range.startInclusive, range.endExclusive)
            .map { sessions ->
                val summaries = sessions.groupBy { it.measuredAt.toLocalDate(activeZone) }
                    .mapValues { (date, values) ->
                        var sumSys = 0
                        var sumDia = 0
                        var highRisk = false
                        var hasNote = false
                        for (i in values.indices) {
                            val v = values[i]
                            sumSys += v.avgSystolic
                            sumDia += v.avgDiastolic
                            if (v.containsHighRiskReading) highRisk = true
                            if (!v.noteSummary.isNullOrBlank()) hasNote = true
                        }
                        val avgSystolic = (sumSys.toDouble() / values.size).roundToInt()
                        val avgDiastolic = (sumDia.toDouble() / values.size).roundToInt()
                        CalendarDaySummary(
                            date = date,
                            recordCount = values.size,
                            containsHighRisk = highRisk,
                            hasNote = hasNote,
                            averageSystolic = avgSystolic,
                            averageDiastolic = avgDiastolic,
                            category = BloodPressureRules.category(avgSystolic, avgDiastolic)
                        )
                    }
                MonthResult(month = month, summaries = summaries)
            })
            .flowOn(computeContext)
            .catch {
                emit(MonthResult(month = month, error = "无法加载本月记录，请重试。"))
            }
    }

    private val dayResult: Flow<DayResult> = combine(
        selectedDate,
        dayRefresh,
        activeZoneFlow
    ) { date, _, activeZone -> date to activeZone }.flatMapLatest { (date, activeZone) ->
        if (date == null) {
            flowOf(DayResult(date = null))
        } else {
            val range = date.toEpochMillisRange(activeZone)
            dayLimit.flatMapLatest { limit ->
                repository.observeRecentSessions(range.startInclusive, range.endExclusive, limit)
            }
                .map { records ->
                    val sorted = records.sortedWith(
                        compareByDescending<SessionSummary> { it.measuredAt }.thenBy { it.id }
                    )
                    var sumSys = 0
                    var sumDia = 0
                    val uiItems = ArrayList<HistorySessionItemUi>(sorted.size)
                    for (i in sorted.indices) {
                        val rec = sorted[i]
                        sumSys += rec.avgSystolic
                        sumDia += rec.avgDiastolic
                        uiItems.add(toItem(rec, activeZone))
                    }
                    DayResult(
                        date = date,
                        items = uiItems,
                        avgSystolic = if (sorted.isNotEmpty()) (sumSys.toDouble() / sorted.size).roundToInt() else null,
                        avgDiastolic = if (sorted.isNotEmpty()) (sumDia.toDouble() / sorted.size).roundToInt() else null
                    )
                }
                .flowOn(computeContext)
                .catch {
                    emit(DayResult(date = date, error = "无法加载当天记录，请重试。"))
                }
        }
    }

    // “本周 / 本月”的边界跟随日期流与系统时区重算；在日历模式下仅维持轻量统计，不加载或映射全量近期列表行。
    private val recentResult: Flow<RecentResult> = combine(
        viewMode,
        recentPeriod,
        recentRefresh,
        currentDate,
        activeZoneFlow
    ) { mode, period, refresh, today, activeZone -> RecentQuery(mode, period, today, activeZone, refresh) }
        .distinctUntilChanged()
        .flatMapLatest { query ->
            val range = HistoryDateRanges.recent(query.period, query.today, query.zone)
            val recordsFlow = if (query.mode == HistoryViewMode.RECENT) {
                recentLimit.flatMapLatest { limit ->
                    repository.observeRecentSessions(range.startInclusive, range.endExclusive, limit)
                }
            } else {
                flowOf(emptyList())
            }
            combine(
                recordsFlow,
                repository.observePeriodStatistics(range.startInclusive, range.endExclusive)
            ) { records, statistics ->
                val sorted = if (records.size > 1) {
                    records.sortedWith(compareByDescending<SessionSummary> { it.measuredAt }.thenBy { it.id })
                } else records
                val uiItems = ArrayList<HistorySessionItemUi>(sorted.size)
                val grouped = ArrayList<RecentHistoryListItem>(sorted.size + 16)
                var lastDate: LocalDate? = null
                for (i in sorted.indices) {
                    val ui = toItem(sorted[i], query.zone)
                    uiItems.add(ui)
                    if (ui.measuredDate != lastDate) {
                        lastDate = ui.measuredDate
                        grouped.add(
                            RecentHistoryListItem.DateHeader(
                                date = ui.measuredDate,
                                formattedTitle = ui.measuredDate.format(DateHeaderFormatter)
                            )
                        )
                    }
                    grouped.add(RecentHistoryListItem.SessionRow(ui))
                }
                RecentResult(
                    period = query.period,
                    range = range,
                    zone = query.zone,
                    items = uiItems,
                    groupedItems = grouped,
                    statistics = statistics
                )
            }.flowOn(computeContext).catch {
                emit(
                    RecentResult(
                        period = query.period,
                        range = range,
                        zone = query.zone,
                        error = "无法加载近期记录，请重试。"
                    )
                )
            }
        }

    private val calendarStateParts = combine(
        displayedMonth,
        selectedDate,
        monthResult,
        dayResult
    ) { month, selected, monthData, dayData ->
        CalendarStateParts(month, selected, monthData, dayData)
    }

    val uiState: StateFlow<HistoryUiState> = combine(
        viewMode,
        recentPeriod,
        calendarStateParts,
        recentResult,
        combine(targetPressure, currentDate, ::Pair)
    ) { mode, period, calendar, recentData, (targets, today) ->
        val month = calendar.month
        val selected = calendar.selected
        val monthData = calendar.monthData
        val dayData = calendar.dayData
        val monthMatches = monthData.month == month
        val dayMatches = dayData.date == selected
        val selectedSummary = if (monthMatches) monthData.summaries[selected] else null
        val recentMatches = recentData.period == period
        val activeZone = recentData.zone ?: zoneProvider()
        HistoryUiState(
            viewMode = mode,
            recentPeriod = period,
            displayedMonth = month,
            selectedDate = selected,
            monthState = if (!monthMatches) {
                CalendarLoadingState.LOADING
            } else if (monthData.error == null) {
                CalendarLoadingState.CONTENT
            } else {
                CalendarLoadingState.ERROR
            },
            dayState = if (!dayMatches) {
                CalendarLoadingState.LOADING
            } else if (dayData.error == null) {
                CalendarLoadingState.CONTENT
            } else {
                CalendarLoadingState.ERROR
            },
            daySummaries = if (monthMatches) monthData.summaries else emptyMap(),
            targetSystolic = targets.first,
            targetDiastolic = targets.second,
            selectedDayRecords = if (dayMatches) dayData.items else emptyList(),
            selectedDayAverageSystolic = if (dayMatches) selectedSummary?.averageSystolic ?: dayData.avgSystolic else null,
            selectedDayAverageDiastolic = if (dayMatches) selectedSummary?.averageDiastolic ?: dayData.avgDiastolic else null,
            recentState = if (!recentMatches) {
                CalendarLoadingState.LOADING
            } else if (recentData.error == null) {
                CalendarLoadingState.CONTENT
            } else {
                CalendarLoadingState.ERROR
            },
            recentRecords = if (recentMatches) recentData.items else emptyList(),
            recentGroupedItems = if (recentMatches) recentData.groupedItems else emptyList(),
            recentSummary = if (recentMatches && recentData.error == null) {
                recentData.toSummary(activeZone)
            } else {
                null
            },
            recentError = recentData.error,
            monthError = monthData.error,
            dayError = dayData.error,
            today = today
        )
    }.onEach { state ->
        if (state.monthState != CalendarLoadingState.CONTENT) return@onEach
        pendingRequestedDate?.let { requested ->
            pendingRequestedDate = null
            if (!requested.isAfter(state.today) && YearMonth.from(requested) == state.displayedMonth) {
                setSelectedDate(requested)
            } else {
                setSelectedDate(null)
            }
            return@onEach
        }
        if (state.selectedDate != null &&
            (YearMonth.from(state.selectedDate) != state.displayedMonth ||
                (state.selectedDate.isAfter(state.today) &&
                    state.selectedDate.toString() != savedStateHandle.get<String>(KEY_LOCATION_DATE)))) {
            setSelectedDate(null)
        }
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        HistoryUiState(
            viewMode = viewMode.value,
            recentPeriod = recentPeriod.value,
            displayedMonth = displayedMonth.value,
            selectedDate = selectedDate.value,
            today = currentDate.value
        )
    )

    private val locationJob = locationSessionId?.let { sessionId ->
        viewModelScope.launch {
            combine(
                flow { emitAll(repository.observeSession(sessionId)) },
                activeZoneFlow
            ) { session, activeZone -> session?.measuredAt?.toLocalDate(activeZone) }
                .distinctUntilChanged()
                .catch { emit(null) }
                .collect { date ->
                    if (date == null) {
                        savedStateHandle.remove<String>(KEY_LOCATION_DATE)
                        mutableLocation.value = HistoryLocation.Unavailable
                        return@collect
                    }
                    if (date.toString() != savedStateHandle.get<String>(KEY_LOCATION_DATE)) {
                        setViewMode(HistoryViewMode.CALENDAR)
                        showMonth(YearMonth.from(date))
                        savedStateHandle[KEY_LOCATION_DATE] = date.toString()
                        savedStateHandle[KEY_LOCATION_CONSUMED] = false
                        setSelectedDate(date)
                    }
                    mutableLocation.value =
                        if (savedStateHandle.get<Boolean>(KEY_LOCATION_CONSUMED) == true) {
                            HistoryLocation.Idle
                        } else {
                            HistoryLocation.Pending(sessionId, date)
                        }
                }
        }
    }

    internal fun finishLocation(target: HistoryLocation.Pending, found: Boolean): Boolean {
        if (mutableLocation.value != target) return false
        savedStateHandle[KEY_LOCATION_CONSUMED] = found
        mutableLocation.value = if (found) HistoryLocation.Idle else HistoryLocation.Unavailable
        return true
    }

    internal fun cancelLocation() {
        if (locationJob != null) {
            savedStateHandle[KEY_LOCATION_CANCELLED] = true
            locationJob.cancel()
            mutableLocation.value = HistoryLocation.Idle
        }
    }

    fun setViewMode(mode: HistoryViewMode) {
        viewMode.value = mode
        savedStateHandle[KEY_VIEW_MODE] = mode.name
    }

    fun loadMoreRecent(displayed: Int) {
        if (displayed == recentLimit.value) recentLimit.value = nextWindowSize(displayed)
    }

    fun setRecentPeriod(period: RecentPeriod) {
        if (period != recentPeriod.value) recentLimit.value = 50
        recentPeriod.value = period
        savedStateHandle[KEY_RECENT_PERIOD] = period.name
    }

    fun showPreviousMonth() = showMonth(displayedMonth.value.minusMonths(1))

    fun showNextMonth() = showMonth(displayedMonth.value.plusMonths(1))

    fun showMonth(month: YearMonth) {
        displayedMonth.value = month
        savedStateHandle[KEY_MONTH] = month.toString()
        val selected = selectedDate.value
        if (selected != null && YearMonth.from(selected) != month) {
            selectDate(null)
        }
    }

    fun openDateWhenAvailable(date: LocalDate) {
        setViewMode(HistoryViewMode.CALENDAR)
        pendingRequestedDate = date
        showMonth(YearMonth.from(date))
        if (uiState.value.displayedMonth == YearMonth.from(date) &&
            uiState.value.daySummaries.containsKey(date)
        ) {
            pendingRequestedDate = null
            selectDate(date)
        }
    }

    fun selectDate(date: LocalDate?) {
        if (date != null) {
            if (YearMonth.from(date) != displayedMonth.value) return
            if (date.isAfter(currentDate.value)) return
        }
        setSelectedDate(date)
    }

    fun retryMonth() {
        monthRefresh.value += 1
    }

    fun retryDay() {
        dayRefresh.value += 1
    }

    fun retryRecent() {
        recentRefresh.value += 1
    }

    fun loadMoreDay(displayed: Int) {
        if (displayed == dayLimit.value) dayLimit.value = nextWindowSize(displayed)
    }

    private fun setSelectedDate(date: LocalDate?) {
        if (date != selectedDate.value) dayLimit.value = 50
        selectedDate.value = date
        savedStateHandle[KEY_SELECTED_DATE] = date?.toString()
    }

    private fun toItem(record: SessionSummary, activeZone: ZoneId = zoneProvider()): HistorySessionItemUi {
        val zdt = Instant.ofEpochMilli(record.measuredAt).atZone(activeZone)
        val hour = zdt.hour
        val minute = zdt.minute
        val timeText = buildString(5) {
            if (hour < 10) append('0')
            append(hour)
            append(':')
            if (minute < 10) append('0')
            append(minute)
        }
        return HistorySessionItemUi(
            id = record.id,
            measuredAt = record.measuredAt,
            measuredDate = zdt.toLocalDate(),
            measuredAtText = timeText,
            avgBloodPressureText = "${record.avgSystolic}/${record.avgDiastolic}",
            avgPulseText = record.avgPulse?.toString() ?: "—",
            scene = record.scene,
            category = record.category,
            categoryText = CategoryPresentation.label(record.category),
            noteSummary = record.noteSummary?.takeIf { it.isNotBlank() } ?: NO_NOTE_TEXT,
            containsHighRiskReading = record.containsHighRiskReading
        )
    }

    private data class MonthResult(
        val month: YearMonth? = null,
        val summaries: Map<LocalDate, CalendarDaySummary> = emptyMap(),
        val error: String? = null
    )

    private data class DayResult(
        val date: LocalDate? = null,
        val items: List<HistorySessionItemUi> = emptyList(),
        val avgSystolic: Int? = null,
        val avgDiastolic: Int? = null,
        val error: String? = null
    )

    private data class RecentQuery(
        val mode: HistoryViewMode,
        val period: RecentPeriod,
        val today: LocalDate,
        val zone: ZoneId,
        val refresh: Int
    )

    private data class RecentResult(
        val period: RecentPeriod? = null,
        val range: EpochMillisRange? = null,
        val zone: ZoneId? = null,
        val items: List<HistorySessionItemUi> = emptyList(),
        val groupedItems: List<RecentHistoryListItem> = emptyList(),
        val statistics: PeriodStatistics = PeriodStatistics(),
        val error: String? = null
    ) {
        fun toSummary(zoneId: ZoneId): RecentSummary? {
            val currentRange = range ?: return null
            return RecentSummary(
                startDate = currentRange.startInclusive.toLocalDate(zoneId),
                endDateInclusive = (currentRange.endExclusive - 1L).toLocalDate(zoneId),
                recordCount = statistics.recordCount,
                averageSystolic = statistics.averageSystolic?.roundToInt(),
                averageDiastolic = statistics.averageDiastolic?.roundToInt(),
                averagePulse = statistics.averagePulse?.roundToInt(),
                highRiskCount = statistics.highRiskCount
            )
        }
    }

    private data class CalendarStateParts(
        val month: YearMonth,
        val selected: LocalDate?,
        val monthData: MonthResult,
        val dayData: DayResult
    )

    companion object {
        const val NO_NOTE_TEXT = "无备注"
        private val DateHeaderFormatter = DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA)
        private const val KEY_VIEW_MODE = "history.viewMode"
        private const val KEY_RECENT_PERIOD = "history.recentPeriod"
        private const val KEY_MONTH = "history.displayedMonth"
        private const val KEY_SELECTED_DATE = "history.selectedDate"
        private const val KEY_LOCATION_DATE = "history.locationDate"
        private const val KEY_LOCATION_CONSUMED = "history.locationConsumed"
        private const val KEY_LOCATION_CANCELLED = "history.locationCancelled"
    }
}

enum class TrendMetricType { SYSTOLIC, DIASTOLIC, BOTH }

// Requery the complete visible prefix on invalidation. Doubling bounds cumulative
// work while keeping edits, deletions and equal timestamps consistent across pages.
internal fun nextWindowSize(size: Int): Int = (size.toLong() * 2).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
