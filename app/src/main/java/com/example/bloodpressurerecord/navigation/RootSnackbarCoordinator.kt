package com.example.bloodpressurerecord.navigation

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import com.example.bloodpressurerecord.data.repository.UndoFeedback
import com.example.bloodpressurerecord.data.repository.UndoPrompt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 抽象单通道 Snackbar 展示器：生产环境委托给根 Scaffold 唯一的 [SnackbarHostState]，
 * 单元测试可注入受控假实现验证高优抢占、普通消息延后与 token 生命周期。
 */
internal fun interface RootSnackbarPresenter {
    suspend fun show(
        message: String,
        actionLabel: String?,
        duration: SnackbarDuration
    ): SnackbarResult
}

internal data class NormalSnackbarRequest(
    val message: String,
    val actionLabel: String? = null,
    val duration: SnackbarDuration = SnackbarDuration.Short,
    val isStillValid: () -> Boolean = { true },
    val onAction: (() -> Unit)? = null,
    val onFinished: (() -> Unit)? = null
)

internal class NormalSnackbarHandle internal constructor(
    private val cancelCallback: () -> Unit
) {
    fun cancelIfActiveOrQueued() {
        cancelCallback()
    }
}

/**
 * B3 根级单通道 Snackbar 优先级调度器：
 * - P0（删除撤销 [UndoPrompt]）严格最高优先：到达时立即取消低优先级协程切入展示；
 * - P0 展示期间到达的 P2 普通提示绝不调用 dismiss() 打断撤销条，避免触发 Dismissed 清空撤销栈；
 * - P1（撤销恢复反馈 [UndoFeedback]）在无活跃 P0 时优先于普通提示展示；
 * - P2（普通提示）合并保留最新 1 条待播请求，轮到展示及触发动作前执行 [NormalSnackbarRequest.isStillValid] 校验。
 */
internal class RootSnackbarCoordinator(
    private val scope: CoroutineScope,
    private val presenter: RootSnackbarPresenter,
    private val onUndoAction: (Long) -> Unit,
    private val onUndoNaturalDismiss: (Long) -> Unit
) {
    constructor(
        scope: CoroutineScope,
        hostState: SnackbarHostState,
        onUndoAction: (Long) -> Unit,
        onUndoNaturalDismiss: (Long) -> Unit
    ) : this(
        scope = scope,
        presenter = RootSnackbarPresenter { message, actionLabel, duration ->
            hostState.showSnackbar(
                message = message,
                actionLabel = actionLabel,
                duration = duration
            )
        },
        onUndoAction = onUndoAction,
        onUndoNaturalDismiss = onUndoNaturalDismiss
    )

    private var activeUndoPrompt: UndoPrompt? = null
    private val pendingUndoFeedback = ArrayDeque<UndoFeedback>()
    private var deferredNormal: NormalSnackbarRequest? = null

    private var activeJob: Job? = null
    private var activePresentation: Any? = null
    private var activeUndoTokenId: Long? = null
    private var activeUndoMessage: String? = null
    private var activeNormalRequest: NormalSnackbarRequest? = null
    private var activeIsUndoFeedback = false

    fun onUndoPromptChanged(prompt: UndoPrompt?) {
        if (prompt?.tokenId == activeUndoPrompt?.tokenId &&
            prompt?.message == activeUndoPrompt?.message
        ) {
            return
        }
        activeUndoPrompt = prompt
        if (prompt != null) {
            if (activeUndoTokenId != prompt.tokenId || activeUndoMessage != prompt.message) {
                cancelActiveJob()
            }
            pump()
        } else {
            if (activeUndoTokenId != null) {
                cancelActiveJob()
            }
            pump()
        }
    }

    fun enqueueUndoFeedback(feedback: UndoFeedback) {
        if (pendingUndoFeedback.size >= MAX_FEEDBACK_QUEUE) {
            pendingUndoFeedback.removeFirst()
        }
        pendingUndoFeedback.addLast(feedback)
        if (activeUndoPrompt == null && activeNormalRequest != null) {
            cancelActiveJob()
        }
        pump()
    }

    fun showNormal(request: NormalSnackbarRequest): NormalSnackbarHandle {
        if (!scope.isActive) {
            request.onFinished?.invoke()
            return NormalSnackbarHandle {}
        }
        deferredNormal?.onFinished?.invoke()
        deferredNormal = request
        // 严禁在存在删除撤销（P0）或恢复反馈（P1）展示期间打断当前提示条
        if (activeUndoPrompt == null && activeUndoTokenId == null && !activeIsUndoFeedback) {
            if (activeNormalRequest != null) {
                cancelActiveJob()
            }
            pump()
        }
        return NormalSnackbarHandle {
            if (deferredNormal === request) {
                deferredNormal = null
                request.onFinished?.invoke()
            } else if (activeNormalRequest === request) {
                cancelActiveJob()
                pump()
            }
        }
    }

    fun showSimpleMessage(
        message: String,
        duration: SnackbarDuration = SnackbarDuration.Short
    ): NormalSnackbarHandle = showNormal(
        NormalSnackbarRequest(message = message, duration = duration)
    )

    private fun cancelActiveJob() {
        val job = activeJob
        clearActivePresentation()
        job?.cancel()
    }

    private fun clearActivePresentation() {
        activePresentation = null
        activeJob = null
        activeUndoTokenId = null
        activeUndoMessage = null
        activeNormalRequest = null
        activeIsUndoFeedback = false
    }

    private fun finishPresentation(presentation: Any): Boolean {
        if (activePresentation !== presentation) return false
        clearActivePresentation()
        return true
    }

    private fun launchPresentation(block: suspend CoroutineScope.(Any) -> Unit) {
        val presentation = Any()
        activePresentation = presentation
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                ensureActive()
                block(presentation)
            } finally {
                finishPresentation(presentation)
            }
        }
        if (activePresentation === presentation) {
            activeJob = job
        } else if (job.isActive) {
            job.cancel()
        }
    }

    private fun pump() {
        if (!scope.isActive || activePresentation != null) return

        val undoPrompt = activeUndoPrompt
        if (undoPrompt != null) {
            val tokenId = undoPrompt.tokenId
            val message = undoPrompt.message
            activeUndoTokenId = tokenId
            activeUndoMessage = message
            activeNormalRequest = null
            activeIsUndoFeedback = false
            launchPresentation { presentation ->
                val result = presenter.show(
                    message = message,
                    actionLabel = "撤销",
                    duration = SnackbarDuration.Long
                )
                ensureActive()
                if (!finishPresentation(presentation)) return@launchPresentation
                when (result) {
                    SnackbarResult.ActionPerformed -> {
                        if (activeUndoPrompt?.tokenId == tokenId) activeUndoPrompt = null
                        onUndoAction(tokenId)
                        if (undoPrompt.pendingCount > 1 && activeUndoPrompt == null) {
                            // 等待仓库推送前序撤销项，再恢复普通提示。
                            return@launchPresentation
                        }
                    }
                    SnackbarResult.Dismissed -> {
                        if (activeUndoPrompt?.tokenId == tokenId) {
                            activeUndoPrompt = null
                            onUndoNaturalDismiss(tokenId)
                        }
                    }
                }
                pump()
            }
            return
        }

        val feedback = pendingUndoFeedback.removeFirstOrNull()
        if (feedback != null) {
            activeIsUndoFeedback = true
            activeNormalRequest = null
            launchPresentation { presentation ->
                presenter.show(
                    message = feedback.message,
                    actionLabel = null,
                    duration = if (feedback.isError) SnackbarDuration.Long else SnackbarDuration.Short
                )
                ensureActive()
                if (finishPresentation(presentation)) pump()
            }
            return
        }

        while (true) {
            val normal = deferredNormal ?: return
            deferredNormal = null
            if (!normal.isStillValid()) {
                normal.onFinished?.invoke()
                continue
            }
            activeNormalRequest = normal
            activeIsUndoFeedback = false
            launchPresentation { presentation ->
                try {
                    val result = presenter.show(
                        message = normal.message,
                        actionLabel = normal.actionLabel,
                        duration = normal.duration
                    )
                    ensureActive()
                    if (!finishPresentation(presentation)) return@launchPresentation
                    if (result == SnackbarResult.ActionPerformed && normal.isStillValid()) {
                        normal.onAction?.invoke()
                    }
                } finally {
                    finishPresentation(presentation)
                    normal.onFinished?.invoke()
                }
                pump()
            }
            return
        }
    }

    companion object {
        private const val MAX_FEEDBACK_QUEUE = 4
    }
}
