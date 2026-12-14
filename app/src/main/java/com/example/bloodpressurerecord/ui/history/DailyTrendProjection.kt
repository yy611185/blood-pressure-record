package com.example.bloodpressurerecord.ui.history

import com.example.bloodpressurerecord.data.repository.DailyTrendSnapshot
import com.example.bloodpressurerecord.domain.calculator.BloodPressureRules
import com.example.bloodpressurerecord.domain.calculator.TrendAggregationCalculator
import com.example.bloodpressurerecord.domain.calculator.TrendSeriesCalculator
import com.example.bloodpressurerecord.domain.model.BloodPressureCategory
import com.example.bloodpressurerecord.domain.model.DayNightAverage
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.domain.model.TrendRecord
import com.example.bloodpressurerecord.domain.model.TrendSeries
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

internal data class DailyProjection(val series: TrendSeries, val insights: TrendInsights)

internal fun DailyTrendSnapshot.project(
    range: TrendRange, zone: ZoneId, targetSys: Int?, targetDia: Int?
): DailyProjection {
    smallWindow?.let { records ->
        val series = TrendAggregationCalculator.build(
            records, range, now, zone, TrendAggregation.DAILY, targetSys, targetDia
        ).copy(zoneId = zone)
        val insights = TrendInsightCalculator.calculate(records, emptyList(), targetSys, targetDia, zone)
        return DailyProjection(
            series.copy(points = series.points.map { it.copy(sourceRevision = revision) }),
            insights.copy(previousTargetRate = previousTargetRate)
        )
    }
    val empty = TrendAggregationCalculator.build(
        emptyList(), range, now, zone, TrendAggregation.DAILY, targetSys, targetDia
    ).copy(zoneId = zone)
    if (days.isEmpty()) return DailyProjection(empty, TrendInsights(previousTargetRate = previousTargetRate))

    val first = days.first().firstMeasuredAt
    val last = days.last().lastMeasuredAt
    val start = if (range == TrendRange.ALL) first else empty.windowStart
    val endExclusive = maxOf(now, last).coerceAtMost(Long.MAX_VALUE - 1) + 1
    val points = days.map { day ->
        val date = LocalDate.ofEpochDay(day.epochDay)
        TrendPoint(
            id = "day:$date",
            timestamp = day.firstMeasuredAt + (day.lastMeasuredAt - day.firstMeasuredAt) / 2,
            intervalStart = maxOf(start, date.atStartOfDay(zone).toInstant().toEpochMilli()),
            intervalEndExclusive = minOf(endExclusive, date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()),
            systolic = day.averageSystolic,
            diastolic = day.averageDiastolic,
            pulse = day.averagePulse,
            category = BloodPressureRules.category(day.averageSystolic, day.averageDiastolic).name,
            containsHighRiskReading = day.containsHighRiskReading,
            recordCount = day.sessionCount,
            aggregation = TrendAggregation.DAILY,
            systolicMin = day.minSystolic, systolicMax = day.maxSystolic,
            diastolicMin = day.minDiastolic, diastolicMax = day.maxDiastolic,
            pulseMin = day.minPulse, pulseMax = day.maxPulse, pulseRecordCount = day.pulseCount,
            sourceRevision = revision
        )
    }
    // Weight by sessions, never by days or rounded chart points.
    fun mean(sum: Long, count: Int) = if (count == 0) null else (sum.toDouble() / count).roundToInt()
    fun pair(sys: Long, dia: Long, count: Int) =
        if (count == 0) null else mean(sys, count)!! to mean(dia, count)!!
    fun segment(sys: Long, dia: Long, count: Int, dates: Int) =
        DayNightAverage(mean(sys, count), mean(dia, count), count, dates)

    val count = days.sumOf { it.sessionCount }
    val average = pair(days.sumOf { it.sumSystolic }, days.sumOf { it.sumDiastolic }, count)!!
    val series = empty.copy(
        points = points, rawRecordCount = count, rangeStart = start, rangeEnd = maxOf(now, last, start + 1),
        firstMeasuredAt = first, lastMeasuredAt = last,
        averageSystolic = average.first, averageDiastolic = average.second,
        averagePulse = mean(days.sumOf { it.sumPulse }, days.sumOf { it.pulseCount }),
        yAxis = TrendSeriesCalculator.calculateYAxis(points, targetSys, targetDia)
    )
    val high = days.maxWith(compareBy({ it.highestSystolic }, { it.highestDiastolic }))
    val low = days.minWith(compareBy({ it.lowestSystolic }, { it.lowestDiastolic }))
    val morning = days.sumOf { it.morningCount }
    val evening = days.sumOf { it.eveningCount }
    val insights = TrendInsights(
        categoryCounts = mapOf(
            BloodPressureCategory.LOW to days.sumOf { it.countLow },
            BloodPressureCategory.NORMAL to days.sumOf { it.countNormal },
            BloodPressureCategory.HIGH_NORMAL to days.sumOf { it.countHighNormal },
            BloodPressureCategory.STAGE1 to days.sumOf { it.countStage1 },
            BloodPressureCategory.STAGE2 to days.sumOf { it.countStage2 },
            BloodPressureCategory.STAGE3 to days.sumOf { it.countStage3 }
        ).filterValues { it > 0 },
        targetRate = targetRate, previousTargetRate = previousTargetRate,
        highestReading = with(high) { TrendRecord(highestSessionId, highestMeasuredAt, highestSystolic,
            highestDiastolic, highestPulse, highestCategory, highestContainsHighRisk) },
        lowestReading = with(low) { TrendRecord(lowestSessionId, lowestMeasuredAt, lowestSystolic,
            lowestDiastolic, lowestPulse, lowestCategory, lowestContainsHighRisk) },
        periodAverage = average,
        morningAverage = pair(days.sumOf { it.morningSumSystolic }, days.sumOf { it.morningSumDiastolic }, morning),
        eveningAverage = pair(days.sumOf { it.eveningSumSystolic }, days.sumOf { it.eveningSumDiastolic }, evening),
        daytimeAverage = segment(days.sumOf { it.daytimeSumSystolic }, days.sumOf { it.daytimeSumDiastolic },
            days.sumOf { it.daytimeCount }, days.count { it.daytimeCount > 0 }),
        nighttimeAverage = segment(days.sumOf { it.nighttimeSumSystolic }, days.sumOf { it.nighttimeSumDiastolic },
            days.sumOf { it.nighttimeCount }, days.count { it.nighttimeCount > 0 }),
        recordCount = count, morningCount = morning, eveningCount = evening, recordDays = days.size,
        morningDays = days.count { it.morningCount > 0 }, eveningDays = days.count { it.eveningCount > 0 },
        highRiskCount = days.sumOf { it.highRiskCount }
    )
    return DailyProjection(series, insights)
}
