package com.example.bloodpressurerecord.ui

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

val LocalAppFontScale = staticCompositionLocalOf { 1f }

/** 系统动画时长缩放为 0 时为 true；预览模式默认 true 以保证首帧落位。 */
val LocalReducedMotion = staticCompositionLocalOf { false }

/** 当前是否处于深色主题，替代各页面通过背景 RGB 猜测深浅色。 */
val LocalIsDarkTheme = staticCompositionLocalOf { false }

@Volatile
private var cachedReducedMotion: Boolean = false

private fun readReducedMotionBlocking(resolver: ContentResolver): Boolean = runCatching {
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}.getOrDefault(false)

@Composable
fun rememberSystemReducedMotion(): Boolean {
    if (LocalInspectionMode.current) return true
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var reduced by remember(resolver) { mutableStateOf(cachedReducedMotion) }

    // Offload Settings.Global Binder IPC off Main thread on cold start and on observer updates.
    LaunchedEffect(resolver) {
        val value = withContext(Dispatchers.IO) { readReducedMotionBlocking(resolver) }
        cachedReducedMotion = value
        reduced = value
    }

    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                scope.launch {
                    val value = withContext(Dispatchers.IO) { readReducedMotionBlocking(resolver) }
                    cachedReducedMotion = value
                    reduced = value
                }
            }
        }
        runCatching {
            resolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
                false,
                observer
            )
        }
        onDispose {
            runCatching { resolver.unregisterContentObserver(observer) }
        }
    }
    return reduced
}
