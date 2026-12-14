package com.example.bloodpressurerecord.ui.history

import com.example.bloodpressurerecord.data.db.DailyBpSummaryAggregator
import com.example.bloodpressurerecord.data.db.dao.DailySummarySessionRow
import com.example.bloodpressurerecord.data.repository.DailyTrendSnapshot
import com.example.bloodpressurerecord.data.repository.toModel
import com.example.bloodpressurerecord.domain.calculator.TrendAggregationCalculator
import com.example.bloodpressurerecord.domain.calculator.TrendSeriesCalculator
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.domain.model.TrendRecord
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class DailyTrendProjectionTest {
    @Test
    fun summaryMatchesReferenceAcrossDstPulseGapsTiesAndAllWindows() {
        val now = Instant.parse("2026-11-05T12:00:00Z").toEpochMilli()
        val random = Random(101)
        val records = List(5000) { i ->
            TrendRecord("$i", now - random.nextInt(9000) * 3600000L,
                random.nextInt(80, 201), random.nextInt(55, 130),
                if (i % 3 == 0) null else 60 + i % 40, "NORMAL", i % 13 == 0)
        }.sortedWith(compareBy<TrendRecord> { it.measuredAt }.thenByDescending { it.id })
        for (zone in listOf(ZoneId.of("Asia/Taipei"), ZoneId.of("America/New_York"))) {
            for (range in TrendRange.entries) {
                val start = TrendSeriesCalculator.rangeStart(range, now, zone)
                val rows = records.filter { it.measuredAt >= start }
                val expected = TrendAggregationCalculator.build(rows, range, now, zone, TrendAggregation.DAILY, 130, 85)
                val insights = TrendInsightCalculator.calculate(rows, emptyList(), 130, 85, zone)
                val days = DailyBpSummaryAggregator.aggregateAll(rows.map {
                    DailySummarySessionRow(it.id, it.measuredAt, it.systolic, it.diastolic,
                        it.pulse, it.category, it.containsHighRiskReading, false)
                }, zone).map { it.toModel() }
                val actual = DailyTrendSnapshot(days, now, insights.targetRate, null, "1")
                    .project(range, zone, 130, 85)
                assertEquals("$zone $range", insights, actual.insights)
                assertEquals(expected.copy(zoneId = zone, points = expected.points.map {
                    it.copy(sourceRecordIds = emptyList(), sourceRevision = "1")
                }), actual.series)
            }
        }
    }
}
