package com.example.bloodpressurerecord.ui.history

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.unit.dp
import com.example.bloodpressurerecord.domain.model.TrendPoint
import com.example.bloodpressurerecord.domain.model.TrendRange
import com.example.bloodpressurerecord.domain.model.TrendYAxis
import kotlin.math.abs
import kotlinx.coroutines.withTimeoutOrNull

private enum class ChartGestureMode { PENDING, PANNING, ZOOMING, SCRUBBING }

internal class ChartGestureConfig(
    val longPressTimeoutMillis: Long,
    val doubleTapTimeoutMillis: Long,
    val doubleTapMinTimeMillis: Long,
    val touchSlop: Float,
    val tapSlop: Float
) {
    companion object {
        const val LONG_PRESS_MILLIS = 400L
    }
}

@Composable
internal fun rememberChartGestureConfig(): ChartGestureConfig {
    val density = LocalDensity.current
    val viewConfiguration = LocalViewConfiguration.current
    return remember(density, viewConfiguration) {
        ChartGestureConfig(
            longPressTimeoutMillis = ChartGestureConfig.LONG_PRESS_MILLIS,
            doubleTapTimeoutMillis = viewConfiguration.doubleTapTimeoutMillis,
            doubleTapMinTimeMillis = viewConfiguration.doubleTapMinTimeMillis,
            touchSlop = viewConfiguration.touchSlop,
            tapSlop = with(density) { TAP_SLOP_DP.dp.toPx() }
        )
    }
}

internal fun Modifier.trendChartPointerInput(
    chartIndex: TrendChartIndex,
    range: TrendRange,
    domainStart: Long,
    domainEnd: Long,
    viewport: TrendTimeViewportState,
    densityScale: Float,
    chartGeometry: () -> ChartGeometry,
    yAxis: () -> TrendYAxis,
    selectedPoint: () -> TrendPoint?,
    onPointSelected: (TrendPoint?) -> Unit,
    controller: TrendChartController?,
    gestureConfig: ChartGestureConfig,
    haptics: androidx.compose.ui.hapticfeedback.HapticFeedback,
    showSystolic: Boolean,
    showDiastolic: Boolean,
    pulseMode: Boolean,
    nodeTouchRadiusPx: Float,
    minSpanRatio: () -> Double
): Modifier = this
    .pointerInput(
        chartIndex, range, domainStart, domainEnd, showSystolic, showDiastolic, pulseMode,
        densityScale, viewport, controller, gestureConfig, haptics
    ) {
        var lastTapAt = 0L
        var lastTapPosition = Offset(-10_000f, -10_000f)

        fun currentProjection(): ChartProjection = ChartProjection(
            geometry = chartGeometry(),
            domainStart = domainStart,
            domainEnd = domainEnd,
            startRatio = viewport.startRatio,
            endRatio = viewport.endRatio,
            yAxis = yAxis()
        )

        fun scrubTo(x: Float) {
            val current = currentProjection()
            val clampedX = x.coerceIn(current.geometry.left, current.geometry.right)
            val nearest = chartIndex.nearestPointInWindow(
                windowStart = viewport.startMillis(),
                windowEnd = viewport.endMillis(),
                targetTimestamp = current.timeAtX(clampedX)
            ) ?: return
            if (nearest.id != selectedPoint()?.id) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            }
            onPointSelected(nearest)
        }

        fun handleTap(position: Offset) {
            val current = currentProjection()
            val start = viewport.startMillis()
            val end = viewport.endMillis()
            val tapped = if (pulseMode) chartIndex.hitTestPulse(
                projection = current,
                windowStart = start,
                windowEnd = end,
                x = position.x,
                y = position.y,
                touchRadiusPx = nodeTouchRadiusPx
            ) else chartIndex.hitTestBp(
                projection = current,
                windowStart = start,
                windowEnd = end,
                x = position.x,
                y = position.y,
                showSystolic = showSystolic,
                showDiastolic = showDiastolic,
                touchRadiusPx = nodeTouchRadiusPx
            )
            // 再按已选中的节点可取消固定十字线
            if (tapped != null && tapped.id == selectedPoint()?.id) {
                onPointSelected(null)
            } else {
                onPointSelected(tapped)
            }
        }

        fun resetViewport() {
            if (controller != null) {
                controller.reset()
                onPointSelected(null)
            } else {
                viewport.resetToDefault()
                onPointSelected(null)
            }
        }

        fun resolveTap(position: Offset, tapUptimeMillis: Long) {
            val isDoubleTap = lastTapAt != 0L &&
                tapUptimeMillis - lastTapAt in
                gestureConfig.doubleTapMinTimeMillis..gestureConfig.doubleTapTimeoutMillis &&
                (position - lastTapPosition).getDistance() <= gestureConfig.touchSlop
            if (isDoubleTap) {
                lastTapAt = 0L
                resetViewport()
            } else {
                lastTapAt = tapUptimeMillis
                lastTapPosition = position
                handleTap(position)
            }
        }

        fun applyTransform(event: PointerEvent, zoomChange: Float, pan: Offset) {
            val current = currentProjection()
            if (event.changes.size > 1 && abs(zoomChange - 1f) > 0.001f) {
                val centroid = event.calculateCentroid(useCurrent = true)
                val positionInPlot =
                    ((centroid.x - current.geometry.left) / current.geometry.plotWidth)
                        .toDouble()
                val focusRatio = positionInPlot.coerceIn(0.0, 1.0)
                viewport.zoomBy(
                    zoomChange = zoomChange,
                    focusRatio = focusRatio,
                    minSpanRatio = minSpanRatio(),
                    persist = false
                )
            }
            if (pan.x != 0f) {
                val deltaRatio = -pan.x.toDouble() / current.geometry.plotWidth *
                    viewport.spanRatio
                viewport.panBy(deltaRatio, persist = false)
            }
            event.changes.forEach { it.consume() }
        }

        awaitEachGesture {
            val down = awaitFirstDown()
            // 手指按下瞬间立即打断按钮触发的在途视窗过渡，确保手势 0ms 直接跟手
            viewport.cancelAnimation()
            var mode = ChartGestureMode.PENDING
            var singlePointerMovement = 0f
            var releasedNormally = false
            var didTransform = false
            val downAt = SystemClock.uptimeMillis()

            try {
                while (true) {
                    val event = if (mode == ChartGestureMode.PENDING) {
                        val remaining =
                            gestureConfig.longPressTimeoutMillis -
                                (SystemClock.uptimeMillis() - downAt)
                        if (remaining > 0) {
                            withTimeoutOrNull(remaining) { awaitPointerEvent() }
                        } else {
                            null
                        }
                    } else {
                        awaitPointerEvent()
                    }

                    if (event == null) {
                        if (singlePointerMovement > gestureConfig.touchSlop) break
                        mode = ChartGestureMode.SCRUBBING
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        scrubTo(down.position.x)
                        continue
                    }

                    val pressed = event.changes.filter { it.pressed }
                    if (pressed.isEmpty()) {
                        releasedNormally = event.changes.any { it.id == down.id && it.changedToUp() }
                        break
                    }
                    val pointerCount = pressed.size
                    if (pointerCount == 1 &&
                        (mode == ChartGestureMode.PENDING ||
                            mode == ChartGestureMode.SCRUBBING)
                    ) {
                        singlePointerMovement += event.calculatePan().getDistance()
                    }

                    when (mode) {
                        ChartGestureMode.PENDING -> {
                            val displacement = pressed.first().position - down.position
                            val zoomChange = event.calculateZoom()
                            val dragIntent = TrendChartMath.dragIntent(
                                displacement.x, displacement.y, gestureConfig.touchSlop,
                                viewport.zoom > TrendChartMath.PAN_ZOOM_THRESHOLD
                            )
                            when {
                                pointerCount > 1 || abs(zoomChange - 1f) > 0.005f -> {
                                    mode = ChartGestureMode.ZOOMING
                                    didTransform = true
                                    applyTransform(event, zoomChange, Offset.Zero)
                                }
                                dragIntent == ChartDragIntent.PAN -> {
                                    mode = ChartGestureMode.PANNING
                                    didTransform = true
                                    applyTransform(event, 1f, Offset(displacement.x, 0f))
                                }
                                dragIntent == ChartDragIntent.YIELD -> {
                                    break
                                }
                            }
                        }

                        ChartGestureMode.PANNING -> {
                            didTransform = true
                            applyTransform(event, 1f, event.calculatePan())
                        }

                        ChartGestureMode.ZOOMING -> {
                            didTransform = true
                            applyTransform(
                                event,
                                event.calculateZoom(),
                                event.calculatePan()
                            )
                        }

                        ChartGestureMode.SCRUBBING -> {
                            scrubTo(pressed.first().position.x)
                            event.changes.forEach { it.consume() }
                        }
                    }
                    // A parent may claim vertical movement later in the Main pass.
                    if (mode == ChartGestureMode.PENDING &&
                        awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }
                    ) break
                }
            } finally {
                if (didTransform) viewport.commitWindowChange()
            }

            if (releasedNormally && mode == ChartGestureMode.PENDING &&
                singlePointerMovement <= gestureConfig.tapSlop
            ) {
                resolveTap(down.position, down.uptimeMillis)
            }
        }
    }

private const val TAP_SLOP_DP = 8f
