package com.example.bloodpressurerecord.ui.report

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import com.example.bloodpressurerecord.R
import com.example.bloodpressurerecord.domain.report.ReportTemplate
import com.example.bloodpressurerecord.export.report.PdfReportRenderer
import com.example.bloodpressurerecord.export.report.ReportCache
import com.example.bloodpressurerecord.export.report.ReportShare
import com.example.bloodpressurerecord.ui.LocalReducedMotion
import com.example.bloodpressurerecord.ui.common.AppPrimaryButton
import com.example.bloodpressurerecord.ui.common.AppSecondaryButton
import com.example.bloodpressurerecord.ui.common.AppTopBar
import com.example.bloodpressurerecord.ui.common.focusRing
import com.example.bloodpressurerecord.ui.common.pressableScale
import com.example.bloodpressurerecord.ui.common.statusBarTopPadding
import com.example.bloodpressurerecord.ui.theme.AppDimensions
import com.example.bloodpressurerecord.ui.theme.AppMotion
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Composable
fun ReportPreviewScreen(
    state: ReportUiState,
    viewModel: ReportViewModel,
    cache: ReportCache,
    @Suppress("UNUSED_PARAMETER") onBack: () -> Unit
) {
    val artifact = state.artifact ?: return
    val reducedMotion = LocalReducedMotion.current
    val context = LocalContext.current
    val share = remember(context, cache) { ReportShare(context, cache) }
    val renderer = remember(context) { PdfReportRenderer(context.getString(R.string.app_name)) }
    val pdfPreviewSession = remember(artifact.file, artifact.cacheGeneration) {
        SharedPdfPreviewSession(artifact.file)
    }
    LaunchedEffect(pdfPreviewSession) {
        try {
            awaitCancellation()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { pdfPreviewSession.close() }
        }
    }
    val density = LocalDensity.current
    val previewWidthPx = with(density) {
        (LocalConfiguration.current.screenWidthDp.dp - AppDimensions.pageHorizontalPadding * 2)
            .coerceAtLeast(120.dp)
            .roundToPx()
    }.coerceIn(1, PREVIEW_MAX_WIDTH)
    val renderedPages = remember(pdfPreviewSession) { mutableStateMapOf<Int, Boolean>() }
    var viewedSummaryPath by rememberSaveable { mutableStateOf<String?>(null) }
    var privacyExpanded by rememberSaveable { mutableStateOf(false) }
    // Restoring a scrolled list can leave the previously viewed summary off-screen.
    // Revalidate the same file before allowing output, without marking a new file viewed.
    LaunchedEffect(pdfPreviewSession, previewWidthPx) {
        if (viewedSummaryPath != artifact.file.absolutePath || 0 in renderedPages) return@LaunchedEffect
        val ready = try {
            pdfPreviewSession.renderPage(0, previewWidthPx) != null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (0 !in renderedPages) renderedPages[0] = ready
    }
    fun isRenderReady() = viewedSummaryPath == artifact.file.absolutePath &&
        renderedPages[0] == true && renderedPages.values.all { it }

    fun canStartOutput(): Boolean {
        val current = viewModel.uiState.value
        return current.canExport && current.artifact === artifact &&
            cache.generation == artifact.cacheGeneration && isRenderReady()
    }

    val canExport = state.canExport && cache.generation == artifact.cacheGeneration && isRenderReady()
    val outputBusy = state.isSaving || state.selectingOutput != null

    // UX-07 & P2-07: 系统返回与顶栏返回在保存中保持一致门控，禁止穿透到 NavHost 取消复制或删除预览文件
    val returnToOptions = {
        if (viewModel.uiState.value.isSaving || viewModel.uiState.value.selectingOutput != null) {
            viewModel.showMessage("正在保存报告，请稍候…")
        } else {
            viewModel.returnToOptions()
        }
    }
    BackHandler(enabled = true, onBack = returnToOptions)

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ReportShare.PDF_MIME_TYPE)
    ) { uri ->
        viewModel.finishOutputSelection(ReportOutputKind.PDF, uri?.let { destination ->
            { saved -> share.save(saved.file, destination) }
        })
    }
    val imageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ReportShare.PNG_MIME_TYPE)
    ) { uri ->
        viewModel.finishOutputSelection(ReportOutputKind.IMAGE, uri?.let { destination ->
            { saved -> share.saveSummaryImage(saved.plan, renderer, destination, saved.cacheGeneration) }
        })
    }
    fun chooseDestination(kind: ReportOutputKind, launch: () -> Unit) {
        if (!canStartOutput() || !viewModel.beginOutputSelection(kind, artifact)) return
        try {
            launch()
        } catch (_: Exception) {
            viewModel.finishOutputSelection(kind, null)
            viewModel.showMessage("无法打开文件选择器，请重试。")
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0.dp),
        topBar = {
            Box(Modifier.padding(top = statusBarTopPadding())) {
                AppTopBar(
                    title = if (state.options.template == ReportTemplate.GENERAL) {
                        "医生报告预览"
                    } else {
                        "${state.options.template.title}预览"
                    },
                    onBack = returnToOptions
                )
            }
        },
        bottomBar = {
            // UX-17 & 模块五：高频导出操作常驻底部安全区，无需滑过十几页 PDF 到底端
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 6.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = AppDimensions.pageHorizontalPadding, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AnimatedVisibility(
                        visible = state.isSaving,
                        enter = AppMotion.expandVisibilityEnter(reducedMotion),
                        exit = AppMotion.expandVisibilityExit(reducedMotion)
                    ) {
                        if (!reducedMotion) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    AnimatedVisibility(
                        visible = state.message.isNotEmpty(),
                        enter = AppMotion.expandVisibilityEnter(reducedMotion),
                        exit = AppMotion.expandVisibilityExit(reducedMotion)
                    ) {
                        Text(
                            state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!canExport && !state.isSaving) {
                        Text(
                            "正在准备报告画面…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    AppPrimaryButton(
                        text = "分享 PDF（发给医生/家人）",
                        enabled = canExport,
                        onClick = {
                            if (!canStartOutput()) return@AppPrimaryButton
                            try {
                                share.share(artifact.file, artifact.plan.report.template.title)
                            } catch (_: Exception) {
                                viewModel.showMessage("无法打开分享面板，请重试。")
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        val stackSecondary = LocalDensity.current.fontScale >= 1.45f || maxWidth < 340.dp
                        val saveFileButton: @Composable (Modifier) -> Unit = { mod ->
                            AppSecondaryButton(
                                text = if (state.isSaving) "保存中…" else "存文件",
                                enabled = canExport,
                                onClick = {
                                    chooseDestination(ReportOutputKind.PDF) {
                                        saveLauncher.launch(artifact.file.name)
                                    }
                                },
                                modifier = mod
                            )
                        }
                        val printButton: @Composable (Modifier) -> Unit = { mod ->
                            AppSecondaryButton(
                                text = "打印",
                                enabled = canExport,
                                onClick = {
                                    if (!canStartOutput()) return@AppSecondaryButton
                                    val activity = context.reportActivity()
                                    try {
                                        if (activity == null) viewModel.showMessage("无法打开打印，请重新进入报告。")
                                        else share.print(activity, artifact.plan, renderer, artifact.cacheGeneration)
                                    } catch (_: Exception) {
                                        viewModel.showMessage("无法打开打印，请重试。")
                                    }
                                },
                                modifier = mod
                            )
                        }
                        val saveImageButton: @Composable (Modifier) -> Unit = { mod ->
                            AppSecondaryButton(
                                text = "存摘要图",
                                enabled = canExport,
                                onClick = {
                                    chooseDestination(ReportOutputKind.IMAGE) {
                                        imageLauncher.launch(share.summaryImageName(artifact.plan))
                                    }
                                },
                                modifier = mod
                            )
                        }
                        if (stackSecondary) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    saveFileButton(Modifier.weight(1f))
                                    printButton(Modifier.weight(1f))
                                }
                                saveImageButton(Modifier.fillMaxWidth())
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                saveFileButton(Modifier.weight(1f))
                                printButton(Modifier.weight(1f))
                                saveImageButton(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(innerPadding)
                .padding(horizontal = AppDimensions.pageHorizontalPadding),
            contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "report:header", contentType = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${state.period.startDate} 至 ${state.period.endDate} · 共 ${artifact.plan.pageCount} 页")
                    Text(
                        "请检查各页内容后导出。隐私选择仅用于本次报告；「存摘要图」仅保存第 1 页摘要，完整逐日明细请分享或保存 PDF。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    ReportPrivacySummaryCard(
                        state = state,
                        expanded = privacyExpanded,
                        outputBusy = outputBusy,
                        onToggleExpanded = { privacyExpanded = !privacyExpanded },
                        onIncludeIdentityChange = viewModel::setIncludeIdentity,
                        onIncludeNotesChange = viewModel::setIncludeNotes,
                        onIncludeMedicationsChange = viewModel::setIncludeMedications
                    )
                }
            }
            if (state.isGenerating || !state.hasCurrentPreview) {
                item(key = "report:status", contentType = "status") {
                    if (state.isGenerating && !reducedMotion) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(if (state.isGenerating) "正在更新预览…" else "预览尚未更新，请重试。")
                    if (!state.isGenerating) OutlinedButton(onClick = viewModel::regeneratePreview) { Text("重试生成预览") }
                }
            }
            if (state.hasCurrentPreview && !state.isGenerating) {
                items(
                    count = artifact.plan.pageCount,
                    key = { "${artifact.file.absolutePath}:$it" },
                    contentType = { "pdf_page" }
                ) { index ->
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("第 ${index + 1} 页", style = MaterialTheme.typography.labelLarge)
                        key(pdfPreviewSession, previewWidthPx) {
                            PdfPagePreview(
                                session = pdfPreviewSession,
                                index = index,
                                widthPx = previewWidthPx,
                                onRetry = { renderedPages.remove(index) }
                            ) { ready ->
                                renderedPages[index] = ready
                                if (ready && index == 0) viewedSummaryPath = artifact.file.absolutePath
                            }
                        }
                    }
                }
            }
            item(key = "report:footer", contentType = "footer") {
                OutlinedButton(
                    enabled = !outputBusy,
                    onClick = returnToOptions,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("重新选择周期") }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReportPrivacySummaryCard(
    state: ReportUiState,
    expanded: Boolean,
    outputBusy: Boolean,
    onToggleExpanded: () -> Unit,
    onIncludeIdentityChange: (Boolean) -> Unit,
    onIncludeNotesChange: (Boolean) -> Unit,
    onIncludeMedicationsChange: (Boolean) -> Unit
) {
    // B2 / AUD-29：严格从 state.options 与 state.hasProfileIdentity 单一事实源推导三项真实状态，绝不维护第二套隐私状态。
    val identityIncluded = state.options.includeIdentity && state.hasProfileIdentity
    val identityStatus = when {
        !state.hasProfileIdentity -> "未填写"
        identityIncluded -> "已包含"
        else -> "已隐藏"
    }
    val notesStatus = if (state.options.includeNotes) "已包含" else "已隐藏"
    val medsStatus = if (state.options.includeMedications) "已包含" else "已隐藏"
    val reducedMotion = LocalReducedMotion.current
    val toggleInteraction = remember { MutableInteractionSource() }
    val cardShape = MaterialTheme.shapes.medium

    Surface(
        shape = cardShape,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("reportPrivacySummaryCard")
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = AppDimensions.minimumTouchTarget)
                    .testTag("reportPrivacyToggle")
                    .clickable(
                        interactionSource = toggleInteraction,
                        indication = null,
                        role = Role.Button,
                        onClickLabel = if (expanded) "收起隐私设置" else "展开调整隐私设置",
                        onClick = onToggleExpanded
                    )
                    .pressableScale(toggleInteraction, pressedScale = 0.99f)
                    .clip(RoundedCornerShape(12.dp))
                    .indication(toggleInteraction, LocalIndication.current)
                    .focusRing(toggleInteraction, RoundedCornerShape(12.dp)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    PrivacySummaryChip("姓名与年龄：$identityStatus", active = identityIncluded)
                    PrivacySummaryChip("备注：$notesStatus", active = state.options.includeNotes)
                    PrivacySummaryChip("药品：$medsStatus", active = state.options.includeMedications)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        if (expanded) "收起隐私" else "调整隐私",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
            AnimatedVisibility(
                visible = expanded,
                enter = AppMotion.expandVisibilityEnter(reducedMotion),
                exit = AppMotion.expandVisibilityExit(reducedMotion)
            ) {
                Column(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    PrivacyOption(
                        label = "包含姓名与年龄",
                        checked = identityIncluded,
                        enabled = !outputBusy && state.hasProfileIdentity,
                        onChange = onIncludeIdentityChange
                    )
                    PrivacyOption(
                        label = "包含备注",
                        checked = state.options.includeNotes,
                        enabled = !outputBusy,
                        onChange = onIncludeNotesChange
                    )
                    PrivacyOption(
                        label = "包含药品",
                        checked = state.options.includeMedications,
                        enabled = !outputBusy,
                        onChange = onIncludeMedicationsChange
                    )
                }
            }
        }
    }
}

@Composable
private fun PrivacySummaryChip(text: String, active: Boolean) {
    val colors = MaterialTheme.colorScheme
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
        color = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) colors.secondaryContainer else colors.surfaceVariant)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    )
}

@Composable
internal fun PrivacyOption(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val rowShape = RoundedCornerShape(12.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = AppDimensions.minimumTouchTarget)
            .toggleable(
                value = checked,
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onChange
            )
            .pressableScale(interactionSource, enabled = enabled, pressedScale = 0.985f)
            .clip(rowShape)
            .indication(interactionSource, LocalIndication.current)
            .focusRing(interactionSource, rowShape, enabled = enabled)
            .padding(vertical = 4.dp)
            .semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            label,
            Modifier.weight(1f),
            color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled
        )
    }
}

private fun Context.reportActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        val base = current.baseContext
        if (base === current) break
        current = base
    }
    return current as? Activity
}

private data class PagePreview(val bitmap: Bitmap? = null, val failed: Boolean = false)

/** The renderer owns its descriptor. Serialize both page rendering and close. */
internal class SharedPdfPreviewSession(private val file: File) {
    private val mutex = Mutex()
    // Charge at least one quarter of the budget so small widths still retain at most four pages.
    private val cache = object : LruCache<Long, Bitmap>(PDF_PREVIEW_CACHE_BYTES) {
        override fun sizeOf(key: Long, value: Bitmap): Int =
            maxOf(value.allocationByteCount, PDF_PREVIEW_CACHE_BYTES / 4)
    }
    private var renderer: PdfRenderer? = null
    @Volatile
    private var closed = false

    fun getCached(index: Int, widthPx: Int): Bitmap? {
        if (closed) return null
        val key = cacheKey(index, widthPx)
        return cache.get(key)?.takeUnless { it.isRecycled }
    }

    suspend fun renderPage(index: Int, widthPx: Int): Bitmap? = withContext(Dispatchers.IO) {
        getCached(index, widthPx)?.let { return@withContext it }
        mutex.withLock {
            if (closed) return@withLock null
            getCached(index, widthPx)?.let { return@withLock it }
            val activeRenderer = renderer ?: run {
                val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    PdfRenderer(pfd).also { renderer = it }
                } catch (failure: Throwable) {
                    pfd.close()
                    throw failure
                }
            }
            activeRenderer.openPage(index).use { page ->
                val height = (widthPx.toDouble() * page.height / page.width).toInt().coerceAtLeast(1)
                val bitmap = createBitmap(widthPx, height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                } catch (failure: Throwable) {
                    bitmap.recycle()
                    throw failure
                }
                // A fast scroll can cancel composition during the native render.
                if (closed || !coroutineContext.isActive) {
                    bitmap.recycle()
                    coroutineContext.ensureActive()
                    return@withLock null
                }
                cache.put(cacheKey(index, widthPx), bitmap)
                bitmap
            }
        }
    }

    suspend fun close() {
        closed = true
        mutex.withLock {
            cache.evictAll()
            val active = renderer
            renderer = null
            active?.close()
        }
    }

    private fun cacheKey(index: Int, widthPx: Int): Long = (index.toLong() shl 32) or (widthPx.toLong() and 0xFFFFFFFFL)
}

@Composable
private fun PdfPagePreview(
    session: SharedPdfPreviewSession,
    index: Int,
    widthPx: Int,
    onRetry: () -> Unit,
    onRendered: (Boolean) -> Unit
) {
    val reducedMotion = LocalReducedMotion.current
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(PREVIEW_PAGE_RATIO)
            .background(androidx.compose.ui.graphics.Color.White)
    ) {
        var attempt by remember { mutableStateOf(0) }
        val initialCached = remember(session, index, widthPx) { session.getCached(index, widthPx) }
        val preview by produceState(PagePreview(bitmap = initialCached), session, index, widthPx, attempt) {
            if (value.bitmap != null) return@produceState
            value = PagePreview()
            value = try {
                val bitmap = session.renderPage(index, widthPx)
                if (bitmap != null) PagePreview(bitmap) else PagePreview(failed = true)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                PagePreview(failed = true)
            }
        }
        val bitmap = preview.bitmap
        LaunchedEffect(bitmap, preview.failed) {
            if (bitmap != null || preview.failed) onRendered(bitmap != null)
        }
        val imageAlphaState = animateFloatAsState(
            targetValue = if (bitmap != null) 1f else 0f,
            animationSpec = if (reducedMotion) AppMotion.springPress(true) else AppMotion.floatNormal,
            label = "pdf_page_alpha"
        )
        if (bitmap != null) {
            Image(
                bitmap.asImageBitmap(),
                "报告第 ${index + 1} 页",
                Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = if (reducedMotion) 1f else imageAlphaState.value }
            )
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (preview.failed) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("此页预览失败。", color = MaterialTheme.colorScheme.error)
                        OutlinedButton(onClick = { onRetry(); attempt++ }) { Text("重试本页") }
                    }
                } else if (reducedMotion) Text("正在加载预览…") else CircularProgressIndicator()
            }
        }
    }
}

private const val PREVIEW_MAX_WIDTH = 1200
private const val PREVIEW_PAGE_RATIO = 595f / 842f
private const val PDF_PREVIEW_CACHE_BYTES = 16 * 1024 * 1024
