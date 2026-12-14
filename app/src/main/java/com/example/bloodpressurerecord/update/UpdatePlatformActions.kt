package com.example.bloodpressurerecord.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext

class UpdatePlatformActions(
    val download: () -> Unit,
    val openReleases: () -> Unit,
    val openDirectDownload: (() -> Unit)?
)

/** Opens a browser only. Returning from it never changes the installed-version check. */
@Composable
fun rememberUpdatePlatformActions(
    viewModel: UpdateViewModel,
    onShowMessage: (String) -> Unit
): UpdatePlatformActions {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val hasDirectDownload = viewModel.newerManifest(state)?.let(UpdateUrls::directDownload) != null

    fun reportFailure(message: String) {
        viewModel.onBrowserOpenFailed(message)
        onShowMessage(message)
    }

    fun openBrowser(url: String, validate: () -> Unit, onOpened: () -> Unit = {}) {
        try {
            validate()
            context.openInExternalBrowser(url)
            onOpened()
        } catch (_: IllegalArgumentException) {
            reportFailure("下载地址未通过安全检查，请使用 GitHub Releases 备用下载。")
        } catch (_: ActivityNotFoundException) {
            reportFailure("未找到可用的外部浏览器，请安装或启用浏览器后重试。")
        } catch (_: SecurityException) {
            reportFailure("无法打开外部浏览器，请检查系统设置后重试。")
        }
    }

    return UpdatePlatformActions(
        download = {
            viewModel.newerManifest(viewModel.uiState.value)?.let { manifest ->
                openBrowser(manifest.url,
                    validate = { UpdateUrls.validateApk(manifest.url, manifest.version, manifest.apk) },
                    onOpened = { viewModel.onBrowserOpened(manifest.versionCode) })
            }
        },
        openReleases = {
            // Fixed fallback remains reachable even when the manifest cannot be fetched or parsed.
            openBrowser(UpdateUrls.RELEASES_URL,
                validate = { UpdateUrls.validateRelease(UpdateUrls.RELEASES_URL) },
                onOpened = {
                    viewModel.uiState.value.manifest?.let { viewModel.onBrowserOpened(it.versionCode) }
                })
        },
        openDirectDownload = if (hasDirectDownload) {
            {
                viewModel.newerManifest(viewModel.uiState.value)?.let { manifest ->
                    UpdateUrls.directDownload(manifest)?.let { url ->
                        openBrowser(url,
                            validate = { UpdateUrls.validateDirectApk(url, manifest.version, manifest.apk) },
                            onOpened = { viewModel.onBrowserOpened(manifest.versionCode) })
                    }
                }
            }
        } else null
    )
}

private fun Context.openInExternalBrowser(url: String) {
    val webIntent = Intent(Intent.ACTION_VIEW, url.toUri())
        .addCategory(Intent.CATEGORY_BROWSABLE)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val browserIntent = Intent(webIntent).apply {
        selector = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER)
    }
    var failure: RuntimeException = try {
        startActivity(browserIntent)
        return
    } catch (error: ActivityNotFoundException) {
        error
    } catch (error: SecurityException) {
        error
    }

    // Probe generic HTTPS support so domain-specific app links don't become download handlers.
    val probe = Intent(webIntent).setData("https://example.invalid/".toUri())
    val browsers = packageManager.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
        .filter { it.activityInfo.exported }
        .map { it.activityInfo.packageName }
        .filter { it != packageName }
        .distinct()
    for (browser in browsers) {
        try {
            startActivity(Intent(webIntent).setPackage(browser))
            return
        } catch (error: ActivityNotFoundException) {
            failure = error
        } catch (error: SecurityException) {
            failure = error
        }
    }
    throw failure
}
