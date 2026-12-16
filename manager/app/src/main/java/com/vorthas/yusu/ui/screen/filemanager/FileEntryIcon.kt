package com.vorthas.yusu.ui.screen.filemanager

import android.content.pm.ApplicationInfo
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.vorthas.yusu.data.filemanager.ApkFileIconCache
import com.vorthas.yusu.data.filemanager.FakeUninstallRepository
import com.vorthas.yusu.data.filemanager.FileEntry
import com.vorthas.yusu.data.filemanager.FileViewerRepository
import com.vorthas.yusu.data.filemanager.InstalledPackageIndex
import com.vorthas.yusu.ui.util.AppIconCache
import kotlinx.coroutines.delay

/**
 * MT2-style file/folder tile icon:
 * - Directories associated with an installed package (`/Android/data/<pkg>`, `/data/data/<pkg>`,
 *   `/data/app/.../<pkg>-...`, or any `<pkg>` folder) render the folder tile with the app's real
 *   icon overlaid on the folder.
 * - `.apk` files render their own archive icon (debounced on fast scroll, LruCached).
 * - Everything else renders the zero-IO vector type tile.
 */
@Composable
internal fun FileEntryTileIcon(
    entry: FileEntry,
    parentPath: String,
    packageIndex: InstalledPackageIndex,
    tileColor: Color,
    fallbackIcon: ImageVector,
    modifier: Modifier = Modifier,
) {
    val isVirtual = FileViewerRepository.parseArchiveVirtual(entry.path) != null

    if (entry.isDirectory && !isVirtual) {
        val matchedApp: ApplicationInfo? = remember(parentPath, entry.name, packageIndex) {
            packageIndex.resolveForDirectory(parentPath, entry.name)
        }
        if (matchedApp != null) {
            FolderWithAppBadgeIcon(
                appInfo = matchedApp,
                contentDescription = entry.name,
                tileColor = tileColor,
                modifier = modifier,
            )
            return
        }
        // Fake-uninstall backup dirs hold a package name but the app is no longer
        // installed, so packageIndex cannot resolve it. Load the icon from the
        // backup `.apks` bundle instead, matching other package-named folders.
        val bundlePath = FakeUninstallRepository.backupApksPath(parentPath, entry.name)
        if (bundlePath != null) {
            FolderWithBundleBadgeIcon(
                bundlePath = bundlePath,
                contentDescription = entry.name,
                tileColor = tileColor,
                modifier = modifier,
            )
            return
        }
    }

    if (!entry.isDirectory && !isVirtual && entry.name.endsWith(".apk", ignoreCase = true) ||
        (!entry.isDirectory && !isVirtual && Regex("\\.apk\\.\\d+$", RegexOption.IGNORE_CASE).containsMatchIn(entry.name))
    ) {
        ApkEntryTileIcon(
            path = entry.path,
            lastModified = entry.lastModified,
            tileColor = tileColor,
            modifier = modifier,
        )
        return
    }

    Box(
        modifier = modifier
            .size(34.dp)
            .background(tileColor, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = fallbackIcon,
            contentDescription = null,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun FolderWithAppBadgeIcon(
    appInfo: ApplicationInfo,
    contentDescription: String,
    tileColor: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val badgeSizePx = with(density) { 24.dp.roundToPx() }
    val key = remember(appInfo.uid, appInfo.packageName, appInfo.sourceDir) {
        "${appInfo.packageName}:${appInfo.uid}:${appInfo.sourceDir}"
    }

    var badgeBitmap by remember(key) {
        mutableStateOf(AppIconCache.getCached(appInfo, badgeSizePx))
    }

    if (badgeBitmap == null) {
        LaunchedEffect(key) {
            badgeBitmap = runCatching {
                AppIconCache.loadIcon(context, appInfo, badgeSizePx)
            }.getOrNull()
        }
    }

    Box(
        modifier = modifier
            .size(34.dp)
            .background(tileColor, RoundedCornerShape(8.dp)),
    ) {
        Icon(
            imageVector = Icons.Filled.Folder,
            contentDescription = null,
            tint = Color.White.copy(alpha = if (badgeBitmap != null) 0.88f else 1f),
            modifier = Modifier
                .size(21.dp)
                .align(if (badgeBitmap != null) Alignment.TopStart else Alignment.Center)
                .padding(
                    start = if (badgeBitmap != null) 3.dp else 0.dp,
                    top = if (badgeBitmap != null) 3.dp else 0.dp,
                ),
        )
        val bmp = badgeBitmap
        if (bmp != null) {
            val imageBitmap = remember(bmp) { bmp.asImageBitmap() }
            val badgeShape = RoundedCornerShape(5.dp)
            Image(
                bitmap = imageBitmap,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(1.5.dp)
                    .size(20.dp)
                    .clip(badgeShape)
                    .border(0.8.dp, Color(0xFF2B2B2B), badgeShape),
            )
        }
    }
}

@Composable
private fun FolderWithBundleBadgeIcon(
    bundlePath: String,
    contentDescription: String,
    tileColor: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val badgeSizePx = with(density) { 24.dp.roundToPx() }

    var badgeBitmap by remember(bundlePath) {
        mutableStateOf(ApkFileIconCache.getCachedBundle(bundlePath, badgeSizePx))
    }

    if (badgeBitmap == null) {
        LaunchedEffect(bundlePath) {
            // Short debounce so fast flinging through backup dirs does no needless IO.
            delay(35)
            badgeBitmap = ApkFileIconCache.loadBundleIcon(context, bundlePath, badgeSizePx)
        }
    }

    Box(
        modifier = modifier
            .size(34.dp)
            .background(tileColor, RoundedCornerShape(8.dp)),
    ) {
        Icon(
            imageVector = Icons.Filled.Folder,
            contentDescription = null,
            tint = Color.White.copy(alpha = if (badgeBitmap != null) 0.88f else 1f),
            modifier = Modifier
                .size(21.dp)
                .align(if (badgeBitmap != null) Alignment.TopStart else Alignment.Center)
                .padding(
                    start = if (badgeBitmap != null) 3.dp else 0.dp,
                    top = if (badgeBitmap != null) 3.dp else 0.dp,
                ),
        )
        val bmp = badgeBitmap
        if (bmp != null) {
            val imageBitmap = remember(bmp) { bmp.asImageBitmap() }
            val badgeShape = RoundedCornerShape(5.dp)
            Image(
                bitmap = imageBitmap,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(1.5.dp)
                    .size(20.dp)
                    .clip(badgeShape)
                    .border(0.8.dp, Color(0xFF2B2B2B), badgeShape),
            )
        }
    }
}

@Composable
private fun ApkEntryTileIcon(
    path: String,
    lastModified: Long,
    tileColor: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val targetSizePx = with(density) { 38.dp.roundToPx() }

    var apkBitmap by remember(path, lastModified) {
        mutableStateOf(ApkFileIconCache.getCached(path, lastModified, targetSizePx))
    }

    if (apkBitmap == null) {
        LaunchedEffect(path, lastModified) {
            // Short debounce so fast flinging through large Downloads folders cancels before IO.
            delay(35)
            apkBitmap = ApkFileIconCache.loadIcon(context, path, lastModified, targetSizePx)
        }
    }

    val bmp = apkBitmap
    if (bmp != null) {
        val imageBitmap = remember(bmp) { bmp.asImageBitmap() }
        Image(
            bitmap = imageBitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(34.dp)
                .clip(RoundedCornerShape(8.dp)),
        )
    } else {
        Box(
            modifier = modifier
                .size(34.dp)
                .background(tileColor, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Android,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** Larger APK archive icon used in the MT2-style APK info dialog header. */
@Composable
internal fun ApkArchiveHeaderIcon(
    path: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val targetSizePx = with(density) { 52.dp.roundToPx() }
    var apkBitmap by remember(path) {
        mutableStateOf(ApkFileIconCache.getCached(path, 0L, targetSizePx))
    }
    if (apkBitmap == null) {
        LaunchedEffect(path) {
            apkBitmap = ApkFileIconCache.loadIcon(context, path, 0L, targetSizePx)
        }
    }
    val bmp = apkBitmap
    if (bmp != null) {
        val imageBitmap = remember(bmp) { bmp.asImageBitmap() }
        Image(
            bitmap = imageBitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(48.dp)
                .clip(RoundedCornerShape(11.dp)),
        )
    } else {
        Box(
            modifier = modifier
                .size(48.dp)
                .background(Color(0xFF3AA83A), RoundedCornerShape(11.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Filled.Android,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}
