package com.example.bloodpressurerecord.ui.home

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.bloodpressurerecord.R
import com.example.bloodpressurerecord.data.repository.BloodPressureRepository
import com.example.bloodpressurerecord.data.repository.BpZoneConfigRepository
import com.example.bloodpressurerecord.data.repository.LatestSessionSummary
import com.example.bloodpressurerecord.data.repository.MedicationRepository
import com.example.bloodpressurerecord.data.repository.MedicationSlot
import com.example.bloodpressurerecord.data.repository.PeriodStatistics
import com.example.bloodpressurerecord.data.repository.SessionRecord
import com.example.bloodpressurerecord.data.repository.SessionSummary
import com.example.bloodpressurerecord.data.repository.SettingsBundle
import com.example.bloodpressurerecord.data.repository.SettingsRepository
import com.example.bloodpressurerecord.domain.calculator.LocateBpZoneUseCase
import com.example.bloodpressurerecord.domain.calculator.SessionStatisticsCalculator
import com.example.bloodpressurerecord.domain.model.BpZone
import com.example.bloodpressurerecord.domain.model.BpZoneConfig
import com.example.bloodpressurerecord.domain.time.naturalWeekDates
import com.example.bloodpressurerecord.domain.time.toEpochMillisRange
import com.example.bloodpressurerecord.domain.time.toLocalDate
import com.example.bloodpressurerecord.domain.time.weekStartMonday
import java.time.LocalDate
import java.time.ZoneId
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

@Immutable
data class DashboardUiState(
    val today: LocalDate = LocalDate.now(),
    val latest: LatestSessionSummary? = null,
    val latestSession: SessionRecord? = null,
    /** 与 latest 使用同一份读数和目标配置快照，避免色条与大数字不一致。 */
    val bpRange: BpRangeUiState = BpRangeUiState.Empty,
    val todayMorning: SessionSummary? = null,
    val todayEvening: SessionSummary? = null,
    val todayMorningCount: Int = 0,
    val todayEveningCount: Int = 0,
    val todayMorningHighRisk: Boolean = false,
    val todayEveningHighRisk: Boolean = false,
    /** 今日凌晨（00:00–04:59）与午后（12:00–17:59）记录，与趋势/报告早晚口径严格一致。 */
    val todayOtherSessions: List<SessionSummary> = emptyList(),
    /** 自然周（周一→周日，固定 7 天）的每日均值与打卡状态。 */
    val week: List<DashboardWeekDay> = emptyList(),
    /** 本自然周（周一至今）所有记录的收缩压平均值，与历史页「本周」口径一致。 */
    val weekAverageSystolic: Int? = null,
    /** 本自然周（周一至今）所有记录的舒张压平均值，与历史页「本周」口径一致。 */
    val weekAverageDiastolic: Int? = null,
    /** 本自然周内包含高风险读数的测量次数。 */
    val weekHighRiskCount: Int = 0,
    /** 正常区间参考上界（跟随 BpZoneConfig，默认 120/80）。 */
    val normalSystolicCut: Int = BpZoneConfig.Default.sys.cuts.normal,
    val normalDiastolicCut: Int = BpZoneConfig.Default.dia.cuts.normal,
    /** 用户是否已自定义首页四色条个人参考区间（用于首页显式标明「已自定义」）。 */
    val isCustomBpZone: Boolean = false,
    val userName: String? = null,
    val showTrendChart: Boolean = true,
    val showBuddy: Boolean = true,
    val todayCount: Int = 0,
    val todayAverageSystolic: Int? = null,
    val todayAverageDiastolic: Int? = null,
    /** 从今天（今天没记录则从昨天）往前连续有记录的天数。 */
    val streakDays: Int = 0,
    /** 连续天数达到 365 天统计窗口上限时为 true（UI 显示 365+ 天）。 */
    val streakCapped: Boolean = false,
    /** 今日服药打卡行（按时间升序）。 */
    val medicationSlots: List<MedicationSlot> = emptyList(),
    /** 正在写入的时间点；UI 应暂时禁用对应复选框，避免快速点击产生竞态。 */
    val pendingMedicationTimeIds: Set<Long> = emptySet(),
    val loading: Boolean = true
)

@Immutable
data class DashboardWeekDay(
    val date: LocalDate,
    val averageSystolic: Int? = null,
    val averageDiastolic: Int? = null,
    val sessionCount: Int = 0,
    val containsHighRiskReading: Boolean = false,
    val recorded: Boolean = false
) {
    val hasReadings: Boolean
        get() = averageSystolic != null && averageDiastolic != null
}

@Immutable
data class MedicationFeedback(
    val slot: MedicationSlot,
    val taken: Boolean,
    val success: Boolean,
    val date: LocalDate,
    val sequence: Long
)

private data class ComputedMeasurements(
    val latest: LatestSessionSummary?,
    val latestSession: SessionRecord?,
    val bpRange: BpRangeUiState,
    val normalSystolicCut: Int,
    val normalDiastolicCut: Int,
    val isCustomBpZone: Boolean,
    val todayMorning: SessionSummary?,
    val todayEvening: SessionSummary?,
    val todayMorningCount: Int,
    val todayEveningCount: Int,
    val todayMorningHighRisk: Boolean,
    val todayEveningHighRisk: Boolean,
    val todayOtherSessions: List<SessionSummary>,
    val week: List<DashboardWeekDay>,
    val weekAverageSystolic: Int?,
    val weekAverageDiastolic: Int?,
    val weekHighRiskCount: Int,
    val todayCount: Int,
    val todayAverageSystolic: Int?,
    val todayAverageDiastolic: Int?,
    val streakDays: Int,
    val streakCapped: Boolean
)

private data class DashboardSettingsSlice(
    val userName: String? = null,
    val showTrendChart: Boolean = true,
    val showBuddy: Boolean = true
)

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModel(
    repository: BloodPressureRepository,
    private val medicationRepository: MedicationRepository? = null,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    todayTicks: Flow<LocalDate> = flow { emit(LocalDate.now(zoneId)) },
    private val settingsRepository: SettingsRepository? = null,
    zoneConfigRepository: BpZoneConfigRepository? = null,
    private val zoneProvider: () -> ZoneId = { zoneId },
    timeChangeSignal: Flow<Unit> = emptyFlow(),
    computeContext: CoroutineContext = Dispatchers.Default
) : ViewModel() {
    private val pendingMedicationCounts = MutableStateFlow<Map<Long, Int>>(emptyMap())
    private val medicationFeedbackEvents = MutableSharedFlow<MedicationFeedback>(extraBufferCapacity = 4)
    val medicationFeedback = medicationFeedbackEvents.asSharedFlow()
    private val medicationToggleMutex = Mutex()
    private var nextMedicationToggleSequence = 0L
    private val latestMedicationToggle = mutableMapOf<Long, Long>()
    private val locateBpZone = LocateBpZoneUseCase()
    private val activeZoneFlow = timeChangeSignal
        .onStart { emit(Unit) }
        .map { zoneProvider() }
        .distinctUntilChanged()
    // 共享仓库的真实发射，不能让 StateFlow 的占位初值提前驱动首页展示。
    private val zoneConfigFlow =
        (zoneConfigRepository?.observeConfig() ?: flowOf(BpZoneConfig.Default))
            .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    /** 公开配置状态的初值用于类型契约；首页等待 zoneConfigFlow 的真实配置。 */
    val zoneConfig: StateFlow<BpZoneConfig> = zoneConfigFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BpZoneConfig.Default)

    // “今日”范围跟随日期流与系统时区重算，跨零点或切换时区后自动切换到新范围。
    val uiState: StateFlow<DashboardUiState> = combine(
        todayTicks.distinctUntilChanged(),
        activeZoneFlow
    ) { today, activeZone -> today to activeZone }
        .distinctUntilChanged()
        .flatMapLatest { (today, activeZone) ->
            val todayRange = today.toEpochMillisRange(activeZone)
            val streakStart = today.minusDays(STREAK_WINDOW_DAYS)
                .atStartOfDay(activeZone).toInstant().toEpochMilli()
            // 「这一周」固定为自然周（周一→周日），查询范围与展示的 7 天完全一致。
            val weekStartDate = weekStartMonday(today)
            val weekStart = weekStartDate.atStartOfDay(activeZone).toInstant().toEpochMilli()
            val latestWithDetail: Flow<Pair<LatestSessionSummary?, SessionRecord?>> =
                repository.observeLatestSessionSummary()
                .flatMapLatest { latest ->
                    if (latest == null) flowOf(null to null)
                    else repository.observeSession(latest.id).map { latest to it }
                }
            val computedMeasurements: Flow<ComputedMeasurements> = combine(
                latestWithDetail,
                zoneConfigFlow,
                repository.observePeriodStatistics(todayRange.startInclusive, todayRange.endExclusive),
                repository.observeRecordedDates(streakStart, todayRange.endExclusive, activeZone)
                    .distinctUntilChanged(),
                repository.observeSessionSummariesInRange(weekStart, todayRange.endExclusive)
            ) { latestPair, config, todayStatistics, recordedDates, weekSummaries ->
                val weekByDate = weekSummaries.groupBy { it.measuredAt.toLocalDate(activeZone) }
                val todaySessions = weekByDate[today].orEmpty().sortedBy { it.measuredAt }
                val streak = streakDays(today, recordedDates)
                val todayMorningSessions = todaySessions.filter {
                    SessionStatisticsCalculator.isMorning(it.measuredAt, activeZone)
                }
                val todayEveningSessions = todaySessions.filter {
                    SessionStatisticsCalculator.isEvening(it.measuredAt, activeZone)
                }
                val todayOther = todaySessions.filter {
                    !SessionStatisticsCalculator.isMorning(it.measuredAt, activeZone) &&
                        !SessionStatisticsCalculator.isEvening(it.measuredAt, activeZone)
                }
                val weekAverageSystolic = weekSummaries
                    .takeIf { it.isNotEmpty() }
                    ?.map { it.avgSystolic }
                    ?.average()
                    ?.roundToInt()
                val weekAverageDiastolic = weekSummaries
                    .takeIf { it.isNotEmpty() }
                    ?.map { it.avgDiastolic }
                    ?.average()
                    ?.roundToInt()
                val weekHighRiskCount = weekSummaries.count { it.containsHighRiskReading }
                ComputedMeasurements(
                    latest = latestPair.first,
                    latestSession = latestPair.second,
                    bpRange = buildBpRangeState(latestPair.first, config),
                    normalSystolicCut = config.sys.cuts.normal,
                    normalDiastolicCut = config.dia.cuts.normal,
                    isCustomBpZone = config != BpZoneConfig.Default,
                    todayMorning = todayMorningSessions.lastOrNull(),
                    todayEvening = todayEveningSessions.lastOrNull(),
                    todayMorningCount = todayMorningSessions.size,
                    todayEveningCount = todayEveningSessions.size,
                    todayMorningHighRisk = todayMorningSessions.any { it.containsHighRiskReading },
                    todayEveningHighRisk = todayEveningSessions.any { it.containsHighRiskReading },
                    todayOtherSessions = todayOther,
                    week = naturalWeekDates(today).map { date ->
                        val sessions = weekByDate[date].orEmpty()
                        DashboardWeekDay(
                            date = date,
                            averageSystolic = sessions.takeIf { it.isNotEmpty() }
                                ?.map { it.avgSystolic }?.average()?.roundToInt(),
                            averageDiastolic = sessions.takeIf { it.isNotEmpty() }
                                ?.map { it.avgDiastolic }?.average()?.roundToInt(),
                            sessionCount = sessions.size,
                            containsHighRiskReading = sessions.any { it.containsHighRiskReading },
                            recorded = date in recordedDates
                        )
                    },
                    weekAverageSystolic = weekAverageSystolic,
                    weekAverageDiastolic = weekAverageDiastolic,
                    weekHighRiskCount = weekHighRiskCount,
                    todayCount = todayStatistics.recordCount,
                    todayAverageSystolic = todayStatistics.averageSystolic?.roundToInt(),
                    todayAverageDiastolic = todayStatistics.averageDiastolic?.roundToInt(),
                    streakDays = streak,
                    streakCapped = streak >= STREAK_WINDOW_DAYS.toInt()
                )
            }.flowOn(computeContext)
            val dashboardSettings: Flow<DashboardSettingsSlice> =
                (settingsRepository?.observeSettings() ?: flowOf(SettingsBundle()))
                    .map { settings ->
                        DashboardSettingsSlice(
                            userName = settings.userProfile.name?.trim()?.takeIf { it.isNotEmpty() },
                            showTrendChart = settings.appSettings.showTrendChart,
                            showBuddy = settings.appSettings.showBuddy
                        )
                    }
                    .distinctUntilChanged()
            combine(
                computedMeasurements,
                medicationRepository?.observeSlotsForDay(today) ?: flowOf(emptyList<MedicationSlot>()),
                dashboardSettings
            ) { measurements, medicationSlots, settings ->
                DashboardUiState(
                    today = today,
                    latest = measurements.latest,
                    latestSession = measurements.latestSession,
                    bpRange = measurements.bpRange,
                    todayMorning = measurements.todayMorning,
                    todayEvening = measurements.todayEvening,
                    todayMorningCount = measurements.todayMorningCount,
                    todayEveningCount = measurements.todayEveningCount,
                    todayMorningHighRisk = measurements.todayMorningHighRisk,
                    todayEveningHighRisk = measurements.todayEveningHighRisk,
                    todayOtherSessions = measurements.todayOtherSessions,
                    week = measurements.week,
                    weekAverageSystolic = measurements.weekAverageSystolic,
                    weekAverageDiastolic = measurements.weekAverageDiastolic,
                    weekHighRiskCount = measurements.weekHighRiskCount,
                    normalSystolicCut = measurements.normalSystolicCut,
                    normalDiastolicCut = measurements.normalDiastolicCut,
                    isCustomBpZone = measurements.isCustomBpZone,
                    userName = settings.userName,
                    showTrendChart = settings.showTrendChart,
                    showBuddy = settings.showBuddy,
                    todayCount = measurements.todayCount,
                    todayAverageSystolic = measurements.todayAverageSystolic,
                    todayAverageDiastolic = measurements.todayAverageDiastolic,
                    streakDays = measurements.streakDays,
                    streakCapped = measurements.streakCapped,
                    medicationSlots = medicationSlots,
                    loading = false
                )
            }
        }
        .combine(pendingMedicationCounts) { state, pendingCounts ->
            state.copy(pendingMedicationTimeIds = pendingCounts.keys)
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            DashboardUiState()
        )

    /** 独立订阅色条也会启动首页数据源，且与 uiState 共用最近读数订阅。 */
    val bpRangeState: StateFlow<BpRangeUiState> = uiState
        .map { it.bpRange }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BpRangeUiState.Empty)

    private fun buildBpRangeState(latest: LatestSessionSummary?, config: BpZoneConfig): BpRangeUiState {
        latest ?: return BpRangeUiState.Empty
        val position = locateBpZone(latest.avgSystolic, latest.avgDiastolic, config)
            ?: return BpRangeUiState.Empty
        val label = when (position.zone) {
            BpZone.LOW -> R.string.bp_zone_low
            BpZone.NORMAL -> R.string.bp_zone_normal
            BpZone.ELEVATED -> R.string.bp_zone_elevated
            BpZone.HIGH -> R.string.bp_zone_high
        }
        return BpRangeUiState.Ready(latest.avgSystolic, latest.avgDiastolic, position, label)
    }

    /** 勾选/取消勾选某个服药时间点的“已服”状态。 */
    fun toggleMedicationTaken(slot: MedicationSlot, taken: Boolean) {
        setMedicationTaken(slot, taken, LocalDate.now(zoneProvider()))
    }

    fun isMedicationFeedbackCurrent(feedback: MedicationFeedback): Boolean =
        feedback.date == LocalDate.now(zoneProvider()) &&
            latestMedicationToggle[feedback.slot.timeId] == feedback.sequence

    fun undoMedicationToggle(feedback: MedicationFeedback) {
        if (!isMedicationFeedbackCurrent(feedback)) return
        setMedicationTaken(feedback.slot, !feedback.taken, feedback.date, feedback)
    }

    private fun setMedicationTaken(
        slot: MedicationSlot,
        taken: Boolean,
        date: LocalDate,
        undo: MedicationFeedback? = null
    ) {
        val medRepo = medicationRepository ?: return
        val sequence = ++nextMedicationToggleSequence
        latestMedicationToggle[slot.timeId] = sequence
        pendingMedicationCounts.update { counts ->
            counts + (slot.timeId to ((counts[slot.timeId] ?: 0) + 1))
        }
        viewModelScope.launch {
            try {
                medicationToggleMutex.withLock {
                    if (undo != null) {
                        val currentSlot = medRepo.getSlotsForDay(date).firstOrNull {
                            it.timeId == slot.timeId && it.medicationId == slot.medicationId
                        }
                        if (currentSlot?.taken != undo.taken ||
                            date != LocalDate.now(zoneProvider()) ||
                            latestMedicationToggle[slot.timeId] != sequence
                        ) return@launch
                    }
                    medRepo.setTaken(slot.medicationId, slot.timeId, date, taken)
                }
                medicationFeedbackEvents.emit(MedicationFeedback(slot, taken, success = true, date, sequence))
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                medicationFeedbackEvents.emit(MedicationFeedback(slot, taken, success = false, date, sequence))
            } finally {
                pendingMedicationCounts.update { counts ->
                    val remaining = (counts[slot.timeId] ?: 1) - 1
                    if (remaining <= 0) counts - slot.timeId
                    else counts + (slot.timeId to remaining)
                }
            }
        }
    }

    /** 今天有记录则从今天连续往前数；今天还没测则从昨天起算，避免早上被“清零”。 */
    private fun streakDays(today: LocalDate, recordedDates: Set<LocalDate>): Int {
        var cursor = if (today in recordedDates) today else today.minusDays(1)
        var streak = 0
        while (cursor in recordedDates && streak < STREAK_WINDOW_DAYS) {
            streak += 1
            cursor = cursor.minusDays(1)
        }
        return streak
    }

    companion object {
        private const val STREAK_WINDOW_DAYS = 365L
    }
}
