package com.example.bloodpressurerecord.data.db

import com.example.bloodpressurerecord.data.db.dao.DailySummarySessionRow
import com.example.bloodpressurerecord.data.repository.TargetRateStats
import com.example.bloodpressurerecord.data.repository.toModel
import com.example.bloodpressurerecord.domain.calculator.BloodPressureRules
import com.example.bloodpressurerecord.domain.calculator.SessionStatisticsCalculator
import com.example.bloodpressurerecord.domain.model.BloodPressureCategory
import com.example.bloodpressurerecord.domain.time.MeasurementTimestampValidator
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyBpSummaryAggregatorTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val newYork = ZoneId.of("America/New_York")

    private fun millis(year: Int, month: Int, day: Int, hour: Int, minute: Int, zone: ZoneId = shanghai): Long =
        LocalDateTime.of(year, month, day, hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun row(
        id: String,
        measuredAt: Long,
        sys: Int,
        dia: Int,
        pulse: Int? = 72,
        highRisk: Boolean = BloodPressureRules.isHighRisk(sys, dia),
        hasNote: Boolean = false
    ) = DailySummarySessionRow(
        id = id,
        measuredAt = measuredAt,
        avgSystolic = sys,
        avgDiastolic = dia,
        avgPulse = pulse,
        category = BloodPressureRules.category(sys, dia).name,
        containsHighRiskReading = highRisk,
        hasNote = hasNote
    )

    @Test
    fun `incremental insert matches full aggregation regardless of insertion order`() {
        val sessions = listOf(
            row("s1", millis(2025, 5, 10, 6, 30), 145, 92, 70, hasNote = true),   // morning + daytime, STAGE1
            row("s2", millis(2025, 5, 10, 14, 0), 118, 76, null, hasNote = false), // afternoon (daytime), NORMAL
            row("s3", millis(2025, 5, 10, 20, 15), 145, 92, 78, hasNote = false),  // evening + daytime, tie with s1!
            row("s4", millis(2025, 5, 10, 22, 45), 85, 55, 64, hasNote = true),    // evening + nighttime, LOW
            row("s5", millis(2025, 5, 10, 2, 0), 182, 112, 88, hasNote = false)    // nighttime, STAGE3 + highRisk
        )

        val full = DailyBpSummaryAggregator.aggregateAll(sessions, shanghai).single()

        // Insert in reverse/out-of-order sequence to verify tie-break & min/max invariance.
        var incremental: com.example.bloodpressurerecord.data.db.entity.DailyBpSummaryEntity? = null
        for (item in listOf(sessions[2], sessions[4], sessions[0], sessions[3], sessions[1])) {
            incremental = DailyBpSummaryAggregator.applyInsert(incremental, item, shanghai)
        }
        assertEquals(full, incremental)

        // Exact arithmetic parity with Kotlin average().roundToInt()
        val model = full.toModel()
        assertEquals(sessions.size, model.sessionCount)
        assertEquals(sessions.map { it.avgSystolic }.average().roundToInt(), model.averageSystolic)
        assertEquals(sessions.map { it.avgDiastolic }.average().roundToInt(), model.averageDiastolic)
        assertEquals(sessions.mapNotNull { it.avgPulse }.average().roundToInt(), model.averagePulse)
        assertEquals(1, model.highRiskCount)
        assertEquals(2, model.noteSessionCount)
        assertTrue(model.hasNote)
        assertTrue(model.containsHighRiskReading)

        // Morning / Evening / Daytime / Nighttime parity
        val morning = sessions.filter { SessionStatisticsCalculator.isMorning(it.measuredAt, shanghai) }
        val evening = sessions.filter { SessionStatisticsCalculator.isEvening(it.measuredAt, shanghai) }
        val daytime = sessions.filter { Instant.ofEpochMilli(it.measuredAt).atZone(shanghai).hour in 6..21 }
        val nighttime = sessions.filter { Instant.ofEpochMilli(it.measuredAt).atZone(shanghai).hour !in 6..21 }
        assertEquals(morning.size, model.morningCount)
        assertEquals(morning.sumOf { it.avgSystolic.toLong() }, model.morningSumSystolic)
        assertEquals(evening.size, model.eveningCount)
        assertEquals(evening.sumOf { it.avgSystolic.toLong() }, model.eveningSumSystolic)
        assertEquals(daytime.size, model.daytimeCount)
        assertEquals(nighttime.size, model.nighttimeCount)

        // 6-level Chinese Guideline counts
        assertEquals(1, model.countLow)
        assertEquals(1, model.countNormal)
        assertEquals(0, model.countHighNormal)
        assertEquals(2, model.countStage1)
        assertEquals(0, model.countStage2)
        assertEquals(1, model.countStage3)

        // Highest & lowest readings
        assertEquals("s5", model.highestSessionId)
        assertEquals("s4", model.lowestSessionId)
    }

    @Test
    fun `tie breaking for highest and lowest always chooses earliest measuredAt`() {
        val early = row("early", millis(2025, 5, 11, 8, 0), 150, 95, 72)
        val late = row("late", millis(2025, 5, 11, 20, 0), 150, 95, 80)

        val forward = DailyBpSummaryAggregator.aggregateDay(listOf(early, late), shanghai)!!
        val reverse = DailyBpSummaryAggregator.aggregateDay(listOf(late, early), shanghai)!!

        assertEquals("early", forward.highestSessionId)
        assertEquals("early", forward.lowestSessionId)
        assertEquals("early", reverse.highestSessionId)
        assertEquals("early", reverse.lowestSessionId)
    }

    @Test
    fun `timezone switch re-buckets sessions into exact local epochDay and periods`() {
        // 2025-05-10 07:00 Asia/Shanghai == 2025-05-09 19:00 America/New_York (EDT, UTC-4)
        val ts = millis(2025, 5, 10, 7, 0, shanghai)
        val session = row("tz-1", ts, 126, 82, 70)

        val cn = DailyBpSummaryAggregator.aggregateAll(listOf(session), shanghai).single()
        val ny = DailyBpSummaryAggregator.aggregateAll(listOf(session), newYork).single()

        assertEquals(cn.epochDay - 1L, ny.epochDay)
        assertEquals(1, cn.morningCount)
        assertEquals(0, cn.eveningCount)
        assertEquals(0, ny.morningCount)
        assertEquals(1, ny.eveningCount)
    }

    @Test
    fun `clock rollback filter drops future measurements while keeping past ones`() {
        val now = millis(2025, 5, 10, 12, 0, shanghai)
        val past = row("past", now - 3_600_000L, 120, 80, 70)
        val future = row("future", now + MeasurementTimestampValidator.FUTURE_TOLERANCE_MILLIS + 60_000L, 160, 100, 90)

        val filtered = listOf(past, future).filter { !MeasurementTimestampValidator.isFuture(it.measuredAt, now) }
        val day = DailyBpSummaryAggregator.aggregateDay(filtered, shanghai)!!

        assertEquals(1, day.sessionCount)
        assertEquals("past", day.highestSessionId)
        assertEquals(120, day.toModel().averageSystolic)
    }

    @Test
    fun `uuidV7 generates valid RFC 9562 monotonic UUID strings`() {
        val ids = (0 until 200).map { UuidV7.nextString(1_700_000_000_000L + (it / 5)) }
        assertEquals(200, ids.toSet().size)
        ids.forEach { raw ->
            val parsed = UUID.fromString(raw)
            assertEquals(7, parsed.version())
            assertEquals(2, parsed.variant())
        }
        assertEquals(ids, ids.sorted())
    }

    @Test
    fun `targetRateStats matches BloodPressureRules meetsPersonalTarget rounding`() {
        assertNull(TargetRateStats(0, 0).ratePercent)
        assertEquals(67, TargetRateStats(3, 2).ratePercent)
        assertEquals(100, TargetRateStats(5, 5).ratePercent)
        // Verify boundary semantics match SQL predicate (>= 90 && < targetSys && >= 60 && < targetDia)
        assertTrue(BloodPressureRules.meetsPersonalTarget(90, 60, 130, 80))
        assertTrue(!BloodPressureRules.meetsPersonalTarget(89, 60, 130, 80))
        assertTrue(!BloodPressureRules.meetsPersonalTarget(130, 79, 130, 80))
        assertTrue(!BloodPressureRules.meetsPersonalTarget(129, 80, 130, 80))
    }
}
