package com.example.bloodpressurerecord.ui.common

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.invalidateLayer
import androidx.compose.ui.node.invalidateSemantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.bloodpressurerecord.R
import com.example.bloodpressurerecord.ui.LocalReducedMotion
import com.example.bloodpressurerecord.ui.theme.AppDimensions
import com.example.bloodpressurerecord.ui.theme.AppMotion
import com.example.bloodpressurerecord.ui.theme.AppSpacing
import com.example.bloodpressurerecord.ui.theme.BloodPressureVisualStatus
import com.example.bloodpressurerecord.ui.theme.LocalBpGradePalette
import com.example.bloodpressurerecord.ui.theme.bloodPressureChipColors
import com.example.bloodpressurerecord.ui.theme.style
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 供无障碍与焦点自动化测试断言自定义控件当前是否呈现可见焦点环。 */
internal val FocusRingVisibleKey = SemanticsPropertyKey<Boolean>("FocusRingVisible")

/**
 * 贴合控件圆角的键盘 / D-pad 焦点指示器：
 * - 供移除了默认 Ripple（`indication = null`）或自定义裁剪层级的交互控件使用；
 * - 焦点出现与离开均为 0ms 即刻绘制，不启动动画协程，在常规模式与 0x 减少动态效果下一致响应。
 */
@Composable
fun Modifier.focusRing(
    interactionSource: InteractionSource,
    shape: Shape,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.primary,
    strokeWidth: Dp = 2.dp,
    inset: Dp = 1.dp,
    fillAlpha: Float = 0.08f
): Modifier = this.then(
    FocusRingElement(
        interactionSource = interactionSource,
        shape = shape,
        enabled = enabled,
        color = color,
        strokeWidth = strokeWidth,
        inset = inset,
        fillAlpha = fillAlpha
    )
)

private data class FocusRingElement(
    val interactionSource: InteractionSource,
    val shape: Shape,
    val enabled: Boolean,
    val color: Color,
    val strokeWidth: Dp,
    val inset: Dp,
    val fillAlpha: Float
) : ModifierNodeElement<FocusRingNode>() {
    override fun create(): FocusRingNode = FocusRingNode(
        interactionSource = interactionSource,
        shape = shape,
        enabled = enabled,
        color = color,
        strokeWidth = strokeWidth,
        inset = inset,
        fillAlpha = fillAlpha
    )

    override fun update(node: FocusRingNode) {
        node.update(
            interactionSource = interactionSource,
            shape = shape,
            enabled = enabled,
            color = color,
            strokeWidth = strokeWidth,
            inset = inset,
            fillAlpha = fillAlpha
        )
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "focusRing"
        properties["enabled"] = enabled
        properties["strokeWidth"] = strokeWidth
        properties["inset"] = inset
    }
}

private class FocusRingNode(
    private var interactionSource: InteractionSource,
    private var shape: Shape,
    private var enabled: Boolean,
    private var color: Color,
    private var strokeWidth: Dp,
    private var inset: Dp,
    private var fillAlpha: Float
) : Modifier.Node(), DrawModifierNode, SemanticsModifierNode {
    private var isFocused = false
    private var collectJob: Job? = null

    override fun onAttach() {
        startCollecting()
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
        isFocused = false
    }

    fun update(
        interactionSource: InteractionSource,
        shape: Shape,
        enabled: Boolean,
        color: Color,
        strokeWidth: Dp,
        inset: Dp,
        fillAlpha: Float
    ) {
        val sourceChanged = this.interactionSource != interactionSource
        val enabledChanged = this.enabled != enabled
        this.interactionSource = interactionSource
        this.shape = shape
        this.enabled = enabled
        this.color = color
        this.strokeWidth = strokeWidth
        this.inset = inset
        this.fillAlpha = fillAlpha
        if (sourceChanged && isAttached) {
            startCollecting()
        } else if (enabledChanged) {
            invalidateSemantics()
        }
        invalidateDraw()
    }

    private fun startCollecting() {
        collectJob?.cancel()
        setFocused(false)
        val source = interactionSource
        collectJob = coroutineScope.launch {
            val focuses = ArrayList<FocusInteraction.Focus>(2)
            source.interactions.collect { interaction ->
                when (interaction) {
                    is FocusInteraction.Focus -> focuses.add(interaction)
                    is FocusInteraction.Unfocus -> focuses.remove(interaction.focus)
                }
                setFocused(focuses.isNotEmpty())
            }
        }
    }

    private fun setFocused(focused: Boolean) {
        if (isFocused != focused) {
            isFocused = focused
            invalidateSemantics()
            invalidateDraw()
        }
    }

    override fun SemanticsPropertyReceiver.applySemantics() {
        this[FocusRingVisibleKey] = enabled && isFocused
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (!enabled || !isFocused) return
        val strokePx = strokeWidth.toPx()
        val insetPx = inset.toPx() + strokePx / 2f
        val drawWidth = (size.width - insetPx * 2f).coerceAtLeast(0f)
        val drawHeight = (size.height - insetPx * 2f).coerceAtLeast(0f)
        if (drawWidth <= 0f || drawHeight <= 0f) return
        val outline = shape.createOutline(Size(drawWidth, drawHeight), layoutDirection, this)
        translate(left = insetPx, top = insetPx) {
            if (fillAlpha > 0f) {
                drawOutline(outline = outline, color = color.copy(alpha = fillAlpha))
            }
            drawOutline(
                outline = outline,
                color = color,
                style = Stroke(width = strokePx)
            )
        }
    }
}

internal const val ReducedMotionPressedAlpha = 0.84f

/**
 * 零重排、零闲置协程按压缩放修饰符（Modifier.Node 实现）：
 * - 仅在真正按下/松开时懒启动弹簧动画，静止态 0 Animatable、0 组合订阅、0 重组；
 * - 0x 减少动态效果下不启动弹簧协程，直接提供 0ms alpha = 0.84f 瞬时按压反馈。
 */
@Composable
fun Modifier.pressableScale(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.97f
): Modifier {
    if (!enabled) return this
    val reducedMotion = LocalReducedMotion.current
    return this.then(
        PressableScaleElement(
            interactionSource = interactionSource,
            pressedScale = pressedScale,
            reducedMotion = reducedMotion
        )
    )
}

private data class PressableScaleElement(
    val interactionSource: InteractionSource,
    val pressedScale: Float,
    val reducedMotion: Boolean
) : ModifierNodeElement<PressableScaleNode>() {
    override fun create(): PressableScaleNode = PressableScaleNode(
        interactionSource = interactionSource,
        pressedScale = pressedScale,
        reducedMotion = reducedMotion
    )

    override fun update(node: PressableScaleNode) {
        node.update(interactionSource, pressedScale, reducedMotion)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "pressableScale"
        properties["pressedScale"] = pressedScale
        properties["reducedMotion"] = reducedMotion
    }
}

private class PressableScaleNode(
    private var interactionSource: InteractionSource,
    private var pressedScale: Float,
    private var reducedMotion: Boolean
) : Modifier.Node(), LayoutModifierNode {
    private var isPressed = false
    private var currentScale = 1f
    private var collectJob: Job? = null
    private var animJob: Job? = null
    private var scaleAnim: Animatable<Float, *>? = null

    override fun onAttach() {
        startCollecting()
    }

    override fun onDetach() {
        collectJob?.cancel()
        collectJob = null
        animJob?.cancel()
        animJob = null
        isPressed = false
        currentScale = 1f
    }

    fun update(
        interactionSource: InteractionSource,
        pressedScale: Float,
        reducedMotion: Boolean
    ) {
        val sourceChanged = this.interactionSource != interactionSource
        val motionChanged = this.reducedMotion != reducedMotion
        this.interactionSource = interactionSource
        this.pressedScale = pressedScale
        this.reducedMotion = reducedMotion
        if (sourceChanged && isAttached) {
            startCollecting()
        } else if (motionChanged) {
            if (reducedMotion) {
                animJob?.cancel()
                animJob = null
                currentScale = 1f
            }
            invalidateLayer()
        }
    }

    private fun startCollecting() {
        collectJob?.cancel()
        animJob?.cancel()
        isPressed = false
        currentScale = 1f
        val source = interactionSource
        collectJob = coroutineScope.launch {
            val presses = ArrayList<PressInteraction.Press>(2)
            source.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> presses.add(interaction)
                    is PressInteraction.Release -> presses.remove(interaction.press)
                    is PressInteraction.Cancel -> presses.remove(interaction.press)
                }
                setPressed(presses.isNotEmpty())
            }
        }
    }

    private fun setPressed(pressed: Boolean) {
        if (isPressed == pressed) return
        isPressed = pressed
        if (reducedMotion) {
            animJob?.cancel()
            currentScale = 1f
            invalidateLayer()
            return
        }
        val target = if (pressed) pressedScale else 1f
        val anim = scaleAnim ?: Animatable(currentScale).also { scaleAnim = it }
        animJob?.cancel()
        animJob = coroutineScope.launch {
            anim.animateTo(target, AppMotion.springPress(reducedMotion = false)) {
                currentScale = value
                invalidateLayer()
            }
        }
    }

    override fun MeasureScope.measure(
        measurable: Measurable,
        constraints: Constraints
    ): MeasureResult {
        val placeable = measurable.measure(constraints)
        return layout(placeable.width, placeable.height) {
            placeable.placeWithLayer(0, 0) {
                if (reducedMotion) {
                    scaleX = 1f
                    scaleY = 1f
                    alpha = if (isPressed) ReducedMotionPressedAlpha else 1f
                } else {
                    scaleX = currentScale
                    scaleY = currentScale
                    alpha = 1f
                }
            }
        }
    }
}

@Composable
internal fun appMotionColor(
    targetValue: Color,
    reducedMotion: Boolean,
    label: String,
    duration: Int = AppMotion.Fast
): Color = if (reducedMotion) targetValue else {
    animateColorAsState(targetValue, AppMotion.colorSpec(false, duration), label = label).value
}

@Composable
internal fun appMotionFloat(
    targetValue: Float,
    reducedMotion: Boolean,
    spec: FiniteAnimationSpec<Float>,
    label: String
): Float = if (reducedMotion) targetValue else {
    animateFloatAsState(targetValue, spec, label = label).value
}

@Composable
fun AppPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    content: (@Composable RowScope.() -> Unit)? = null
) {
    val reducedMotion = LocalReducedMotion.current
    val interactionSource = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    val containerColor = appMotionColor(
        targetValue = if (enabled) colors.primary else colors.surfaceContainerHighest,
        reducedMotion = reducedMotion,
        label = "primary_btn_container"
    )
    val contentColor = appMotionColor(
        targetValue = if (enabled) colors.onPrimary else colors.onSurfaceVariant,
        reducedMotion = reducedMotion,
        label = "primary_btn_content"
    )
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier
            .heightIn(min = AppDimensions.primaryButtonHeight)
            .pressableScale(interactionSource, enabled = enabled),
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = containerColor,
            disabledContentColor = contentColor
        ),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = if (enabled) 3.dp else 0.dp),
        contentPadding = PaddingValues(horizontal = AppSpacing.xLarge, vertical = 12.dp)
    ) {
        if (content != null) {
            content()
        } else {
            if (icon != null) {
                Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(22.dp))
                Spacer(modifier = Modifier.width(AppSpacing.small))
            }
            Text(text, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
fun AppSecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val reducedMotion = LocalReducedMotion.current
    val interactionSource = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    val containerColor = appMotionColor(
        targetValue = if (enabled) colors.surfaceVariant else colors.surfaceContainerLow,
        reducedMotion = reducedMotion,
        label = "secondary_btn_container"
    )
    val contentColor = appMotionColor(
        targetValue = if (enabled) colors.onSurface else colors.onSurfaceVariant,
        reducedMotion = reducedMotion,
        label = "secondary_btn_content"
    )
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier
            .heightIn(min = AppDimensions.primaryButtonHeight)
            .pressableScale(interactionSource, enabled = enabled),
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor,
            disabledContainerColor = containerColor,
            disabledContentColor = contentColor
        ),
        elevation = ButtonDefaults.buttonElevation(0.dp)
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun AppDangerButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val interactionSource = remember { MutableInteractionSource() }
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interactionSource,
        modifier = modifier
            .heightIn(min = AppDimensions.primaryButtonHeight)
            .pressableScale(interactionSource, enabled = enabled),
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer
        ),
        elevation = ButtonDefaults.buttonElevation(0.dp)
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun DataCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    containerColor: Color = MaterialTheme.colorScheme.surface,
    content: @Composable () -> Unit
) {
    val interactionSource = if (onClick != null) remember { MutableInteractionSource() } else null
    val clickModifier = if (onClick != null && interactionSource != null) {
        // 触控与焦点节点置于 pressableScale 之外，保证按住边缘时不因视觉内缩丢失命中坐标。
        Modifier
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .pressableScale(interactionSource, pressedScale = 0.985f)
            .focusRing(interactionSource, MaterialTheme.shapes.large)
    } else {
        Modifier
    }
    // 原稿 26dp 圆角、奶白卡片与轻微投影；水波纹置于 Card 内部裁剪层，随视觉同步缩放且不溢出直角。
    Card(
        modifier = modifier
            .fillMaxWidth()
            .then(clickModifier),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (interactionSource != null) {
                        Modifier.indication(interactionSource, LocalIndication.current)
                    } else {
                        Modifier
                    }
                )
                .padding(AppDimensions.cardPadding)
        ) {
            content()
        }
    }
}

@Composable
fun StatusChip(
    text: String,
    isAbnormal: Boolean,
    modifier: Modifier = Modifier,
    status: BloodPressureVisualStatus? = null
) {
    val resolvedStatus = status ?: if (isAbnormal) BloodPressureVisualStatus.HIGH else BloodPressureVisualStatus.NORMAL
    val chip = bloodPressureChipColors(text, resolvedStatus, MaterialTheme.colorScheme, LocalBpGradePalette.current)
    val container = chip.container
    val content = chip.content
    val dot = chip.dot

    Row(
        modifier = modifier
            .background(color = container, shape = RoundedCornerShape(50))
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (resolvedStatus == BloodPressureVisualStatus.HIGH_RISK || text.contains("高风险")) {
            Icon(
                imageVector = BloodPressureVisualStatus.HIGH_RISK.style(MaterialTheme.colorScheme).icon,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(15.dp)
            )
            Spacer(Modifier.width(AppSpacing.xSmall))
        } else {
            Box(Modifier.size(9.dp).background(dot, CircleShape))
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = content,
            fontWeight = FontWeight.Bold
        )
    }
}

/** 全应用唯一的 48dp 顶栏返回按钮（取代旧 AppBackButton）。 */
@Composable
fun AppBackIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AppTopBarIconButton(
        icon = Icons.Default.ChevronLeft,
        contentDescription = stringResource(R.string.back),
        onClick = onClick,
        modifier = modifier
    )
}

/**
 * 与左侧返回键同系的顶栏柔和圆角图标按钮：
 * surfaceContainerHighest 底座、16.dp 圆角、48.dp 热区、无多余阴影、可见右缘自然贴齐 20.dp 页面轴线。
 */
@Composable
fun AppTopBarIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val reducedMotion = LocalReducedMotion.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val background = appMotionColor(
        targetValue = if (pressed && enabled) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        reducedMotion = reducedMotion,
        duration = AppMotion.Micro,
        label = "topbar_icon_btn_bg"
    )
    val shape = MaterialTheme.shapes.small
    Box(
        modifier = modifier
            .size(AppDimensions.minimumTouchTarget)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .pressableScale(interactionSource, enabled = enabled, pressedScale = 0.93f)
            .clip(shape)
            .background(background)
            .focusRing(interactionSource, shape, enabled = enabled),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
            }
        )
    }
}

/**
 * 与 AppBackIconButton 同系的顶栏右侧柔和浅底圆角动作按钮（如趋势页「全屏」）：
 * 保持 >= 48.dp 触控热区、surfaceContainerHighest 16.dp 底座，可见右缘直接对齐页面 20.dp 右基准线。
 */
@Composable
fun AppTopBarActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true
) {
    val reducedMotion = LocalReducedMotion.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val background = appMotionColor(
        targetValue = if (pressed && enabled) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        reducedMotion = reducedMotion,
        duration = AppMotion.Micro,
        label = "topbar_action_btn_bg"
    )
    val contentColor = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    }
    val shape = MaterialTheme.shapes.small
    Row(
        modifier = modifier
            .defaultMinSize(
                minWidth = AppDimensions.minimumTouchTarget,
                minHeight = AppDimensions.minimumTouchTarget
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .pressableScale(interactionSource, enabled = enabled, pressedScale = 0.94f)
            .clip(shape)
            .background(background)
            .focusRing(interactionSource, shape, enabled = enabled)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp)
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = contentColor,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
fun AppTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    hideOnScroll: HideOnScrollState? = null,
    actions: @Composable () -> Unit = {},
    titleContent: (@Composable () -> Unit)? = null
) {
    val collapseModifier = if (hideOnScroll != null) {
        Modifier
            .clipToBounds()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                hideOnScroll.barHeightPx = placeable.height.toFloat()
                val offset = hideOnScroll.offsetPx.roundToInt()
                layout(placeable.width, (placeable.height + offset).coerceAtLeast(0)) {
                    placeable.place(0, offset)
                }
            }
    } else {
        Modifier
    }
    Row(
        modifier = collapseModifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .padding(horizontal = AppDimensions.pageHorizontalPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (onBack != null) {
            AppBackIconButton(onClick = onBack)
            Spacer(modifier = Modifier.width(AppSpacing.large))
        }

        if (titleContent != null) {
            Box(Modifier.weight(1f)) { titleContent() }
        } else Text(
            text = title,
            style = if (onBack != null) {
                MaterialTheme.typography.titleLarge
            } else {
                MaterialTheme.typography.headlineLarge
            },
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.weight(1f)
        )

        actions()
    }
}

enum class SegmentedPillSize {
    /** 一级主分段：保留 16.sp 适老字号 + primaryContainer 浅陶土色滑块。 */
    Primary,
    /** 次级紧凑分段：13.sp + surface 抬升滑块，与上方主分段拉开层次。 */
    Compact
}

/**
 * 暖阳配色的公共分段胶囊选择器（支持 Primary / Compact 双规格）：
 * - 单一共享弹簧滑块跟手滑移（中途连点实时转向，支持单行与多行自适应网格坐标插值）；
 * - 窄屏大字（如 360dp × 2.0x）下对多项（如 5 项周期条）采用均衡多行自适应排布（如 3+2 / 2+2+1），
 *   避免 5 项全纵向堆叠成超高柱，同时保证每一项热区 >= 48dp 且文字完整不裁切。
 */
@Composable
fun SegmentedPillGroup(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    size: SegmentedPillSize = SegmentedPillSize.Primary,
    horizontalPadding: Dp = if (size == SegmentedPillSize.Primary) 16.dp else 10.dp,
    enabled: Boolean = true
) {
    if (options.isEmpty()) return
    val reducedMotion = LocalReducedMotion.current
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val clampedIndex = selectedIndex.coerceIn(0, options.lastIndex)

    val sliderColor = when (size) {
        SegmentedPillSize.Primary -> colors.primaryContainer
        SegmentedPillSize.Compact -> colors.surface
    }
    val selectedTextColor = when (size) {
        SegmentedPillSize.Primary -> colors.onPrimaryContainer
        SegmentedPillSize.Compact -> colors.onSurface
    }
    val labelStyle = when (size) {
        SegmentedPillSize.Primary -> MaterialTheme.typography.labelLarge.copy(
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold
        )
        SegmentedPillSize.Compact -> MaterialTheme.typography.labelMedium.copy(
            fontWeight = FontWeight.Bold
        )
    }
    val maxOptionWidthPx = remember(options, density.fontScale, density.density, labelStyle) {
        options.maxOf { option ->
            textMeasurer.measure(
                text = option,
                style = labelStyle,
                maxLines = 1,
                softWrap = false
            ).size.width
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(colors.surfaceVariant)
            .padding(SegmentedPillGap)
    ) {
        val count = options.size
        val gapPx = with(density) { SegmentedPillGap.toPx() }
        val innerWidthPx = with(density) { maxWidth.toPx() }
        val minCompactPaddingPx = with(density) { 2.dp.toPx() }
        val roundingSlackPx = with(density) { 6.dp.toPx() }
        val minTouchWidthPx = with(density) { AppDimensions.minimumTouchTarget.toPx() }
        val requiredItemWidthPx = maxOf(
            minTouchWidthPx,
            maxOptionWidthPx + minCompactPaddingPx * 2f + roundingSlackPx
        )
        val maxCols = (count downTo 1).firstOrNull { cols ->
            val candidateWidth = ((innerWidthPx - gapPx * (cols - 1)).coerceAtLeast(0f)) / cols
            candidateWidth >= requiredItemWidthPx
        } ?: 1

        val rowCount = ((count + maxCols - 1) / maxCols).coerceAtLeast(1)
        val baseCols = count / rowCount
        val extraCols = count % rowCount
        val rows = remember(count, rowCount, baseCols, extraCols) {
            buildList {
                var cursor = 0
                repeat(rowCount) { r ->
                    val colsInRow = baseCols + if (r < extraCols) 1 else 0
                    add((cursor until (cursor + colsInRow)).toList())
                    cursor += colsInRow
                }
            }
        }

        val selectedRowIdx = rows.indexOfFirst { clampedIndex in it }.coerceAtLeast(0)
        val selectedColIdx = rows[selectedRowIdx].indexOf(clampedIndex).coerceAtLeast(0)
        val selectedRowCols = rows[selectedRowIdx].size.coerceAtLeast(1)
        val targetWidthPx = ((innerWidthPx - gapPx * (selectedRowCols - 1)).coerceAtLeast(0f)) / selectedRowCols
        val targetLeftPx = selectedColIdx * (targetWidthPx + gapPx)
        val targetRowFloat = selectedRowIdx.toFloat()

        val animLeftState = if (reducedMotion) null else animateFloatAsState(
            targetValue = targetLeftPx,
            animationSpec = AppMotion.springSnappy(reducedMotion = false),
            label = "segment_slider_x"
        )
        val animWidthState = if (reducedMotion) null else animateFloatAsState(
            targetValue = targetWidthPx,
            animationSpec = AppMotion.springSnappy(reducedMotion = false),
            label = "segment_slider_w"
        )
        val animRowState = if (reducedMotion) null else animateFloatAsState(
            targetValue = targetRowFloat,
            animationSpec = AppMotion.springSnappy(reducedMotion = false),
            label = "segment_slider_row"
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    val currentX = animLeftState?.value ?: targetLeftPx
                    val currentW = animWidthState?.value ?: targetWidthPx
                    val currentRow = animRowState?.value ?: targetRowFloat
                    val rowHeight = ((this.size.height - gapPx * (rowCount - 1)).coerceAtLeast(0f)) / rowCount
                    val y = (rowHeight + gapPx) * currentRow
                    val radiusPx = 16.dp.toPx()
                    drawRoundRect(
                        color = sliderColor,
                        topLeft = Offset(currentX, y),
                        size = Size(currentW.coerceAtMost(this.size.width), rowHeight),
                        cornerRadius = CornerRadius(radiusPx, radiusPx)
                    )
                },
            verticalArrangement = Arrangement.spacedBy(SegmentedPillGap)
        ) {
            rows.forEach { rowIndices ->
                val colsInThisRow = rowIndices.size.coerceAtLeast(1)
                val rowCellWidthPx = ((innerWidthPx - gapPx * (colsInThisRow - 1)).coerceAtLeast(0f)) / colsInThisRow
                val effectiveHorizontalPadding = if (colsInThisRow == 1) {
                    horizontalPadding
                } else {
                    val sparePerSidePx = ((rowCellWidthPx - maxOptionWidthPx - roundingSlackPx) / 2f)
                        .coerceAtLeast(minCompactPaddingPx)
                    minOf(horizontalPadding, with(density) { sparePerSidePx.toDp() })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(SegmentedPillGap)
                ) {
                    rowIndices.forEach { index ->
                        SegmentedPillOption(
                            option = options[index],
                            labelStyle = labelStyle,
                            sizeVariant = size,
                            selectedTextColor = selectedTextColor,
                            selected = index == clampedIndex,
                            enabled = enabled,
                            reducedMotion = reducedMotion,
                            horizontalPadding = effectiveHorizontalPadding,
                            onClick = { onSelect(index) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SegmentedPillOption(
    option: String,
    labelStyle: TextStyle,
    sizeVariant: SegmentedPillSize,
    selectedTextColor: Color,
    selected: Boolean,
    enabled: Boolean,
    reducedMotion: Boolean,
    horizontalPadding: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val targetTextColor = when {
        !enabled && selected -> selectedTextColor.copy(alpha = 0.6f)
        !enabled -> colors.onSurfaceVariant.copy(alpha = 0.6f)
        selected -> selectedTextColor
        else -> colors.onSurfaceVariant
    }
    val textColor = appMotionColor(
        targetValue = targetTextColor,
        reducedMotion = reducedMotion,
        label = "Segment text"
    )
    val interactionSource = remember { MutableInteractionSource() }
    val optionShape = MaterialTheme.shapes.small
    val selectedWeight = if (sizeVariant == SegmentedPillSize.Compact) FontWeight.Bold else FontWeight.SemiBold
    Box(
        modifier = modifier
            .heightIn(min = AppDimensions.minimumTouchTarget)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick
            )
            .pressableScale(interactionSource, enabled = enabled, pressedScale = 0.96f)
            .clip(optionShape)
            .focusRing(interactionSource, optionShape, enabled = enabled)
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = option,
            style = labelStyle.copy(
                fontWeight = if (selected) selectedWeight else FontWeight.Medium
            ),
            color = textColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Visible
        )
    }
}

/** 分段胶囊的内外边距（外框与内部选中块共用，保证选中态与外框同心）。 */
private val SegmentedPillGap = 4.dp

/**
 * 轻量紧凑操作胶囊（脱离 M3 TextButton 64.dp 最小宽约束，保持 >= 48dp × 48dp 触控热区），
 * 配合 FlowRow 用于趋势选点操作栏等高密度操作区，正常字号紧凑单行排布、大字号自然折行。
 */
@Composable
fun AppCompactActionPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    horizontalPadding: Dp = 6.dp
) {
    val reducedMotion = LocalReducedMotion.current
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pillShape = CircleShape
    val containerColor = appMotionColor(
        targetValue = when {
            !enabled -> colors.surfaceVariant.copy(alpha = 0.38f)
            pressed -> colors.primaryContainer
            else -> colors.surfaceVariant.copy(alpha = 0.72f)
        },
        reducedMotion = reducedMotion,
        duration = AppMotion.Micro,
        label = "compact_action_pill_bg"
    )
    val contentColor = appMotionColor(
        targetValue = if (enabled) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.42f),
        reducedMotion = reducedMotion,
        duration = AppMotion.Micro,
        label = "compact_action_pill_fg"
    )
    Box(
        modifier = modifier
            .defaultMinSize(
                minWidth = AppDimensions.minimumTouchTarget,
                minHeight = AppDimensions.minimumTouchTarget
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .pressableScale(interactionSource, enabled = enabled, pressedScale = 0.95f)
            .focusRing(interactionSource, pillShape, enabled = enabled),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .padding(vertical = 6.dp)
                .defaultMinSize(
                    minWidth = AppDimensions.minimumTouchTarget,
                    minHeight = 36.dp
                )
                .clip(pillShape)
                .background(containerColor)
                .indication(interactionSource, LocalIndication.current)
                .padding(horizontal = horizontalPadding, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = contentColor,
                softWrap = true
            )
        }
    }
}

/** 暖阳设计的 46dp 圆形图标底座，用于设置列表等。 */
@Composable
fun RoundIconBadge(
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
        Box(
            modifier = modifier
                .size(46.dp)
                .background(containerColor, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(22.dp)
            )
        }
    }

/**
 * 与 UpdateDialog 一致的纵向全宽三动作确认弹窗（仅用于「未保存离开确认」与「清空所有本地数据确认」两处三动作弹窗）：
 * - 整窗可滚动，360dp × 2.0x 大字号下绝不横向挤压或裁切操作按钮；
 * - 按操作风险从安全到破坏性自上而下排布，破坏性操作显式采用 error 警示色。
 */
@Composable
fun AppThreeActionDialog(
    title: String,
    onDismissRequest: () -> Unit,
    primaryText: String,
    onPrimaryClick: () -> Unit,
    secondaryText: String,
    onSecondaryClick: () -> Unit,
    destructiveText: String,
    onDestructiveClick: () -> Unit,
    primaryEnabled: Boolean = true,
    secondaryEnabled: Boolean = true,
    destructiveEnabled: Boolean = true,
    bodyContent: @Composable () -> Unit
) {
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.85f).dp
    val destructiveInteraction = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onDismissRequest) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight),
            shape = MaterialTheme.shapes.extraLarge,
            color = colors.surface,
            tonalElevation = 6.dp
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    modifier = Modifier.semantics { heading() }
                )
                bodyContent()
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(AppSpacing.small)
                ) {
                    AppPrimaryButton(
                        text = primaryText,
                        onClick = onPrimaryClick,
                        enabled = primaryEnabled,
                        modifier = Modifier.fillMaxWidth()
                    )
                    AppSecondaryButton(
                        text = secondaryText,
                        onClick = onSecondaryClick,
                        enabled = secondaryEnabled,
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(
                        onClick = onDestructiveClick,
                        enabled = destructiveEnabled,
                        interactionSource = destructiveInteraction,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = AppDimensions.minimumTouchTarget)
                            .pressableScale(destructiveInteraction, enabled = destructiveEnabled)
                    ) {
                        Text(
                            text = destructiveText,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = if (destructiveEnabled) {
                                colors.error
                            } else {
                                colors.onSurfaceVariant.copy(alpha = 0.45f)
                            }
                        )
                    }
                }
            }
        }
    }
}
