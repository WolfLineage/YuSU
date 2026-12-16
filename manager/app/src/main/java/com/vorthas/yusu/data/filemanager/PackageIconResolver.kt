package com.vorthas.yusu.data.filemanager

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.util.LruCache
import androidx.core.graphics.createBitmap
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuFileInputStream
import com.topjohnwu.superuser.ipc.RootService
import com.vorthas.yusu.IManagerInterface
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.ui.KsuService
import com.vorthas.yusu.ui.util.KsuCli
import com.vorthas.yusu.ui.util.getRootShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import me.zhanghai.android.appiconloader.AppIconLoader
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

private val EXPLICIT_APP_CONTAINER_SUFFIXES = listOf(
    "/Android/data",
    "/Android/obb",
    "/Android/media",
    "/Android/obj",
)

private val USER_SCOPED_DATA_REGEX = Regex("^/data/(?:user|user_de)/(\\d+)$")
private val PROFILE_CUR_REGEX = Regex("^/data/misc/profiles/cur/(\\d+)$")
private val EMULATED_USER_REGEX = Regex("^/(?:storage/emulated|mnt/user|data/media)/(\\d+)/Android/(?:data|obb|media|obj)$")

/**
 * Pure, zero-IO matcher that determines whether a directory named [dirName] under [parentPath]
 * represents an installed Android package from [installedPackages].
 *
 * Covers:
 * - Explicit app container directories (`/sdcard/Android/data`, `/Android/obb`, `/Android/media`,
 *   `/data/data`, `/data/user/<id>`, `/data/user_de/<id>`, `/data/misc/profiles/...`)
 * - Installed code directories under `/data/app` (both `/data/app/<pkg>-<hash>` and Android 11+
 *   `/data/app/~~<hash1>==/<pkg>-<hash2>==`)
 * - Any other folder on disk whose name contains `.` and matches an installed package name
 *   (e.g. backup directories, module app configs), while avoiding false positives such as
 *   `/sdcard/Android` matching the single-word system `"android"` framework package.
 */
internal fun matchDirectoryPackageName(
    parentPath: String,
    dirName: String,
    installedPackages: Set<String>,
): String? {
    if (dirName.isEmpty() || installedPackages.isEmpty()) return null
    val normParent = parentPath.trimEnd('/').ifEmpty { "/" }

    // 1. Explicit Android app data/media/obb/profile containers: allow any installed package (including "android").
    val isExplicitAppContainer = normParent == "/data/data" ||
        normParent == "/data/misc/profiles/ref" ||
        USER_SCOPED_DATA_REGEX.matches(normParent) ||
        PROFILE_CUR_REGEX.matches(normParent) ||
        EXPLICIT_APP_CONTAINER_SUFFIXES.any { suffix ->
            normParent.equals(suffix, ignoreCase = true) ||
                normParent.endsWith(suffix, ignoreCase = true)
        }
    if (isExplicitAppContainer) {
        return dirName.takeIf { it in installedPackages }
    }

    // 2. /data/app/<pkg>-<hash> and /data/app/~~<hash1>==/<pkg>-<hash2>==
    if (normParent == "/data/app" || normParent.startsWith("/data/app/")) {
        if (dirName in installedPackages) return dirName
        // Hyphens are illegal in Android package names, so everything before '-' is the exact package name.
        val dashIdx = dirName.indexOf('-')
        if (dashIdx > 0) {
            val candidate = dirName.substring(0, dashIdx)
            if (candidate in installedPackages) return candidate
        }
        return null
    }

    // 3. General package-named folders anywhere else (must contain '.' to avoid matching plain words like "android").
    if (dirName.contains('.') && dirName in installedPackages) {
        return dirName
    }
    return null
}

/** Extract userId hint from paths such as `/data/user/10` or `/storage/emulated/10/Android/data`. */
internal fun extractPathUserIdHint(parentPath: String): Int? {
    val normParent = parentPath.trimEnd('/').ifEmpty { "/" }
    USER_SCOPED_DATA_REGEX.find(normParent)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    EMULATED_USER_REGEX.find(normParent)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    PROFILE_CUR_REGEX.find(normParent)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
    return null
}

/**
 * Immutable snapshot of installed packages for O(1) UI-thread icon lookups during list scrolling.
 */
data class InstalledPackageIndex(
    val primaryByPackage: Map<String, ApplicationInfo> = emptyMap(),
    val byUserAndPackage: Map<Pair<Int, String>, ApplicationInfo> = emptyMap(),
) {
    val packageNames: Set<String> = primaryByPackage.keys

    fun resolveForDirectory(parentPath: String, dirName: String): ApplicationInfo? {
        val pkg = matchDirectoryPackageName(parentPath, dirName, packageNames) ?: return null
        val userHint = extractPathUserIdHint(parentPath)
        if (userHint != null) {
            byUserAndPackage[userHint to pkg]?.let { return it }
        }
        return primaryByPackage[pkg]
    }
}

/**
 * Shared root-aware scanner and in-memory index of installed packages.
 * Populated asynchronously on IO so LazyColumn composition never performs Binder or shell I/O.
 */
object PackageIconResolver {
    private const val TAG = "PackageIconResolver"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanMutex = Mutex()

    private val _index = MutableStateFlow(InstalledPackageIndex())
    val index: StateFlow<InstalledPackageIndex> = _index.asStateFlow()

    @Volatile
    private var loadedOnce = false

    fun ensureLoaded() {
        if (loadedOnce && _index.value.primaryByPackage.isNotEmpty()) return
        refreshAsync()
    }

    fun refreshAsync(): Job = scope.launch {
        refreshSync()
    }

    suspend fun refreshSync(): List<PackageInfo> = scanMutex.withLock {
        val packages = fetchAllInstalledPackages()
        val primary = HashMap<String, ApplicationInfo>(packages.size)
        val byUser = HashMap<Pair<Int, String>, ApplicationInfo>(packages.size)
        for (pkgInfo in packages) {
            val ai = pkgInfo.applicationInfo ?: continue
            val pkg = pkgInfo.packageName.takeIf { it.isNotBlank() } ?: continue
            val userId = ai.uid / 100000
            byUser[userId to pkg] = ai
            val existing = primary[pkg]
            if (existing == null || (existing.uid / 100000 != 0 && userId == 0)) {
                primary[pkg] = ai
            }
        }
        _index.value = InstalledPackageIndex(
            primaryByPackage = primary,
            byUserAndPackage = byUser,
        )
        loadedOnce = true
        packages
    }

    /**
     * Fetch all installed packages (user + system + overlays across all alive users) via KsuService,
     * falling back to normal PackageManager when root is unavailable.
     */
    suspend fun fetchAllInstalledPackages(flags: Int = 0): List<PackageInfo> = withContext(Dispatchers.IO) {
        if (KsuCli.SHELL.isRoot) {
            val rootResult = runCatching { fetchViaRootService(flags) }
                .onFailure { Log.w(TAG, "RootService package scan failed, falling back to PM", it) }
                .getOrNull()
            if (!rootResult.isNullOrEmpty()) return@withContext rootResult
        }
        runCatching { ksuApp.packageManager.getInstalledPackages(flags) }.getOrDefault(emptyList())
    }

    private suspend fun fetchViaRootService(flags: Int): List<PackageInfo> {
        val (binder, connection) = connectKsuService()
        try {
            val iface = IManagerInterface.Stub.asInterface(binder)
            return iface.getPackages(flags).list
        } finally {
            withContext(Dispatchers.Main) {
                runCatching { RootService.unbind(connection) }
            }
        }
    }

    private suspend fun connectKsuService(): Pair<IBinder, ServiceConnection> = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val connection = object : ServiceConnection {
                override fun onServiceDisconnected(name: ComponentName?) = Unit
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                    if (cont.isActive && binder != null) {
                        cont.resume(binder to this)
                    }
                }
            }
            cont.invokeOnCancellation {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    runCatching { RootService.unbind(connection) }
                } else {
                    Handler(Looper.getMainLooper()).post {
                        runCatching { RootService.unbind(connection) }
                    }
                }
            }
            val intent = Intent(ksuApp, KsuService::class.java)
            val task = RootService.bindOrTask(intent, Shell.EXECUTOR, connection)
            task?.let { KsuCli.SHELL.execTask(it) }
        }
    }
}

/**
 * Bounded, LruCached icon loader for `.apk` archive files on disk.
 * Directly readable APKs (`/sdcard`, `/data/app`) are parsed in-place with zero file copies;
 * root-only APKs are streamed to a temporary cache file under a 2-permit semaphore.
 */
object ApkFileIconCache {
    private const val TAG = "ApkFileIconCache"
    private const val MAX_STAGE_BYTES = 256L * 1024 * 1024
    private val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
    private val cacheSizeKb = (maxMemoryKb / 16).coerceAtLeast(2048)
    private val loadSemaphore = Semaphore(2)
    private val iconLoaders = ConcurrentHashMap<Int, AppIconLoader>()
    private val failedKeys = ConcurrentHashMap.newKeySet<String>()

    private val lruCache = object : LruCache<String, Bitmap>(cacheSizeKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    private fun buildKey(path: String, lastModified: Long, sizePx: Int): String =
        "$path|$lastModified|$sizePx"

    // Fake-uninstall backups are `.apks` ZIP bundles (base.apk + splits) under /data/adb.
    // They use a distinct key namespace so a bundle never collides with the APK that
    // happens to share its path string.
    private fun buildBundleKey(path: String, sizePx: Int): String = "apks|$path|$sizePx"

    fun getCached(path: String, lastModified: Long, sizePx: Int): Bitmap? {
        val key = buildKey(path, lastModified, sizePx)
        return lruCache.get(key)?.takeIf { !it.isRecycled }
    }

    fun getCachedBundle(path: String, sizePx: Int): Bitmap? {
        val key = buildBundleKey(path, sizePx)
        return lruCache.get(key)?.takeIf { !it.isRecycled }
    }

    /** Load an app icon from a fake-uninstall `.apks` bundle by extracting its base.apk. */
    suspend fun loadBundleIcon(
        context: Context,
        path: String,
        sizePx: Int,
    ): Bitmap? {
        val key = buildBundleKey(path, sizePx)
        if (key in failedKeys) return null
        getCachedBundle(path, sizePx)?.let { return it }

        return loadSemaphore.withPermit {
            getCachedBundle(path, sizePx)?.let { return@withPermit it }
            if (key in failedKeys) return@withPermit null

            withContext(Dispatchers.IO) {
                val decoded = decodeBundleBitmap(context, path, sizePx)
                if (decoded == null) {
                    failedKeys += key
                    null
                } else {
                    val gpu = runCatching {
                        decoded.copy(Bitmap.Config.HARDWARE, false)?.also {
                            if (it !== decoded) decoded.recycle()
                        } ?: decoded.also { it.prepareToDraw() }
                    }.getOrElse { decoded.also { it.prepareToDraw() } }
                    lruCache.put(key, gpu)
                    gpu
                }
            }
        }
    }

    suspend fun loadIcon(
        context: Context,
        path: String,
        lastModified: Long,
        sizePx: Int,
    ): Bitmap? {
        val key = buildKey(path, lastModified, sizePx)
        if (key in failedKeys) return null
        getCached(path, lastModified, sizePx)?.let { return it }

        return loadSemaphore.withPermit {
            getCached(path, lastModified, sizePx)?.let { return@withPermit it }
            if (key in failedKeys) return@withPermit null

            withContext(Dispatchers.IO) {
                val decoded = decodeApkBitmap(context, path, sizePx)
                if (decoded == null) {
                    failedKeys += key
                    null
                } else {
                    val gpu = runCatching {
                        decoded.copy(Bitmap.Config.HARDWARE, false)?.also {
                            if (it !== decoded) decoded.recycle()
                        } ?: decoded.also { it.prepareToDraw() }
                    }.getOrElse { decoded.also { it.prepareToDraw() } }
                    lruCache.put(key, gpu)
                    gpu
                }
            }
        }
    }

    private fun decodeApkBitmap(context: Context, path: String, sizePx: Int): Bitmap? = runCatching {
        val appContext = context.applicationContext
        val pm = appContext.packageManager
        val direct = File(path)
        var staged: File? = null
        val localPath = if (direct.isFile && direct.canRead()) {
            direct.absolutePath
        } else {
            val rootFile = SuFile(path).apply { setShell(getRootShell()) }
            val len = rootFile.length()
            if (len <= 0L || len > MAX_STAGE_BYTES) return null
            val tmp = File.createTempFile("ysu_apk_ico_", ".apk", appContext.cacheDir.apply { mkdirs() })
            staged = tmp
            SuFileInputStream.open(rootFile).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            tmp.absolutePath
        }
        try {
            val pkgInfo = pm.getPackageArchiveInfo(localPath, 0) ?: return null
            val appInfo = pkgInfo.applicationInfo ?: return null
            appInfo.sourceDir = localPath
            appInfo.publicSourceDir = localPath
            val loader = iconLoaders.getOrPut(sizePx) { AppIconLoader(sizePx, false, appContext) }
            runCatching { loader.loadIcon(appInfo) }.getOrElse {
                val drawable = appInfo.loadIcon(pm)
                val bmp = createBitmap(sizePx.coerceAtLeast(1), sizePx.coerceAtLeast(1))
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                bmp
            }
        } finally {
            staged?.let { runCatching { it.delete() } }
        }
    }.onFailure {
        Log.d(TAG, "decodeApkBitmap failed for $path: ${it.message}")
    }.getOrNull()

    /**
     * Decode the icon from a fake-uninstall `.apks` bundle. The bundle is a ZIP whose
     * first entry is `base.apk`; split APKs that follow are irrelevant for the icon.
     * /data/adb is root-only, so the bundle and the extracted base.apk are staged
     * into the app cache dir before PackageManager parses them.
     */
    private fun decodeBundleBitmap(context: Context, path: String, sizePx: Int): Bitmap? = runCatching {
        val appContext = context.applicationContext
        val direct = File(path)
        var stagedBundle: File? = null
        val localBundle = if (direct.isFile && direct.canRead()) {
            direct.absolutePath
        } else {
            val rootFile = SuFile(path).apply { setShell(getRootShell()) }
            val len = rootFile.length()
            if (len <= 0L || len > MAX_STAGE_BYTES) return null
            val tmp = File.createTempFile("ysu_fu_bundle_", ".apks", appContext.cacheDir.apply { mkdirs() })
            stagedBundle = tmp
            SuFileInputStream.open(rootFile).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            tmp.absolutePath
        }

        var stagedBase: File? = null
        try {
            val base = File.createTempFile("ysu_fu_base_", ".apk", appContext.cacheDir)
            stagedBase = base
            java.util.zip.ZipInputStream(java.io.FileInputStream(localBundle)).use { zis ->
                var found = false
                var entry = zis.nextEntry
                while (entry != null) {
                    if (entry.name == "base.apk") {
                        base.outputStream().use { out -> zis.copyTo(out, 64 * 1024) }
                        found = true
                        break
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
                if (!found) return null
            }
            decodeApkBitmap(context, base.absolutePath, sizePx)
        } finally {
            stagedBase?.let { runCatching { it.delete() } }
            stagedBundle?.let { runCatching { it.delete() } }
        }
    }.onFailure {
        Log.d(TAG, "decodeBundleBitmap failed for $path: ${it.message}")
    }.getOrNull()
}
