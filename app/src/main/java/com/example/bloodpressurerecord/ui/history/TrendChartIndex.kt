package com.example.bloodpressurerecord.ui.history

import androidx.compose.runtime.Immutable
import com.example.bloodpressurerecord.domain.calculator.TrendSeriesCalculator
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import java.util.Arrays
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot

/**
 * Immutable series index. Sampling keeps bucket extrema, selected points, every
 * high-risk marker and both ends of gaps, so a dense set of mandatory markers
 * can exceed the requested pixel budget.
 */
@Immutable
class TrendChartIndex private constructor(
    val points: List<TrendPoint>,
    val timestamps: LongArray,
    val systolics: IntArray,
    val diastolics: IntArray,
    val systolicMins: IntArray,
    val systolicMaxs: IntArray,
    val diastolicMins: IntArray,
    val diastolicMaxs: IntArray,
    val pulses: IntArray,
    val pulseMins: IntArray,
    val pulseMaxs: IntArray,
    val highRiskFlags: BooleanArray,
    val bpSegmentIds: IntArray,
    val pulseSegmentIds: IntArray,
    val highRiskIndices: IntArray,
    val bpGapIndices: IntArray,
    val pulseGapIndices: IntArray,
    val idToIndex: Map<String, Int>,
    val isDailyAggregation: Boolean,
    val pulseCount: Int,
    val firstPulseValue: Int,
    val hasAnyHighRisk: Boolean,
    private val treeBase: Int,
    private val sysMinTree: IntArray,
    private val sysMaxTree: IntArray,
    private val diaMinTree: IntArray,
    private val diaMaxTree: IntArray,
    private val sysValMinTree: IntArray,
    private val sysValMaxTree: IntArray,
    private val diaValMinTree: IntArray,
    private val diaValMaxTree: IntArray,
    private val pulseMinTree: IntArray,
    private val pulseMaxTree: IntArray,
    private val pulseValMinTree: IntArray,
    private val pulseValMaxTree: IntArray
) {
    val size: Int get() = timestamps.size
    val hasAnyPulse: Boolean get() = pulseCount != 0

    fun indexOfId(id: String?): Int = if (id == null) -1 else (idToIndex[id] ?: -1)

    fun lowerBound(timestamp: Long): Int {
        var low = 0
        var high = timestamps.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (timestamps[mid] < timestamp) low = mid + 1 else high = mid
        }
        return low
    }

    fun upperBound(timestamp: Long): Int {
        var low = 0
        var high = timestamps.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (timestamps[mid] <= timestamp) low = mid + 1 else high = mid
        }
        return low
    }

    /** Inclusive visible range expanded by 1 neighbor on each side for edge line continuity. */
    fun visibleRangeExpanded(startInclusive: Long, endInclusive: Long, outRange: IntArray): Boolean {
        if (timestamps.isEmpty()) return false
        val windowStart = minOf(startInclusive, endInclusive)
        val windowEnd = maxOf(startInclusive, endInclusive)
        val first = (lowerBound(windowStart) - 1).coerceAtLeast(0)
        val afterLast = (upperBound(windowEnd) + 1).coerceAtMost(timestamps.size)
        if (first >= afterLast) return false
        outRange[0] = first
        outRange[1] = afterLast
        return true
    }

    /** Strict in-viewport index range [start, endExclusive). */
    fun strictViewportRange(startInclusive: Long, endInclusive: Long, outRange: IntArray): Boolean {
        if (timestamps.isEmpty()) return false
        val windowStart = minOf(startInclusive, endInclusive)
        val windowEnd = maxOf(startInclusive, endInclusive)
        val first = lowerBound(windowStart)
        val afterLast = upperBound(windowEnd)
        if (first >= afterLast) return false
        outRange[0] = first
        outRange[1] = afterLast
        return true
    }

    /** O(log N) BP Y-axis min/max bounds over [startIdx, endIdxExclusive); writes [min, max] to outBounds. */
    fun queryBpBounds(startIdx: Int, endIdxExclusive: Int, outBounds: IntArray): Boolean {
        if (startIdx >= endIdxExclusive || timestamps.isEmpty()) return false
        val minSysIdx = queryMinIndex(sysMinTree, systolicMins, startIdx, endIdxExclusive)
        val maxSysIdx = queryMaxIndex(sysMaxTree, systolicMaxs, startIdx, endIdxExclusive)
        val minDiaIdx = queryMinIndex(diaMinTree, diastolicMins, startIdx, endIdxExclusive)
        val maxDiaIdx = queryMaxIndex(diaMaxTree, diastolicMaxs, startIdx, endIdxExclusive)
        if (minSysIdx < 0 || maxSysIdx < 0 || minDiaIdx < 0 || maxDiaIdx < 0) return false
        val safeSysMin = systolicMins[minSysIdx].coerceIn(
            TrendSeriesCalculator.CHART_SAFE_MIN,
            TrendSeriesCalculator.CHART_SAFE_MAX
        )
        val safeSysMax = systolicMaxs[maxSysIdx].coerceIn(
            TrendSeriesCalculator.CHART_SAFE_MIN,
            TrendSeriesCalculator.CHART_SAFE_MAX
        )
        val safeDiaMin = diastolicMins[minDiaIdx].coerceIn(20, 200)
        val safeDiaMax = diastolicMaxs[maxDiaIdx].coerceIn(20, 200)
        outBounds[0] = minOf(safeSysMin, safeDiaMin)
        outBounds[1] = maxOf(safeSysMax, safeDiaMax)
        return true
    }

    /** O(log N) Pulse Y-axis min/max bounds over [startIdx, endIdxExclusive). */
    fun queryPulseBounds(startIdx: Int, endIdxExclusive: Int, outBounds: IntArray): Boolean {
        if (!hasAnyPulse || startIdx >= endIdxExclusive || timestamps.isEmpty()) return false
        val minIdx = queryPulseMinIndex(pulseMinTree, pulseMins, startIdx, endIdxExclusive)
        val maxIdx = queryPulseMaxIndex(pulseMaxTree, pulseMaxs, startIdx, endIdxExclusive)
        if (minIdx < 0 || maxIdx < 0) return false
        outBounds[0] = pulseMins[minIdx]
        outBounds[1] = pulseMaxs[maxIdx]
        return true
    }

    /**
     * Queries downsampled BP point indices in [startIdx, endIdxExclusive) into [scratch].
     * Preserves first/last, all bucket extremes, gap boundaries, high-risk points, and selectedIndex.
     * Returns number of sorted unique indices written to [scratch.output].
     */
    internal fun queryBpLod(
        startIdx: Int,
        endIdxExclusive: Int,
        maxPoints: Int,
        selectedIndex: Int,
        scratch: ChartLodScratch
    ): Int {
        val count = endIdxExclusive - startIdx
        if (count <= 0) return 0
        if (count <= maxPoints || maxPoints < 8) {
            scratch.ensureCapacity(count)
            val out = scratch.output
            for (i in 0 until count) out[i] = startIdx + i
            return count
        }

        val pointsPerBucket = if (isDailyAggregation) 10 else 6
        val bucketCount = (maxPoints / pointsPerBucket).coerceAtLeast(1)
        val bucketSize = ceil(count / bucketCount.toDouble()).toInt().coerceAtLeast(1)
        scratch.reset()

        var bStart = startIdx
        while (bStart < endIdxExclusive) {
            val bEnd = (bStart + bucketSize).coerceAtMost(endIdxExclusive)
            scratch.add(bStart)
            scratch.add(bEnd - 1)
            scratch.addIfValid(queryMinIndex(sysMinTree, systolicMins, bStart, bEnd))
            scratch.addIfValid(queryMaxIndex(sysMaxTree, systolicMaxs, bStart, bEnd))
            scratch.addIfValid(queryMinIndex(diaMinTree, diastolicMins, bStart, bEnd))
            scratch.addIfValid(queryMaxIndex(diaMaxTree, diastolicMaxs, bStart, bEnd))
            if (isDailyAggregation) {
                scratch.addIfValid(queryMinIndex(sysValMinTree, systolics, bStart, bEnd))
                scratch.addIfValid(queryMaxIndex(sysValMaxTree, systolics, bStart, bEnd))
                scratch.addIfValid(queryMinIndex(diaValMinTree, diastolics, bStart, bEnd))
                scratch.addIfValid(queryMaxIndex(diaValMaxTree, diastolics, bStart, bEnd))
            }
            bStart = bEnd
        }

        if (selectedIndex in startIdx until endIdxExclusive) {
            scratch.add(selectedIndex)
        }
        addSortedRangeToScratch(highRiskIndices, startIdx, endIdxExclusive, scratch)
        addSortedRangeToScratch(bpGapIndices, startIdx, endIdxExclusive, scratch)
        return scratch.sortAndDeduplicate()
    }

    /**
     * Queries downsampled Pulse point indices (only non-null pulses) in [startIdx, endIdxExclusive).
     */
    internal fun queryPulseLod(
        startIdx: Int,
        endIdxExclusive: Int,
        maxPoints: Int,
        selectedIndex: Int,
        scratch: ChartLodScratch
    ): Int {
        if (!hasAnyPulse || startIdx >= endIdxExclusive) return 0
        val count = endIdxExclusive - startIdx
        scratch.reset()
        if (count <= maxPoints || maxPoints < 4) {
            for (i in startIdx until endIdxExclusive) {
                if (pulses[i] != NO_PULSE) scratch.add(i)
            }
            return scratch.count
        }

        val pointsPerBucket = if (isDailyAggregation) 6 else 4
        val bucketCount = (maxPoints / pointsPerBucket).coerceAtLeast(1)
        val bucketSize = ceil(count / bucketCount.toDouble()).toInt().coerceAtLeast(1)

        var bStart = startIdx
        while (bStart < endIdxExclusive) {
            val bEnd = (bStart + bucketSize).coerceAtMost(endIdxExclusive)
            val minIdx = queryPulseMinIndex(pulseMinTree, pulseMins, bStart, bEnd)
            if (minIdx >= 0) {
                // Bucket has at least one pulse sample: keep first valid, last valid, and extremes.
                var firstValid = bStart
                while (firstValid < bEnd && pulses[firstValid] == NO_PULSE) firstValid++
                var lastValid = bEnd - 1
                while (lastValid >= bStart && pulses[lastValid] == NO_PULSE) lastValid--
                if (firstValid <= lastValid) {
                    scratch.add(firstValid)
                    scratch.add(lastValid)
                }
                scratch.add(minIdx)
                scratch.addIfValid(queryPulseMaxIndex(pulseMaxTree, pulseMaxs, bStart, bEnd))
                if (isDailyAggregation) {
                    scratch.addIfValid(queryPulseMinIndex(pulseValMinTree, pulses, bStart, bEnd))
                    scratch.addIfValid(queryPulseMaxIndex(pulseValMaxTree, pulses, bStart, bEnd))
                }
            }
            bStart = bEnd
        }

        if (selectedIndex in startIdx until endIdxExclusive && pulses[selectedIndex] != NO_PULSE) {
            scratch.add(selectedIndex)
        }
        addSortedRangeToScratchFilteredPulse(highRiskIndices, startIdx, endIdxExclusive, scratch)
        addSortedRangeToScratchFilteredPulse(pulseGapIndices, startIdx, endIdxExclusive, scratch)
        return scratch.sortAndDeduplicate()
    }

    /** O(log N) nearest point within [windowStart, windowEnd] without allocating visible sublists. */
    fun nearestPointInWindow(windowStart: Long, windowEnd: Long, targetTimestamp: Long): TrendPoint? {
        if (timestamps.isEmpty()) return null
        val startIdx = lowerBound(minOf(windowStart, windowEnd))
        val endIdx = upperBound(maxOf(windowStart, windowEnd))
        if (startIdx >= endIdx) return null
        val insertion = lowerBoundInRange(startIdx, endIdx, targetTimestamp)
        val nearestTimestamp = when {
            insertion <= startIdx -> timestamps[startIdx]
            insertion >= endIdx -> timestamps[endIdx - 1]
            targetTimestamp - timestamps[insertion - 1] <= timestamps[insertion] - targetTimestamp ->
                timestamps[insertion - 1]
            else -> timestamps[insertion]
        }
        // The index is ordered by timestamp, then ID. The first tied point
        // already has the smallest ID, even for an entire imported batch.
        return points[lowerBoundInRange(startIdx, endIdx, nearestTimestamp)]
    }

    /** O(log N + k) binary-search BP hit test over [timeAtX(x - r), timeAtX(x + r)]. */
    fun hitTestBp(
        projection: ChartProjection,
        windowStart: Long,
        windowEnd: Long,
        x: Float,
        y: Float,
        showSystolic: Boolean,
        showDiastolic: Boolean,
        touchRadiusPx: Float
    ): TrendPoint? {
        if (timestamps.isEmpty()) return null
        val wStart = minOf(windowStart, windowEnd)
        val wEnd = maxOf(windowStart, windowEnd)
        val visStart = lowerBound(wStart)
        val visEnd = upperBound(wEnd)
        if (visStart >= visEnd) return null

        val minTime = projection.timeAtXUnclamped(x - touchRadiusPx)
        val maxTime = projection.timeAtXUnclamped(x + touchRadiusPx)
        val hitStart = lowerBoundInRange(visStart, visEnd, minOf(minTime, maxTime))
        val hitEnd = upperBoundInRange(visStart, visEnd, maxOf(minTime, maxTime))

        var bestPoint: TrendPoint? = null
        var bestDist = Float.MAX_VALUE
        for (i in hitStart until hitEnd) {
            val point = points[i]
            val nodeX = projection.xOfTime(timestamps[i])
            if (abs(x - nodeX) > touchRadiusPx) continue
            val hitsSys = showSystolic && abs(y - projection.yOfValue(systolics[i])) <= touchRadiusPx
            val hitsDia = showDiastolic && abs(y - projection.yOfValue(diastolics[i])) <= touchRadiusPx
            if (!hitsSys && !hitsDia) continue

            val dx = x - nodeX
            var dist = Float.MAX_VALUE
            if (showSystolic) dist = minOf(dist, hypot(dx, y - projection.yOfValue(systolics[i])))
            if (showDiastolic) dist = minOf(dist, hypot(dx, y - projection.yOfValue(diastolics[i])))
            if (bestPoint == null || dist < bestDist ||
                (dist == bestDist && (point.timestamp < bestPoint.timestamp ||
                    (point.timestamp == bestPoint.timestamp && point.id < bestPoint.id)))
            ) {
                bestDist = dist
                bestPoint = point
            }
        }
        return bestPoint ?: nearestPointInWindow(wStart, wEnd, projection.timeAtX(x))
    }

    /** O(log N + k) binary-search Pulse hit test. */
    fun hitTestPulse(
        projection: ChartProjection,
        windowStart: Long,
        windowEnd: Long,
        x: Float,
        y: Float,
        touchRadiusPx: Float
    ): TrendPoint? {
        if (timestamps.isEmpty()) return null
        val wStart = minOf(windowStart, windowEnd)
        val wEnd = maxOf(windowStart, windowEnd)
        val visStart = lowerBound(wStart)
        val visEnd = upperBound(wEnd)
        if (visStart >= visEnd) return null

        val minTime = projection.timeAtXUnclamped(x - touchRadiusPx)
        val maxTime = projection.timeAtXUnclamped(x + touchRadiusPx)
        val hitStart = lowerBoundInRange(visStart, visEnd, minOf(minTime, maxTime))
        val hitEnd = upperBoundInRange(visStart, visEnd, maxOf(minTime, maxTime))

        var bestPoint: TrendPoint? = null
        var bestDist = Float.MAX_VALUE
        for (i in hitStart until hitEnd) {
            val pulse = pulses[i]
            if (pulse == NO_PULSE) continue
            val nodeX = projection.xOfTime(timestamps[i])
            if (abs(x - nodeX) > touchRadiusPx) continue
            val nodeY = projection.yOfValue(pulse)
            if (abs(y - nodeY) > touchRadiusPx) continue
            val dist = hypot(x - nodeX, y - nodeY)
            val point = points[i]
            if (bestPoint == null || dist < bestDist ||
                (dist == bestDist && (point.timestamp < bestPoint.timestamp ||
                    (point.timestamp == bestPoint.timestamp && point.id < bestPoint.id)))
            ) {
                bestDist = dist
                bestPoint = point
            }
        }
        return bestPoint ?: nearestPointInWindow(wStart, wEnd, projection.timeAtX(x))
    }

    private fun lowerBoundInRange(from: Int, to: Int, timestamp: Long): Int {
        var low = from
        var high = to
        while (low < high) {
            val mid = (low + high) ushr 1
            if (timestamps[mid] < timestamp) low = mid + 1 else high = mid
        }
        return low
    }

    private fun upperBoundInRange(from: Int, to: Int, timestamp: Long): Int {
        var low = from
        var high = to
        while (low < high) {
            val mid = (low + high) ushr 1
            if (timestamps[mid] <= timestamp) low = mid + 1 else high = mid
        }
        return low
    }

    private fun queryMinIndex(tree: IntArray, values: IntArray, start: Int, endExclusive: Int): Int {
        var l = start + treeBase
        var r = endExclusive + treeBase
        var bestIdx = -1
        var bestVal = Int.MAX_VALUE
        while (l < r) {
            if ((l and 1) == 1) {
                val idx = tree[l++]
                if (idx >= 0) {
                    val v = values[idx]
                    if (v < bestVal || (v == bestVal && idx < bestIdx)) {
                        bestVal = v
                        bestIdx = idx
                    }
                }
            }
            if ((r and 1) == 1) {
                val idx = tree[--r]
                if (idx >= 0) {
                    val v = values[idx]
                    if (v < bestVal || (v == bestVal && idx < bestIdx)) {
                        bestVal = v
                        bestIdx = idx
                    }
                }
            }
            l = l ushr 1
            r = r ushr 1
        }
        return bestIdx
    }

    private fun queryMaxIndex(tree: IntArray, values: IntArray, start: Int, endExclusive: Int): Int {
        var l = start + treeBase
        var r = endExclusive + treeBase
        var bestIdx = -1
        var bestVal = Int.MIN_VALUE
        while (l < r) {
            if ((l and 1) == 1) {
                val idx = tree[l++]
                if (idx >= 0) {
                    val v = values[idx]
                    if (v > bestVal || (v == bestVal && idx < bestIdx)) {
                        bestVal = v
                        bestIdx = idx
                    }
                }
            }
            if ((r and 1) == 1) {
                val idx = tree[--r]
                if (idx >= 0) {
                    val v = values[idx]
                    if (v > bestVal || (v == bestVal && idx < bestIdx)) {
                        bestVal = v
                        bestIdx = idx
                    }
                }
            }
            l = l ushr 1
            r = r ushr 1
        }
        return bestIdx
    }

    private fun queryPulseMinIndex(tree: IntArray, values: IntArray, start: Int, endExclusive: Int): Int {
        var l = start + treeBase
        var r = endExclusive + treeBase
        var bestIdx = -1
        var bestVal = Int.MAX_VALUE
        while (l < r) {
            if ((l and 1) == 1) {
                val idx = tree[l++]
                if (idx >= 0) {
                    val v = values[idx]
                    if (v != NO_PULSE && (v < bestVal || (v == bestVal && idx < bestIdx))) {
                        bestVal = v
                        bestIdx = idx
                    }
                }
            }
            if ((r and 1) == 1) {
                val idx = tree[--r]
                if (idx >= 0) {
                    val v = values[idx]
                    if (v != NO_PULSE && (v < bestVal || (v == bestVal && idx < bestIdx))) {
                        bestVal = v
                        bestIdx = idx
                    }
                }
            }
            l = l ushr 1
            r = r ushr 1
        }
        return bestIdx
    }

    private fun queryPulseMaxIndex(tree: IntArray, values: IntArray, start: Int, endExclusive: Int): Int {
        var l = start + treeBase
        var r = endExclusive + treeBase
        var bestIdx = -1
        var bestVal = Int.MIN_VALUE
        while (l < r) {
            if ((l and 1) == 1) {
                val idx = tree[l++]
                if (idx >= 0) {
                    val v = values[idx]
                    if (v != NO_PULSE && (v > bestVal || (v == bestVal && idx < bestIdx))) {
                        bestVal = v
                        bestIdx = idx
                    }
                }
            }
            if ((r and 1) == 1) {
                val idx = tree[--r]
                if (idx >= 0) {
                    val v = values[idx]
                    if (v != NO_PULSE && (v > bestVal || (v == bestVal && idx < bestIdx))) {
                        bestVal = v
                        bestIdx = idx
                    }
                }
            }
            l = l ushr 1
            r = r ushr 1
        }
        return bestIdx
    }

    private fun addSortedRangeToScratch(
        sortedIndices: IntArray,
        startIdx: Int,
        endIdxExclusive: Int,
        scratch: ChartLodScratch
    ) {
        if (sortedIndices.isEmpty()) return
        var pos = lowerBoundInt(sortedIndices, startIdx)
        while (pos < sortedIndices.size) {
            val idx = sortedIndices[pos]
            if (idx >= endIdxExclusive) break
            scratch.add(idx)
            pos++
        }
    }

    private fun addSortedRangeToScratchFilteredPulse(
        sortedIndices: IntArray,
        startIdx: Int,
        endIdxExclusive: Int,
        scratch: ChartLodScratch
    ) {
        if (sortedIndices.isEmpty()) return
        var pos = lowerBoundInt(sortedIndices, startIdx)
        while (pos < sortedIndices.size) {
            val idx = sortedIndices[pos]
            if (idx >= endIdxExclusive) break
            if (pulses[idx] != NO_PULSE) scratch.add(idx)
            pos++
        }
    }

    private fun lowerBoundInt(array: IntArray, target: Int): Int {
        var low = 0
        var high = array.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (array[mid] < target) low = mid + 1 else high = mid
        }
        return low
    }

    companion object {
        const val NO_PULSE = Int.MIN_VALUE
        private const val GAP_MILLIS = 2L * 24L * 60L * 60L * 1000L

        val Empty: TrendChartIndex = build(emptyList())

        fun build(rawPoints: List<TrendPoint>): TrendChartIndex {
            if (rawPoints.isEmpty()) {
                return TrendChartIndex(
                    points = emptyList(),
                    timestamps = LongArray(0),
                    systolics = IntArray(0),
                    diastolics = IntArray(0),
                    systolicMins = IntArray(0),
                    systolicMaxs = IntArray(0),
                    diastolicMins = IntArray(0),
                    diastolicMaxs = IntArray(0),
                    pulses = IntArray(0),
                    pulseMins = IntArray(0),
                    pulseMaxs = IntArray(0),
                    highRiskFlags = BooleanArray(0),
                    bpSegmentIds = IntArray(0),
                    pulseSegmentIds = IntArray(0),
                    highRiskIndices = IntArray(0),
                    bpGapIndices = IntArray(0),
                    pulseGapIndices = IntArray(0),
                    idToIndex = emptyMap(),
                    isDailyAggregation = false,
                    pulseCount = 0,
                    firstPulseValue = NO_PULSE,
                    hasAnyHighRisk = false,
                    treeBase = 1,
                    sysMinTree = IntArray(2) { -1 },
                    sysMaxTree = IntArray(2) { -1 },
                    diaMinTree = IntArray(2) { -1 },
                    diaMaxTree = IntArray(2) { -1 },
                    sysValMinTree = IntArray(2) { -1 },
                    sysValMaxTree = IntArray(2) { -1 },
                    diaValMinTree = IntArray(2) { -1 },
                    diaValMaxTree = IntArray(2) { -1 },
                    pulseMinTree = IntArray(2) { -1 },
                    pulseMaxTree = IntArray(2) { -1 },
                    pulseValMinTree = IntArray(2) { -1 },
                    pulseValMaxTree = IntArray(2) { -1 }
                )
            }

            // Skip O(N log N) sort when already monotonic by (timestamp, id).
            var alreadySorted = true
            for (i in 1 until rawPoints.size) {
                val prev = rawPoints[i - 1]
                val curr = rawPoints[i]
                if (curr.timestamp < prev.timestamp ||
                    (curr.timestamp == prev.timestamp && curr.id < prev.id)
                ) {
                    alreadySorted = false
                    break
                }
            }
            val sorted = if (alreadySorted) rawPoints else {
                rawPoints.sortedWith(compareBy<TrendPoint> { it.timestamp }.thenBy { it.id })
            }

            val n = sorted.size
            val timestamps = LongArray(n)
            val systolics = IntArray(n)
            val diastolics = IntArray(n)
            // Single measurements normally have identical values and extrema.
            // Check actual values so custom ranges and mixed series stay lossless.
            val hasRanges = sorted.any {
                it.systolicMin != it.systolic || it.systolicMax != it.systolic ||
                    it.diastolicMin != it.diastolic || it.diastolicMax != it.diastolic ||
                    (it.pulseMin ?: it.pulse) != it.pulse || (it.pulseMax ?: it.pulse) != it.pulse
            }
            val pulses = IntArray(n)
            val systolicMins = if (hasRanges) IntArray(n) else systolics
            val systolicMaxs = if (hasRanges) IntArray(n) else systolics
            val diastolicMins = if (hasRanges) IntArray(n) else diastolics
            val diastolicMaxs = if (hasRanges) IntArray(n) else diastolics
            val pulseMins = if (hasRanges) IntArray(n) else pulses
            val pulseMaxs = if (hasRanges) IntArray(n) else pulses
            val highRiskFlags = BooleanArray(n)
            val bpSegmentIds = IntArray(n)
            val pulseSegmentIds = IntArray(n)
            val idToIndex = HashMap<String, Int>((n * 4) / 3 + 1)

            var isDaily = false
            var pulseCount = 0
            var firstPulseValue = NO_PULSE
            var highRiskCount = 0
            var bpSeg = 0
            var pulseSeg = 0
            var prevPulseTs = Long.MIN_VALUE

            // Track gap/boundary indices in compact primitive buffers.
            val bpGapBuf = IntArray(minOf(n, 64).coerceAtLeast(16))
            var bpGapLen = 0
            var bpGapArr = bpGapBuf
            var pulseGapArr = IntArray(minOf(n, 64).coerceAtLeast(16))
            var pulseGapLen = 0

            fun appendBpGap(idx: Int) {
                if (bpGapLen > 0 && bpGapArr[bpGapLen - 1] == idx) return
                if (bpGapLen == bpGapArr.size) bpGapArr = bpGapArr.copyOf(bpGapArr.size * 2)
                bpGapArr[bpGapLen++] = idx
            }

            fun appendPulseGap(idx: Int) {
                if (pulseGapLen > 0 && pulseGapArr[pulseGapLen - 1] == idx) return
                if (pulseGapLen == pulseGapArr.size) pulseGapArr = pulseGapArr.copyOf(pulseGapArr.size * 2)
                pulseGapArr[pulseGapLen++] = idx
            }

            for (i in 0 until n) {
                val p = sorted[i]
                timestamps[i] = p.timestamp
                systolics[i] = p.systolic
                diastolics[i] = p.diastolic
                val pulse = p.pulse
                pulses[i] = pulse ?: NO_PULSE
                if (pulse != null) {
                    if (pulseCount == 0) firstPulseValue = pulse
                    pulseCount++
                }
                if (hasRanges) {
                    systolicMins[i] = p.systolicMin
                    systolicMaxs[i] = p.systolicMax
                    diastolicMins[i] = p.diastolicMin
                    diastolicMaxs[i] = p.diastolicMax
                    pulseMins[i] = if (pulse == null) NO_PULSE else p.pulseMin ?: pulse
                    pulseMaxs[i] = if (pulse == null) NO_PULSE else p.pulseMax ?: pulse
                }
                if (p.aggregation != TrendAggregation.RAW) isDaily = true
                if (p.containsHighRiskReading) {
                    highRiskFlags[i] = true
                    highRiskCount++
                }
                idToIndex[p.id] = i

                if (i > 0 && p.timestamp - timestamps[i - 1] > GAP_MILLIS) {
                    bpSeg++
                    appendBpGap(i - 1)
                    appendBpGap(i)
                }
                bpSegmentIds[i] = bpSeg

                if (pulse == null) {
                    pulseSeg++
                    prevPulseTs = Long.MIN_VALUE
                    if (i > 0 && pulses[i - 1] != NO_PULSE) appendPulseGap(i - 1)
                    pulseSegmentIds[i] = -1
                } else {
                    if (i > 0 && pulses[i - 1] == NO_PULSE) {
                        appendPulseGap(i)
                    } else if (prevPulseTs != Long.MIN_VALUE && p.timestamp - prevPulseTs > GAP_MILLIS) {
                        pulseSeg++
                        appendPulseGap(i - 1)
                        appendPulseGap(i)
                    }
                    pulseSegmentIds[i] = pulseSeg
                    prevPulseTs = p.timestamp
                }
            }

            val highRiskIndices = IntArray(highRiskCount)
            var hrCursor = 0
            for (i in 0 until n) {
                if (highRiskFlags[i]) highRiskIndices[hrCursor++] = i
            }

            var base = 1
            while (base < n) base = base shl 1
            val treeSize = base shl 1

            val sysMinTree = buildMinTree(systolicMins, n, base, treeSize, ignoreSentinel = false)
            val sysMaxTree = buildMaxTree(systolicMaxs, n, base, treeSize, ignoreSentinel = false)
            val diaMinTree = buildMinTree(diastolicMins, n, base, treeSize, ignoreSentinel = false)
            val diaMaxTree = buildMaxTree(diastolicMaxs, n, base, treeSize, ignoreSentinel = false)
            val sysValMinTree = if (isDaily && hasRanges) {
                buildMinTree(systolics, n, base, treeSize, ignoreSentinel = false)
            } else sysMinTree
            val sysValMaxTree = if (isDaily && hasRanges) {
                buildMaxTree(systolics, n, base, treeSize, ignoreSentinel = false)
            } else sysMaxTree
            val diaValMinTree = if (isDaily && hasRanges) {
                buildMinTree(diastolics, n, base, treeSize, ignoreSentinel = false)
            } else diaMinTree
            val diaValMaxTree = if (isDaily && hasRanges) {
                buildMaxTree(diastolics, n, base, treeSize, ignoreSentinel = false)
            } else diaMaxTree

            val hasAnyPulse = pulseCount > 0
            val pulseMinTree = if (hasAnyPulse) {
                buildMinTree(pulseMins, n, base, treeSize, ignoreSentinel = true)
            } else IntArray(2) { -1 }
            val pulseMaxTree = if (hasAnyPulse) {
                buildMaxTree(pulseMaxs, n, base, treeSize, ignoreSentinel = true)
            } else IntArray(2) { -1 }
            val pulseValMinTree = if (hasAnyPulse && isDaily && hasRanges) {
                buildMinTree(pulses, n, base, treeSize, ignoreSentinel = true)
            } else pulseMinTree
            val pulseValMaxTree = if (hasAnyPulse && isDaily && hasRanges) {
                buildMaxTree(pulses, n, base, treeSize, ignoreSentinel = true)
            } else pulseMaxTree

            return TrendChartIndex(
                points = sorted,
                timestamps = timestamps,
                systolics = systolics,
                diastolics = diastolics,
                systolicMins = systolicMins,
                systolicMaxs = systolicMaxs,
                diastolicMins = diastolicMins,
                diastolicMaxs = diastolicMaxs,
                pulses = pulses,
                pulseMins = pulseMins,
                pulseMaxs = pulseMaxs,
                highRiskFlags = highRiskFlags,
                bpSegmentIds = bpSegmentIds,
                pulseSegmentIds = pulseSegmentIds,
                highRiskIndices = highRiskIndices,
                bpGapIndices = bpGapArr.copyOf(bpGapLen),
                pulseGapIndices = pulseGapArr.copyOf(pulseGapLen),
                idToIndex = idToIndex,
                isDailyAggregation = isDaily,
                pulseCount = pulseCount,
                firstPulseValue = firstPulseValue,
                hasAnyHighRisk = highRiskCount > 0,
                treeBase = base,
                sysMinTree = sysMinTree,
                sysMaxTree = sysMaxTree,
                diaMinTree = diaMinTree,
                diaMaxTree = diaMaxTree,
                sysValMinTree = sysValMinTree,
                sysValMaxTree = sysValMaxTree,
                diaValMinTree = diaValMinTree,
                diaValMaxTree = diaValMaxTree,
                pulseMinTree = pulseMinTree,
                pulseMaxTree = pulseMaxTree,
                pulseValMinTree = pulseValMinTree,
                pulseValMaxTree = pulseValMaxTree
            )
        }

        private fun buildMinTree(
            values: IntArray,
            n: Int,
            base: Int,
            treeSize: Int,
            ignoreSentinel: Boolean
        ): IntArray {
            val tree = IntArray(treeSize) { -1 }
            for (i in 0 until n) {
                if (!ignoreSentinel || values[i] != NO_PULSE) {
                    tree[base + i] = i
                }
            }
            for (i in base - 1 downTo 1) {
                val left = tree[i shl 1]
                val right = tree[(i shl 1) or 1]
                tree[i] = when {
                    left < 0 -> right
                    right < 0 -> left
                    values[left] <= values[right] -> left
                    else -> right
                }
            }
            return tree
        }

        private fun buildMaxTree(
            values: IntArray,
            n: Int,
            base: Int,
            treeSize: Int,
            ignoreSentinel: Boolean
        ): IntArray {
            val tree = IntArray(treeSize) { -1 }
            for (i in 0 until n) {
                if (!ignoreSentinel || values[i] != NO_PULSE) {
                    tree[base + i] = i
                }
            }
            for (i in base - 1 downTo 1) {
                val left = tree[i shl 1]
                val right = tree[(i shl 1) or 1]
                tree[i] = when {
                    left < 0 -> right
                    right < 0 -> left
                    values[left] >= values[right] -> left
                    else -> right
                }
            }
            return tree
        }
    }
}

/** Reusable per-chart primitive scratch buffer eliminating per-frame list/set allocations. */
internal class ChartLodScratch(initialCapacity: Int = 1024) {
    var output: IntArray = IntArray(initialCapacity)
        private set
    var count: Int = 0
        private set

    fun reset() {
        count = 0
    }

    fun ensureCapacity(required: Int) {
        if (output.size < required) {
            var next = output.size.coerceAtLeast(256)
            while (next < required) next = next shl 1
            output = output.copyOf(next)
        }
    }

    fun add(index: Int) {
        if (count == output.size) ensureCapacity(count + 1)
        output[count++] = index
    }

    fun addIfValid(index: Int) {
        if (index >= 0) add(index)
    }

    fun sortAndDeduplicate(): Int {
        if (count <= 1) return count
        Arrays.sort(output, 0, count)
        var write = 1
        var prev = output[0]
        for (read in 1 until count) {
            val curr = output[read]
            if (curr != prev) {
                output[write++] = curr
                prev = curr
            }
        }
        count = write
        return write
    }
}

/** One chart owns the buffer. Fractional pans can change coordinates without
 * changing the set of samples. Always redraw with the current viewport scaler. */
internal class ChartSamples {
    private val scratch = ChartLodScratch()
    val indices: IntArray get() = scratch.output
    private var owner: TrendChartIndex? = null
    private var from = 0
    private var to = 0
    private var budget = 0
    private var selected = -1
    private var pulse = false
    private var count = 0

    fun update(index: TrendChartIndex, start: Int, end: Int, maxPoints: Int, selection: Int, forPulse: Boolean): Int {
        if (owner === index && from == start && to == end && budget == maxPoints &&
            selected == selection && pulse == forPulse) return count
        count = if (forPulse) index.queryPulseLod(start, end, maxPoints, selection, scratch)
            else index.queryBpLod(start, end, maxPoints, selection, scratch)
        owner = index
        from = start
        to = end
        budget = maxPoints
        selected = selection
        pulse = forPulse
        return count
    }
}
