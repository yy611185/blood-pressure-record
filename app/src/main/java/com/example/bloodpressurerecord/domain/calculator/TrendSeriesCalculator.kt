package com.example.bloodpressurerecord.domain.calculator

import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.domain.model.TrendRecord
import com.example.bloodpressurerecord.domain.model.TrendSeries
import com.example.bloodpressurerecord.domain.model.TrendYAxis
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

object TrendSeriesCalculator {
    const val CHART_SAFE_MIN = 40
    /** 输入规则允许的最高收缩压；261–300 必须仍可在趋势图中看见。 */
    const val CHART_SAFE_MAX = 300
    /** Y 轴绝对上下界；图表自适应时不得越过，防止脏值把网格压扁。 */
    const val CHART_AXIS_MIN = 20
    const val CHART_AXIS_MAX = 320

    /** 舒张压的安全边界：输入规则允许 20–200。 */
    private const val DIASTOLIC_SAFE_MIN = 20
    private const val DIASTOLIC_SAFE_MAX = 200

    /** 固定参考线（收缩压 140 / 舒张压 90）。 */
    const val REFERENCE_SYSTOLIC = 140
    const val REFERENCE_DIASTOLIC = 90

    /** Y 轴目标主刻度间隔数（含上下边界，即约 5–6 条主网格）。 */
    private const val TARGET_TICK_INTERVALS = 5
    private val TICK_STEPS = intArrayOf(5, 10, 20, 25, 50, 100)

    fun rangeStart(range: TrendRange, nowMillis: Long, zoneId: ZoneId): Long {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zoneId).toLocalDate()
        return when (range) {
            TrendRange.DAYS_7 -> today.minusDays(6).atStartOfDay(zoneId).toInstant().toEpochMilli()
            TrendRange.DAYS_30 -> today.minusDays(29).atStartOfDay(zoneId).toInstant().toEpochMilli()
            TrendRange.DAYS_180 -> today.minusDays(179).atStartOfDay(zoneId).toInstant().toEpochMilli()
            TrendRange.DAYS_365 -> today.minusDays(364).atStartOfDay(zoneId).toInstant().toEpochMilli()
            TrendRange.ALL -> 0L
        }
    }

    internal fun filterAndSort(
        records: List<TrendRecord>,
        requestedStart: Long,
        latestAllowed: Long
    ): List<TrendRecord> {
        if (records.isEmpty()) return emptyList()
        val filtered = ArrayList<TrendRecord>(records.size)
        var alreadySorted = true
        var prevTimestamp = Long.MIN_VALUE
        for (i in records.indices) {
            val record = records[i]
            val ts = record.measuredAt
            if (ts in requestedStart..latestAllowed) {
                if (alreadySorted && filtered.isNotEmpty() &&
                    (ts < prevTimestamp || (ts == prevTimestamp && record.id < filtered.last().id))
                ) {
                    alreadySorted = false
                }
                prevTimestamp = ts
                filtered += record
            }
        }
        if (!alreadySorted) {
            filtered.sortWith(compareBy<TrendRecord> { it.measuredAt }.thenBy { it.id })
        }
        return filtered
    }

    fun build(
        records: List<TrendRecord>,
        range: TrendRange,
        nowMillis: Long,
        zoneId: ZoneId,
        targetSystolic: Int? = null,
        targetDiastolic: Int? = null
    ): TrendSeries {
        val requestedStart = rangeStart(range, nowMillis, zoneId)
        val latestAllowed = MeasurementTimestampValidator.latestAllowed(nowMillis)
        val sorted = filterAndSort(records, requestedStart, latestAllowed)

        val count = sorted.size
        val points = ArrayList<TrendPoint>(count)
        var sumSys = 0L
        var sumDia = 0L
        var sumPulse = 0L
        var pulseCount = 0

        var rawMin = minOf(REFERENCE_DIASTOLIC, REFERENCE_SYSTOLIC)
        var rawMax = maxOf(REFERENCE_DIASTOLIC, REFERENCE_SYSTOLIC)
        if (targetSystolic != null && targetSystolic in CHART_SAFE_MIN..CHART_SAFE_MAX) {
            if (targetSystolic < rawMin) rawMin = targetSystolic
            if (targetSystolic > rawMax) rawMax = targetSystolic
        }
        if (targetDiastolic != null && targetDiastolic in DIASTOLIC_SAFE_MIN..DIASTOLIC_SAFE_MAX) {
            if (targetDiastolic < rawMin) rawMin = targetDiastolic
            if (targetDiastolic > rawMax) rawMax = targetDiastolic
        }

        // 每个节点始终是一次 Session 已保存的代表值，不重新平均历史测量组。
        for (i in 0 until count) {
            val record = sorted[i]
            val sys = record.systolic
            val dia = record.diastolic
            sumSys += sys
            sumDia += dia
            val p = record.pulse
            if (p != null) {
                sumPulse += p
                pulseCount++
            }
            val safeSys = sys.coerceIn(CHART_SAFE_MIN, CHART_SAFE_MAX)
            val safeDia = dia.coerceIn(DIASTOLIC_SAFE_MIN, DIASTOLIC_SAFE_MAX)
            if (safeSys < rawMin) rawMin = safeSys
            if (safeSys > rawMax) rawMax = safeSys
            if (safeDia < rawMin) rawMin = safeDia
            if (safeDia > rawMax) rawMax = safeDia
            points += record.toRawPoint()
        }

        val firstMeasuredAt = if (count > 0) sorted[0].measuredAt else null
        val lastMeasuredAt = if (count > 0) sorted[count - 1].measuredAt else null
        val seriesStart = when {
            range != TrendRange.ALL -> requestedStart
            firstMeasuredAt != null -> firstMeasuredAt
            else -> Instant.ofEpochMilli(nowMillis)
                .atZone(zoneId)
                .toLocalDate()
                .minusDays(1)
                .atStartOfDay(zoneId)
                .toInstant()
                .toEpochMilli()
        }
        val seriesEnd = maxOf(nowMillis, lastMeasuredAt ?: nowMillis, seriesStart + 1L)

        return TrendSeries(
            range = range,
            points = points,
            rawRecordCount = count,
            averageSystolic = if (count > 0) (sumSys.toDouble() / count).roundToInt() else null,
            averageDiastolic = if (count > 0) (sumDia.toDouble() / count).roundToInt() else null,
            averagePulse = if (pulseCount > 0) (sumPulse.toDouble() / pulseCount).roundToInt() else null,
            yAxis = buildYAxisFromBounds(rawMin, rawMax),
            rangeStart = seriesStart,
            rangeEnd = seriesEnd,
            aggregation = TrendAggregation.RAW,
            windowStart = requestedStart,
            firstMeasuredAt = firstMeasuredAt,
            lastMeasuredAt = lastMeasuredAt
        )
    }

    /**
     * Y 轴：先把参考线与目标线纳入视野，再把上下界吸附到「漂亮刻度」网格，
     * 使网格线数量稳定在 5–7 条（旧的按 10 递增会画出十余条密集网格）。
     */
    fun calculateYAxis(
        points: List<TrendPoint>,
        targetSystolic: Int?,
        targetDiastolic: Int?
    ): TrendYAxis {
        var rawMin = minOf(REFERENCE_DIASTOLIC, REFERENCE_SYSTOLIC)
        var rawMax = maxOf(REFERENCE_DIASTOLIC, REFERENCE_SYSTOLIC)

        for (i in points.indices) {
            val point = points[i]
            // 仅把超出输入规则的历史脏值限制到合法边界；合法的 261–300 不再被旧的 260 上限吞掉。
            val s = point.systolic.coerceIn(CHART_SAFE_MIN, CHART_SAFE_MAX)
            val d = point.diastolic.coerceIn(DIASTOLIC_SAFE_MIN, DIASTOLIC_SAFE_MAX)
            val sMin = point.systolicMin.coerceIn(CHART_SAFE_MIN, CHART_SAFE_MAX)
            val sMax = point.systolicMax.coerceIn(CHART_SAFE_MIN, CHART_SAFE_MAX)
            val dMin = point.diastolicMin.coerceIn(DIASTOLIC_SAFE_MIN, DIASTOLIC_SAFE_MAX)
            val dMax = point.diastolicMax.coerceIn(DIASTOLIC_SAFE_MIN, DIASTOLIC_SAFE_MAX)

            if (s < rawMin) rawMin = s
            if (s > rawMax) rawMax = s
            if (d < rawMin) rawMin = d
            if (d > rawMax) rawMax = d
            if (sMin < rawMin) rawMin = sMin
            if (sMin > rawMax) rawMax = sMin
            if (sMax < rawMin) rawMin = sMax
            if (sMax > rawMax) rawMax = sMax
            if (dMin < rawMin) rawMin = dMin
            if (dMin > rawMax) rawMax = dMin
            if (dMax < rawMin) rawMin = dMax
            if (dMax > rawMax) rawMax = dMax
        }
        if (targetSystolic != null && targetSystolic in CHART_SAFE_MIN..CHART_SAFE_MAX) {
            if (targetSystolic < rawMin) rawMin = targetSystolic
            if (targetSystolic > rawMax) rawMax = targetSystolic
        }
        if (targetDiastolic != null && targetDiastolic in DIASTOLIC_SAFE_MIN..DIASTOLIC_SAFE_MAX) {
            if (targetDiastolic < rawMin) rawMin = targetDiastolic
            if (targetDiastolic > rawMax) rawMax = targetDiastolic
        }
        return buildYAxisFromBounds(rawMin, rawMax)
    }

    internal fun buildYAxisFromBounds(rawMin: Int, rawMax: Int): TrendYAxis {
        val tickStep = chooseTickStep(rawMin, rawMax)
        var min = (floor((rawMin - 10) / tickStep.toDouble()) * tickStep)
            .toInt()
            .coerceAtLeast(CHART_AXIS_MIN)
        var max = (ceil((rawMax + 10) / tickStep.toDouble()) * tickStep)
            .toInt()
            .coerceAtMost(CHART_AXIS_MAX)
        // 上下界吸附到同一刻度网格；极端安全边界由绘制层额外补画首尾刻度。
        val remainder = (max - min) % tickStep
        if (remainder != 0) {
            val expandedMax = max + (tickStep - remainder)
            if (expandedMax <= CHART_AXIS_MAX) {
                max = expandedMax
            } else {
                min = (min - remainder).coerceAtLeast(CHART_AXIS_MIN)
            }
        }
        if (max <= min) {
            max = (min + tickStep).coerceAtMost(CHART_AXIS_MAX)
        }

        return TrendYAxis(min = min, max = max, tickStep = tickStep)
    }

    private fun chooseTickStep(rawMin: Int, rawMax: Int): Int {
        val span = (rawMax - rawMin + 20).coerceAtLeast(10)
        // 以「约 5 个间隔」为目标；用相对偏差挑最接近的漂亮步长，
        // 避免固定网格导致 50、60 … 150 这类十余条密集网格。
        var bestStep = TICK_STEPS[0]
        var bestDiff = abs(span.toDouble() / bestStep - TARGET_TICK_INTERVALS)
        for (i in 1 until TICK_STEPS.size) {
            val step = TICK_STEPS[i]
            val diff = abs(span.toDouble() / step - TARGET_TICK_INTERVALS)
            if (diff < bestDiff) {
                bestDiff = diff
                bestStep = step
            }
        }
        return bestStep
    }

    /** 网格线的具体数值（含上下界），与 [TrendYAxis.tickStep] 保持一致。 */
    fun tickValues(yAxis: TrendYAxis): List<Int> {
        val step = yAxis.tickStep.coerceAtLeast(1)
        val first = ceil(yAxis.min / step.toDouble()).toInt() * step
        val values = ArrayList<Int>(TARGET_TICK_INTERVALS + 2)
        var value = first
        while (value <= yAxis.max) {
            values += value
            value += step
        }
        return values
    }

    private fun TrendRecord.toRawPoint(): TrendPoint {
        return TrendPoint(
            id = id,
            timestamp = measuredAt,
            intervalStart = measuredAt,
            intervalEndExclusive = measuredAt.saturatedPlusOne(),
            systolic = systolic,
            diastolic = diastolic,
            pulse = pulse,
            category = category,
            containsHighRiskReading = containsHighRiskReading,
            recordCount = 1,
            aggregation = TrendAggregation.RAW
        )
    }

    private fun Long.saturatedPlusOne(): Long {
        return if (this == Long.MAX_VALUE) Long.MAX_VALUE else this + 1L
    }
}
