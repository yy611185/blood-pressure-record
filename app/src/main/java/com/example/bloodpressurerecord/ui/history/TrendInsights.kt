package com.example.bloodpressurerecord.ui.history

import androidx.compose.runtime.Immutable
import com.example.bloodpressurerecord.domain.calculator.BloodPressureRules
import com.example.bloodpressurerecord.domain.model.BloodPressureCategory
import com.example.bloodpressurerecord.domain.model.DayNightAverage
import com.example.bloodpressurerecord.domain.model.TrendRecord
import java.time.Instant
import java.time.ZoneId
import java.util.EnumMap
import kotlin.math.roundToInt

/** 每个 Session 的已保存代表值占一份权重，记录天数按本地自然日去重。 */
@Immutable
data class TrendInsights(
    val categoryCounts: Map<BloodPressureCategory, Int> = emptyMap(),
    val targetRate: Int? = null,
    val previousTargetRate: Int? = null,
    val highestReading: TrendRecord? = null,
    val lowestReading: TrendRecord? = null,
    val periodAverage: Pair<Int, Int>? = null,
    val morningAverage: Pair<Int, Int>? = null,
    val eveningAverage: Pair<Int, Int>? = null,
    val daytimeAverage: DayNightAverage = DayNightAverage(),
    val nighttimeAverage: DayNightAverage = DayNightAverage(),
    val recordCount: Int = 0,
    val morningCount: Int = 0,
    val eveningCount: Int = 0,
    val recordDays: Int = 0,
    val morningDays: Int = 0,
    val eveningDays: Int = 0,
    val highRiskCount: Int = 0
)

internal object TrendInsightCalculator {
    private const val DAY_MILLIS = 86_400_000L
    private const val HOUR_MILLIS = 3_600_000L

    fun calculate(
        records: List<TrendRecord>,
        previousRecords: List<TrendRecord>,
        targetSystolic: Int?,
        targetDiastolic: Int?,
        zoneId: ZoneId
    ): TrendInsights {
        val hasTarget = targetSystolic != null && targetDiastolic != null
        val prevTargetRate = if (hasTarget && previousRecords.isNotEmpty()) {
            var met = 0
            for (i in previousRecords.indices) {
                val r = previousRecords[i]
                if (BloodPressureRules.meetsPersonalTarget(r.systolic, r.diastolic, targetSystolic!!, targetDiastolic!!)) {
                    met++
                }
            }
            (met * 100.0 / previousRecords.size).roundToInt()
        } else null

        if (records.isEmpty()) {
            return TrendInsights(previousTargetRate = prevTargetRate)
        }

        val zoneRules = zoneId.rules
        val fixedOffset = zoneRules.isFixedOffset
        val fixedOffsetMillis = if (fixedOffset) {
            zoneRules.getOffset(Instant.EPOCH).totalSeconds * 1_000L
        } else 0L

        val catCounts = IntArray(BloodPressureCategory.entries.size)
        var targetMet = 0
        var highRiskCount = 0

        var sumSys = 0L
        var sumDia = 0L
        var morningCount = 0
        var morningSys = 0L
        var morningDia = 0L
        var eveningCount = 0
        var eveningSys = 0L
        var eveningDia = 0L
        var daytimeCount = 0
        var daytimeSys = 0L
        var daytimeDia = 0L
        var nighttimeCount = 0
        var nighttimeSys = 0L
        var nighttimeDia = 0L

        var highest: TrendRecord? = null
        var lowest: TrendRecord? = null

        // Distinct epochDay tracking using open-addressed primitive Int sets (zero LocalDate/Long boxing).
        val allDays = PrimitiveIntSet()
        val morningDays = PrimitiveIntSet()
        val eveningDays = PrimitiveIntSet()
        val daytimeDays = PrimitiveIntSet()
        val nighttimeDays = PrimitiveIntSet()

        // Cache current DST day bounds for non-fixed timezones (O(D) ZoneRules lookups instead of O(6N)).
        var cachedDayStart = Long.MIN_VALUE
        var cachedDayEnd = Long.MIN_VALUE
        var cachedOffsetMillis = 0L
        var cachedEpochDay = 0

        for (i in records.indices) {
            val r = records[i]
            val sys = r.systolic
            val dia = r.diastolic
            sumSys += sys
            sumDia += dia

            val cat = BloodPressureRules.category(sys, dia)
            catCounts[cat.ordinal]++

            if (hasTarget && BloodPressureRules.meetsPersonalTarget(sys, dia, targetSystolic!!, targetDiastolic!!)) {
                targetMet++
            }
            if (r.containsHighRiskReading) highRiskCount++

            // Strict > / < preserves Kotlin maxWithOrNull / minWithOrNull first-element tie-breaking.
            val curHi = highest
            if (curHi == null || sys > curHi.systolic || (sys == curHi.systolic && dia > curHi.diastolic)) {
                highest = r
            }
            val curLo = lowest
            if (curLo == null || sys < curLo.systolic || (sys == curLo.systolic && dia < curLo.diastolic)) {
                lowest = r
            }

            val ts = r.measuredAt
            val epochDay: Int
            val hour: Int
            if (fixedOffset) {
                val localMillis = ts + fixedOffsetMillis
                epochDay = Math.floorDiv(localMillis, DAY_MILLIS).toInt()
                val millisInDay = Math.floorMod(localMillis, DAY_MILLIS)
                hour = (millisInDay / HOUR_MILLIS).toInt()
            } else if (ts in cachedDayStart until cachedDayEnd) {
                epochDay = cachedEpochDay
                hour = ((ts + cachedOffsetMillis - (cachedEpochDay.toLong() * DAY_MILLIS)) / HOUR_MILLIS).toInt()
                    .coerceIn(0, 23)
            } else {
                val zdt = Instant.ofEpochMilli(ts).atZone(zoneId)
                val localDate = zdt.toLocalDate()
                epochDay = localDate.toEpochDay().toInt()
                hour = zdt.hour
                val offsetMillis = zdt.offset.totalSeconds * 1_000L
                val dayStart = localDate.atStartOfDay(zoneId).toInstant().toEpochMilli()
                val nextDayStart = localDate.plusDays(1).atStartOfDay(zoneId).toInstant().toEpochMilli()
                // Only cache fast path when day has no DST transition (exactly 24h).
                if (nextDayStart - dayStart == DAY_MILLIS) {
                    cachedDayStart = dayStart
                    cachedDayEnd = nextDayStart
                    cachedOffsetMillis = offsetMillis
                    cachedEpochDay = epochDay
                } else {
                    cachedDayStart = Long.MIN_VALUE
                    cachedDayEnd = Long.MIN_VALUE
                }
            }

            allDays.add(epochDay)
            if (hour in 5..11) {
                morningCount++
                morningSys += sys
                morningDia += dia
                morningDays.add(epochDay)
            } else if (hour in 18..23) {
                eveningCount++
                eveningSys += sys
                eveningDia += dia
                eveningDays.add(epochDay)
            }
            if (hour in 6..21) {
                daytimeCount++
                daytimeSys += sys
                daytimeDia += dia
                daytimeDays.add(epochDay)
            } else {
                nighttimeCount++
                nighttimeSys += sys
                nighttimeDia += dia
                nighttimeDays.add(epochDay)
            }
        }

        val categoryMap = EnumMap<BloodPressureCategory, Int>(BloodPressureCategory::class.java)
        val entries = BloodPressureCategory.entries
        for (idx in entries.indices) {
            val count = catCounts[idx]
            if (count > 0) categoryMap[entries[idx]] = count
        }

        val total = records.size
        return TrendInsights(
            categoryCounts = categoryMap,
            targetRate = if (hasTarget) (targetMet * 100.0 / total).roundToInt() else null,
            previousTargetRate = prevTargetRate,
            highestReading = highest,
            lowestReading = lowest,
            periodAverage = (sumSys.toDouble() / total).roundToInt() to (sumDia.toDouble() / total).roundToInt(),
            morningAverage = if (morningCount > 0) {
                (morningSys.toDouble() / morningCount).roundToInt() to (morningDia.toDouble() / morningCount).roundToInt()
            } else null,
            eveningAverage = if (eveningCount > 0) {
                (eveningSys.toDouble() / eveningCount).roundToInt() to (eveningDia.toDouble() / eveningCount).roundToInt()
            } else null,
            daytimeAverage = DayNightAverage(
                systolic = if (daytimeCount > 0) (daytimeSys.toDouble() / daytimeCount).roundToInt() else null,
                diastolic = if (daytimeCount > 0) (daytimeDia.toDouble() / daytimeCount).roundToInt() else null,
                sessionCount = daytimeCount,
                recordDays = daytimeDays.size
            ),
            nighttimeAverage = DayNightAverage(
                systolic = if (nighttimeCount > 0) (nighttimeSys.toDouble() / nighttimeCount).roundToInt() else null,
                diastolic = if (nighttimeCount > 0) (nighttimeDia.toDouble() / nighttimeCount).roundToInt() else null,
                sessionCount = nighttimeCount,
                recordDays = nighttimeDays.size
            ),
            recordCount = total,
            morningCount = morningCount,
            eveningCount = eveningCount,
            recordDays = allDays.size,
            morningDays = morningDays.size,
            eveningDays = eveningDays.size,
            highRiskCount = highRiskCount
        )
    }
}

/** Tiny open-addressed primitive Int hash set avoiding HashSet<LocalDate> boxing during insight aggregation. */
private class PrimitiveIntSet(initialCapacity: Int = 32) {
    private var table = IntArray(initialCapacity) { EMPTY }
    private var mask = initialCapacity - 1
    var size: Int = 0
        private set
    private var lastAdded = EMPTY

    fun add(value: Int) {
        if (value == lastAdded && size > 0) return
        if ((size + 1) * 4 >= table.size * 3) rehash()
        var slot = mix(value) and mask
        while (true) {
            val cur = table[slot]
            if (cur == value) {
                lastAdded = value
                return
            }
            if (cur == EMPTY) {
                table[slot] = value
                size++
                lastAdded = value
                return
            }
            slot = (slot + 1) and mask
        }
    }

    private fun rehash() {
        val old = table
        val nextCap = old.size shl 1
        table = IntArray(nextCap) { EMPTY }
        mask = nextCap - 1
        for (v in old) {
            if (v != EMPTY) {
                var slot = mix(v) and mask
                while (table[slot] != EMPTY) slot = (slot + 1) and mask
                table[slot] = v
            }
        }
    }

    private fun mix(x: Int): Int {
        var h = x * -1640531527
        h = h xor (h ushr 16)
        return h
    }

    private companion object {
        const val EMPTY = Int.MIN_VALUE
    }
}
