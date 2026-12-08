package com.vorthas.yusu.ui.util

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import com.vorthas.yusu.data.registry.ExpectedFile
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.ui.util.module.LatestVersionInfo
import okhttp3.Request

/**
 * @author weishu
 * @date 2023/6/22.
 */
suspend fun download(
    url: String,
    fileName: String,
    onDownloaded: (Uri) -> Unit = {},
    onDownloading: () -> Unit = {},
    onProgress: (Int) -> Unit = {},
    expected: ExpectedFile? = null,
    onFailed: (DownloadManager.DownloadState) -> Unit = {},
) {
    onDownloading()

    val downloadId = DownloadManager.enqueue(
        context = ksuApp,
        url = url,
        fileName = fileName,
        onCompleted = onDownloaded,
        expected = expected,
    )

    val finalState = DownloadManager.downloads
        .onEach { map -> map[downloadId]?.let { onProgress(it.progress) } }
        .first { map ->
            val status = map[downloadId]?.status
            status == DownloadManager.Status.COMPLETED ||
                status == DownloadManager.Status.FAILED
        }[downloadId]
    if (finalState?.status == DownloadManager.Status.FAILED) {
        withContext(Dispatchers.Main) { onFailed(finalState) }
    }
}

internal suspend fun isDownloadAvailable(uri: Uri): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        ksuApp.contentResolver.openFileDescriptor(uri, "r").use { it != null }
    }.getOrDefault(false)
}

suspend fun checkNewVersion(): LatestVersionInfo = runCatching {
    // YuSU is a separate fork with its own version train and package name. Checking
    // upstream tiann/KernelSU here compares two unrelated release lines and makes the
    // "new version available" card stick forever (and can offer an incompatible APK).
    // Always check this fork's own releases instead.
    val url = "https://api.github.com/repos/WolfLineage/YuSU/releases/latest"
    val request = Request.Builder().url(url).build()
    val json = ksuApp.updateHttpClient.newCall(request).readJson(timeoutMillis = 5_000)
    val changelog = json.optString("body")

    val assets = json.getJSONArray("assets")
    // Match both YuSU_3.5.5_35355-release.apk and YuSU_v3.5.5_35355-release.apk
    val versionPattern = Regex("^YuSU_v?(.+?)_(\\d+)-")
    for (i in 0 until assets.length()) {
        val asset = assets.getJSONObject(i)
        val name = asset.getString("name")
        // Only consider YuSU release APKs; skip kernel modules, ksud
        // binaries and any other artifact in the release.
        if (!name.startsWith("YuSU_") || !name.endsWith(".apk")) continue

        val match = versionPattern.find(name) ?: continue
        return@runCatching LatestVersionInfo(
            versionCode = match.groupValues[2].toInt(),
            downloadUrl = asset.getString("browser_download_url"),
            changelog = changelog,
        )
    }
    LatestVersionInfo()
}.getOrElse {
    if (it is CancellationException) throw it
    LatestVersionInfo()
}
