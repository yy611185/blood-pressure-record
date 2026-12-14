package com.example.bloodpressurerecord.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.bloodpressurerecord.R
import com.example.bloodpressurerecord.domain.model.BpZone
import com.example.bloodpressurerecord.domain.model.BpZonePosition
import com.example.bloodpressurerecord.ui.LocalReducedMotion
import com.example.bloodpressurerecord.ui.common.appMotionColor
import com.example.bloodpressurerecord.ui.common.appMotionFloat
import com.example.bloodpressurerecord.ui.theme.AppMotion
import com.example.bloodpressurerecord.ui.theme.AppSpacing
import com.example.bloodpressurerecord.ui.theme.BloodPressureRecordTheme
import com.example.bloodpressurerecord.ui.theme.BpRangeDimensions
import com.example.bloodpressurerecord.ui.theme.LocalBpRangeColors

/** 只渲染已计算的位置。四段是等宽示意区间，并非线性 mmHg 刻度。 */
@Composable
fun BpRangeBar(
    state: BpRangeUiState,
    modifier: Modifier = Modifier
) {
    val ready = state as? BpRangeUiState.Ready
    val description = if (ready == null) {
        stringResource(R.string.bp_range_empty_description)
    } else {
        stringResource(R.string.bp_range_description, ready.sys, ready.dia, stringResource(ready.zoneLabelRes))
    }
    val palette = LocalBpRangeColors.current
    val markerColor = MaterialTheme.colorScheme.onSurface
    val reducedMotion = LocalReducedMotion.current
    val targetPercent = ready?.position?.percent ?: 2f
    // 系统在动画过程中关闭动画时，也必须在这一帧直接显示目标位置且不保留动画协程。
    val percent = appMotionFloat(
        targetValue = targetPercent,
        reducedMotion = reducedMotion,
        spec = AppMotion.springGentle(reducedMotion = false),
        label = "Bp range marker"
    )

    Column(modifier.fillMaxWidth().semantics { contentDescription = description }) {
        // 父级一次朗读完整读数；色块、三角形、重复标签不单独朗读。
        Column(Modifier.fillMaxWidth().clearAndSetSemantics {}) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(BpRangeDimensions.barHeight)
                    .clip(RoundedCornerShape(50))
                    .border(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(50)
                    )
            ) {
                BpZone.entries.forEach { zone ->
                    Box(Modifier.weight(1f).height(BpRangeDimensions.barHeight)
                        .background(if (ready == null) palette.empty else palette.segment(zone)))
                }
            }
            // Single drawWithCache replaces BoxWithConstraints (SubcomposeLayout) + per-draw Path allocation.
            Spacer(
                Modifier
                    .fillMaxWidth()
                    .height(BpRangeDimensions.markerRowHeight)
                    .drawWithCache {
                        val markerWidthPx = BpRangeDimensions.markerWidth.toPx()
                        val markerHeightPx = BpRangeDimensions.markerHeight.toPx()
                        val topOffsetPx = AppSpacing.xSmall.toPx()
                        val trianglePath = Path().apply {
                            moveTo(markerWidthPx / 2f, 0f)
                            lineTo(markerWidthPx, markerHeightPx)
                            lineTo(0f, markerHeightPx)
                            close()
                        }
                        onDrawBehind {
                            if (ready != null) {
                                val maxX = (size.width - markerWidthPx).coerceAtLeast(0f)
                                val leftX = (size.width * percent / 100f - markerWidthPx / 2f)
                                    .coerceIn(0f, maxX)
                                translate(left = leftX, top = topOffsetPx) {
                                    drawPath(trianglePath, markerColor)
                                }
                            }
                        }
                    }
            )
            Row(Modifier.fillMaxWidth()) {
                BpZone.entries.forEach { zone ->
                    val isActive = ready?.position?.zone == zone
                    val labelColor = appMotionColor(
                        targetValue = if (isActive) MaterialTheme.colorScheme.onSurface
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        reducedMotion = reducedMotion,
                        label = "bp_zone_label_color"
                    )
                    Text(
                        text = stringResource(zone.labelRes()),
                        modifier = Modifier.weight(1f),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = BpRangeDimensions.labelSize),
                        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
                        color = labelColor
                    )
                }
            }
        }
        if (ready == null) {
            Text(
                stringResource(R.string.bp_range_empty_hint),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = AppSpacing.small).clearAndSetSemantics {}
            )
        }
    }
}

internal fun BpZone.labelRes(): Int = when (this) {
    BpZone.LOW -> R.string.bp_zone_low
    BpZone.NORMAL -> R.string.bp_zone_normal
    BpZone.ELEVATED -> R.string.bp_zone_elevated
    BpZone.HIGH -> R.string.bp_zone_high
}

@Preview(name = "Empty · light", showBackground = true)
@Composable
private fun BpRangeEmptyPreview() = BpRangePreview(BpRangeUiState.Empty)

@Preview(name = "Normal · light", showBackground = true)
@Composable
private fun BpRangeNormalPreview() = BpRangePreview(previewState(BpZone.NORMAL, 119, 75, 0.96f, 49f))

@Preview(name = "Elevated · light", showBackground = true)
@Composable
private fun BpRangeElevatedPreview() = BpRangePreview(previewState(BpZone.ELEVATED, 130, 85, 0.5f, 62.5f))

@Preview(name = "High · light", showBackground = true)
@Composable
private fun BpRangeHighPreview() = BpRangePreview(previewState(BpZone.HIGH, 160, 100, 0.5f, 87.5f))

@Preview(name = "Empty · dark", showBackground = true)
@Composable
private fun BpRangeEmptyDarkPreview() = BpRangePreview(BpRangeUiState.Empty, dark = true)

@Preview(name = "Normal · dark", showBackground = true)
@Composable
private fun BpRangeNormalDarkPreview() = BpRangePreview(previewState(BpZone.NORMAL, 119, 75, 0.96f, 49f), dark = true)

@Preview(name = "Elevated · dark", showBackground = true)
@Composable
private fun BpRangeElevatedDarkPreview() = BpRangePreview(previewState(BpZone.ELEVATED, 130, 85, 0.5f, 62.5f), dark = true)

@Preview(name = "High · dark", showBackground = true)
@Composable
private fun BpRangeHighDarkPreview() = BpRangePreview(previewState(BpZone.HIGH, 160, 100, 0.5f, 87.5f), dark = true)

private fun previewState(zone: BpZone, sys: Int, dia: Int, offset: Float, percent: Float) =
    BpRangeUiState.Ready(sys, dia, BpZonePosition(zone, offset, percent), zone.labelRes())

@Composable
private fun BpRangePreview(state: BpRangeUiState, dark: Boolean = false) {
    BloodPressureRecordTheme(darkTheme = dark) {
        Surface { BpRangeBar(state, Modifier.padding(AppSpacing.large)) }
    }
}
