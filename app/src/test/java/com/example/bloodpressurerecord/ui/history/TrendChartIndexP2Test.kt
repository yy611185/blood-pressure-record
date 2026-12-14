package com.example.bloodpressurerecord.ui.history

import com.example.bloodpressurerecord.domain.model.TrendAggregation
import com.example.bloodpressurerecord.domain.model.TrendPoint
import org.junit.Assert.*
import org.junit.Test
import kotlin.system.measureNanoTime

class TrendChartIndexP2Test {
    private fun point(i: Int): TrendPoint {
        val time = i * 60_000L
        return TrendPoint("$i", time, time, time + 1, 110 + i % 53, 70 + i % 21,
            if (i % 7 == 0) null else 60 + i % 33, "NORMAL", i % 197 == 0, 1, TrendAggregation.RAW)
    }

    @Test
    fun tiedTimestampsSelectTheSmallestIdFromEitherDirection() {
        val time = 12345L
        val points = List(5000) { point(it).copy(timestamp = time) }.reversed()
        val index = TrendChartIndex.build(points)
        for (target in listOf(time - 1, time, time + 1)) {
            assertEquals("0", index.nearestPointInWindow(time, time, target)?.id)
        }
        assertNull(index.nearestPointInWindow(time + 1, time + 2, time))
    }

    @Test
    fun repeatedFramesAndViewportChangesMatchFreshSampling() {
        val raw = List(100_000, ::point)
        val index = TrendChartIndex.build(raw)
        assertSame(index.systolics, index.systolicMins)
        assertSame(index.systolics, index.systolicMaxs)
        assertSame(index.diastolics, index.diastolicMins)
        assertSame(index.diastolics, index.diastolicMaxs)
        assertSame(index.pulses, index.pulseMins)
        assertSame(index.pulses, index.pulseMaxs)
        assertEquals(raw.count { it.pulse != null }, index.pulseCount)
        val samples = ChartSamples()
        val reference = ChartLodScratch()
        fun compare(source: TrendChartIndex, start: Int, end: Int, budget: Int, selection: Int, pulse: Boolean) {
            val expected = if (pulse) source.queryPulseLod(start, end, budget, selection, reference)
                else source.queryBpLod(start, end, budget, selection, reference)
            repeat(2) {
                val actual = samples.update(source, start, end, budget, selection, pulse)
                assertEquals(expected, actual)
                assertArrayEquals(reference.output.copyOf(expected), samples.indices.copyOf(actual))
            }
        }
        for (pulse in listOf(false, true)) {
            compare(index, 0, raw.size, 600, -1, pulse)
            compare(index, 0, raw.size, 600, 313, pulse)
            compare(index, 0, raw.size, 800, 313, pulse)
            compare(index, 31, 713, 800, 313, pulse)
            compare(index, 31, 713, 80, 313, pulse)
            compare(index, 33, 720, 80, 313, pulse)
        }
        val ranged = TrendChartIndex.build(List(720) { i ->
            point(i).copy(aggregation = TrendAggregation.DAILY, systolicMax = if (i == 115) 220 else 170)
        })
        compare(ranged, 33, 720, 80, 313, true)
        compare(ranged, 33, 720, 80, 313, false)
        assertEquals(220, ranged.systolicMaxs[115])
        assertEquals(point(115).systolic, ranged.systolics[115])
        assertTrue(115 in samples.indices.take(samples.update(ranged, 33, 720, 80, 313, false)))
        // Benchmark only the sampling stage. Rendering and frame pacing need device tests.
        var checksum = 0L
        repeat(20) { index.queryBpLod(0, raw.size, 600, -1, reference) }
        val fresh = measureNanoTime {
            repeat(200) { checksum += index.queryBpLod(0, raw.size, 600, -1, reference) }
        }
        val cached = measureNanoTime {
            repeat(200) { checksum -= samples.update(index, 0, raw.size, 600, -1, false) }
        }
        assertEquals(0L, checksum)
        println("100k points, 200 identical sampling windows, freshNs=$fresh reusedNs=$cached")

        // Moving windows invalidate the cache. Compare every emitted index and
        // record latency separately from repeated frames.
        val durations = LongArray(200)
        for (frame in durations.indices) {
            val start = frame * 200
            val end = start + 50_000
            val selected = start + 451
            val expected = index.queryBpLod(start, end, 600, selected, reference)
            val actual: Int
            durations[frame] = measureNanoTime {
                actual = samples.update(index, start, end, 600, selected, false)
            }
            assertArrayEquals(reference.output.copyOf(expected), samples.indices.copyOf(actual))
            assertTrue(samples.indices.binarySearch(selected, 0, actual) >= 0)
            assertTrue(samples.indices.binarySearch((start + 196) / 197 * 197, 0, actual) >= 0)
        }
        durations.sort()
        println("50k visible, 200 moving windows, p50Ns=${durations[99]} p95Ns=${durations[189]} p99Ns=${durations[197]}")
    }
}
