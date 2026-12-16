package com.vorthas.yusu.data.filemanager

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.topjohnwu.superuser.Shell
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.ui.util.PinyinUtil
import com.vorthas.yusu.ui.util.getRootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class InstalledAppEntry(
    val key: String,
    val packageName: String,
    val label: String,
    val pinyin: String,
    val uid: Int,
    val userId: Int,
    val appId: Int,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val compileSdk: Int,
    val isSystem: Boolean,
    val isUpdatedSystem: Boolean,
    val enabled: Boolean,
    val sourceDir: String,
    val splitSourceDirs: List<String>,
    val dataDir: String,
    val deviceProtectedDataDir: String,
    val externalDataDir: String,
    val nativeLibraryDir: String,
    val sharedUserId: String?,
    val apkSize: Long,
    val firstInstallTime: Long,
    val lastUpdateTime: Long,
    val applicationInfo: ApplicationInfo,
) {
    val isSplit: Boolean get() = splitSourceDirs.isNotEmpty()
}

data class InstalledAppDetails(
    val abis: List<String> = emptyList(),
    val processName: String = "",
    val installerPackage: String? = null,
    val signatureSubject: String = "",
    val signatureIssuer: String = "",
    val signatureMd5: String = "",
    val signatureSha1: String = "",
    val signatureSha256: String = "",
    val permissions: List<String> = emptyList(),
    val activitiesCount: Int = 0,
    val servicesCount: Int = 0,
    val receiversCount: Int = 0,
    val providersCount: Int = 0,
)

object InstalledAppRepository {

    private fun String.shellQuote(): String = "'" + replace("'", "'\\''") + "'"

    private fun exec(cmd: String): Shell.Result {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        return getRootShell().newJob().add(cmd).to(out, err).exec()
    }

    /** Load all installed user and system apps across users and sync [PackageIconResolver]. */
    suspend fun loadAllApps(): List<InstalledAppEntry> = withContext(Dispatchers.IO) {
        val pm = ksuApp.packageManager
        val rawPackages = PackageIconResolver.refreshSync()
        val seen = HashSet<String>(rawPackages.size)
        val entries = ArrayList<InstalledAppEntry>(rawPackages.size)

        for (pkgInfo in rawPackages) {
            val ai = pkgInfo.applicationInfo ?: continue
            val pkg = pkgInfo.packageName.takeIf { it.isNotBlank() } ?: continue
            val userId = ai.uid / 100000
            val uniqueKey = "$userId:$pkg"
            if (!seen.add(uniqueKey)) continue

            val label = runCatching { ai.loadLabel(pm).toString().trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: pkg
            val sourceDir = ai.sourceDir.orEmpty()
            val splits = ai.splitSourceDirs?.toList().orEmpty()
            val baseLen = if (sourceDir.isNotEmpty()) runCatching { File(sourceDir).length() }.getOrDefault(0L) else 0L
            val splitLen = splits.sumOf { p -> runCatching { File(p).length() }.getOrDefault(0L) }
            val compileSdk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) ai.compileSdkVersion else 0

            entries += InstalledAppEntry(
                key = uniqueKey,
                packageName = pkg,
                label = label,
                pinyin = PinyinUtil.toPinyin(label).lowercase(Locale.ROOT),
                uid = ai.uid,
                userId = userId,
                appId = ai.uid % 100000,
                versionName = pkgInfo.versionName ?: "",
                versionCode = pkgInfo.longVersionCode,
                minSdk = ai.minSdkVersion,
                targetSdk = ai.targetSdkVersion,
                compileSdk = compileSdk,
                isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                isUpdatedSystem = (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                enabled = ai.enabled,
                sourceDir = sourceDir,
                splitSourceDirs = splits,
                dataDir = ai.dataDir ?: "/data/user/$userId/$pkg",
                deviceProtectedDataDir = ai.deviceProtectedDataDir ?: "/data/user_de/$userId/$pkg",
                externalDataDir = "/storage/emulated/$userId/Android/data/$pkg",
                nativeLibraryDir = ai.nativeLibraryDir.orEmpty(),
                sharedUserId = pkgInfo.sharedUserId?.takeIf { it.isNotBlank() },
                apkSize = baseLen + splitLen,
                firstInstallTime = pkgInfo.firstInstallTime,
                lastUpdateTime = pkgInfo.lastUpdateTime,
                applicationInfo = ai,
            )
        }
        entries
    }

    /** Inspect extended package metadata (ABIs, X.509 signature digests, components, permissions) on demand. */
    suspend fun inspectDetails(entry: InstalledAppEntry): InstalledAppDetails = withContext(Dispatchers.IO) {
        val pm = ksuApp.packageManager
        val flags = PackageManager.GET_PERMISSIONS or
            PackageManager.GET_ACTIVITIES or
            PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or
            PackageManager.GET_PROVIDERS or
            PackageManager.GET_SIGNING_CERTIFICATES

        val archivePkg: PackageInfo? = runCatching {
            if (entry.sourceDir.isNotEmpty() && File(entry.sourceDir).canRead()) {
                pm.getPackageArchiveInfo(entry.sourceDir, flags)
            } else null
        }.getOrNull() ?: runCatching {
            pm.getPackageInfo(entry.packageName, flags)
        }.getOrNull()

        val abis = LinkedHashSet<String>()
        val apkTargets = listOf(entry.sourceDir) + entry.splitSourceDirs
        for (apkPath in apkTargets) {
            val f = File(apkPath)
            if (!f.isFile || !f.canRead()) continue
            runCatching {
                ZipFile(f).use { zip ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val name = entries.nextElement().name
                        if (name.startsWith("lib/")) {
                            val rest = name.removePrefix("lib/")
                            val slash = rest.indexOf('/')
                            if (slash > 0) abis += rest.substring(0, slash)
                        }
                    }
                }
            }
        }
        if (abis.isEmpty() && entry.nativeLibraryDir.isNotEmpty()) {
            val tail = entry.nativeLibraryDir.trimEnd('/').substringAfterLast('/')
            if (tail.isNotEmpty() && tail != "lib") abis += tail
        }

        val sigBytes: ByteArray? = archivePkg?.signingInfo?.let { si ->
            (if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory)
                ?.firstOrNull()?.toByteArray()
        } ?: runCatching {
            pm.getPackageInfo(entry.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        }.getOrNull()

        var subject = ""
        var issuer = ""
        var md5 = ""
        var sha1 = ""
        var sha256 = ""
        if (sigBytes != null) {
            md5 = digestHex(sigBytes, "MD5")
            sha1 = digestHex(sigBytes, "SHA-1")
            sha256 = digestHex(sigBytes, "SHA-256")
            runCatching {
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(ByteArrayInputStream(sigBytes)) as? X509Certificate
                if (cert != null) {
                    subject = cert.subjectX500Principal.name
                    issuer = cert.issuerX500Principal.name
                }
            }
        }

        val installer = runCatching {
            pm.getInstallSourceInfo(entry.packageName).installingPackageName
        }.getOrNull()

        InstalledAppDetails(
            abis = abis.toList(),
            processName = entry.applicationInfo.processName ?: entry.packageName,
            installerPackage = installer,
            signatureSubject = subject,
            signatureIssuer = issuer,
            signatureMd5 = md5,
            signatureSha1 = sha1,
            signatureSha256 = sha256,
            permissions = archivePkg?.requestedPermissions?.toList()?.sorted().orEmpty(),
            activitiesCount = archivePkg?.activities?.size ?: 0,
            servicesCount = archivePkg?.services?.size ?: 0,
            receiversCount = archivePkg?.receivers?.size ?: 0,
            providersCount = archivePkg?.providers?.size ?: 0,
        )
    }

    private fun digestHex(bytes: ByteArray, algorithm: String): String =
        MessageDigest.getInstance(algorithm).digest(bytes)
            .joinToString(":") { b -> String.format(Locale.ROOT, "%02X", b.toInt() and 0xFF) }

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().ifBlank { "app" }

    /**
     * Extract an installed app's APK (or `.apks` bundle when Split APKs are present) into [targetDir].
     * Returns the full path of the written output file.
     */
    suspend fun extractAppPackage(
        entry: InstalledAppEntry,
        targetDir: String,
        baseOnly: Boolean = false,
        cacheDir: File = ksuApp.cacheDir,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(entry.sourceDir.isNotBlank()) { "未找到安装包路径" }
            val outDir = targetDir.trimEnd('/').ifBlank { "/storage/emulated/0/Download" }
            FileManagerRepository.mkdir(outDir)
            val versionTag = entry.versionName.ifBlank { entry.versionCode.toString() }
            val safeBase = sanitizeFileName("${entry.label}_$versionTag")

            if (baseOnly || entry.splitSourceDirs.isEmpty()) {
                val outPath = "$outDir/$safeBase.apk"
                val err = FileManagerRepository.copy(entry.sourceDir, outPath)
                if (err != null) error(err)
                outPath
            } else {
                val outPath = "$outDir/$safeBase.apks"
                val directOutDir = File(outDir)
                val useStaging = !(directOutDir.isDirectory && directOutDir.canWrite())
                val workZip = if (useStaging) {
                    File(cacheDir, "fm-extract-app/${UUID.randomUUID()}.apks").apply { parentFile?.mkdirs() }
                } else {
                    File(outPath)
                }
                try {
                    val allApks = listOf(entry.sourceDir) + entry.splitSourceDirs
                    val usedNames = HashSet<String>()
                    val buf = ByteArray(64 * 1024)
                    ZipOutputStream(workZip.outputStream().buffered()).use { zos ->
                        for ((idx, apkPath) in allApks.withIndex()) {
                            var entryName = apkPath.substringAfterLast('/').ifBlank { "split_$idx.apk" }
                            if (!usedNames.add(entryName)) entryName = "${idx}_$entryName"
                            zos.putNextEntry(ZipEntry(entryName))
                            FileManagerRepository.openStream(apkPath).use { input ->
                                while (true) {
                                    val r = input.read(buf)
                                    if (r <= 0) break
                                    zos.write(buf, 0, r)
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                    if (useStaging) {
                        val err = FileManagerRepository.copy(workZip.absolutePath, outPath)
                        if (err != null) error(err)
                    }
                } finally {
                    if (useStaging) runCatching { workZip.delete() }
                }
                outPath
            }
        }
    }

    /** Launch the target app (supports both primary user and secondary profiles). */
    suspend fun launchApp(context: Context, entry: InstalledAppEntry): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (entry.userId == 0) {
                val intent = context.packageManager.getLaunchIntentForPackage(entry.packageName)
                if (intent != null) {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    withContext(Dispatchers.Main) { context.startActivity(intent) }
                    return@runCatching
                }
            }
            val resolved = exec(
                "cmd package resolve-activity --brief -c android.intent.category.LAUNCHER --user ${entry.userId} ${entry.packageName.shellQuote()}"
            ).out.lastOrNull { it.contains('/') }?.trim()
            if (!resolved.isNullOrBlank()) {
                val startRes = exec("am start --user ${entry.userId} -n ${resolved.shellQuote()} 2>&1")
                if (startRes.isSuccess) return@runCatching
            }
            val monkeyRes = exec("monkey -p ${entry.packageName.shellQuote()} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1")
            if (!monkeyRes.isSuccess) error("该应用没有可启动的入口 Activity")
        }
    }

    /** Open the Android system App Info page for [packageName]. */
    fun openSystemAppInfo(context: Context, packageName: String) {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    /**
     * Uninstall [entry] via root `pm` / `cmd package`.
     * - [keepData]: pass `-k` to retain `/data/data` and external data
     * - [uninstallUpdatesOnly]: omit `--user` on updated system apps to roll back to factory ROM version
     */
    suspend fun uninstallApp(
        entry: InstalledAppEntry,
        keepData: Boolean = false,
        uninstallUpdatesOnly: Boolean = false,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (entry.packageName == "android" || entry.packageName == "com.android.systemui") {
                error("禁止卸载核心系统组件 (${entry.packageName})")
            }
            val cmd = when {
                uninstallUpdatesOnly -> "pm uninstall ${entry.packageName.shellQuote()} 2>&1"
                keepData -> "cmd package uninstall -k --user ${entry.userId} ${entry.packageName.shellQuote()} 2>&1"
                else -> "pm uninstall --user ${entry.userId} ${entry.packageName.shellQuote()} 2>&1"
            }
            val res = exec(cmd)
            val output = (res.out + res.err).joinToString("\n").trim()
            if (res.isSuccess && output.contains("Success", ignoreCase = true)) {
                PackageIconResolver.refreshSync()
                if (uninstallUpdatesOnly) "已卸载系统应用更新：${entry.label}" else "已卸载：${entry.label}"
            } else {
                error(output.ifBlank { "卸载失败" })
            }
        }
    }

    /** Freeze (`enable = false`) or unfreeze (`enable = true`) an installed package. */
    suspend fun setAppEnabled(entry: InstalledAppEntry, enable: Boolean): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!enable && (entry.packageName == "android" || entry.packageName == "com.android.systemui" || entry.packageName == ksuApp.packageName)) {
                error("禁止冻结关键系统组件或当前管理器")
            }
            val verb = if (enable) "enable" else "disable-user"
            val res = exec("pm $verb --user ${entry.userId} ${entry.packageName.shellQuote()} 2>&1")
            val output = (res.out + res.err).joinToString("\n").trim()
            if (res.isSuccess) {
                PackageIconResolver.refreshSync()
                if (enable) "已解冻启用：${entry.label}" else "已冻结停用：${entry.label}"
            } else {
                error(output.ifBlank { "操作失败" })
            }
        }
    }

    /** Force-stop a running app via root `am force-stop`. */
    suspend fun forceStopApp(entry: InstalledAppEntry): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val res = exec("am force-stop --user ${entry.userId} ${entry.packageName.shellQuote()} 2>&1")
            if (res.isSuccess) "已强行停止：${entry.label}"
            else error((res.out + res.err).joinToString("\n").ifBlank { "强行停止失败" })
        }
    }

    /** Clear all app data (`pm clear`) or clear only cache directories (`cacheOnly = true`). */
    suspend fun clearAppStorage(entry: InstalledAppEntry, cacheOnly: Boolean): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (cacheOnly) {
                val targets = listOf(
                    "${entry.dataDir}/cache",
                    "${entry.dataDir}/code_cache",
                    "${entry.deviceProtectedDataDir}/cache",
                    "${entry.deviceProtectedDataDir}/code_cache",
                    "${entry.externalDataDir}/cache",
                )
                val rmArgs = targets.joinToString(" ") { p -> "${p.shellQuote()}/*" }
                exec("rm -rf $rmArgs 2>/dev/null")
                "已清除缓存：${entry.label}"
            } else {
                if (entry.packageName == ksuApp.packageName) error("不能在此清除当前管理器自身数据")
                val res = exec("pm clear --user ${entry.userId} ${entry.packageName.shellQuote()} 2>&1")
                val output = (res.out + res.err).joinToString("\n").trim()
                if (res.isSuccess && output.contains("Success", ignoreCase = true)) {
                    "已清除全部数据：${entry.label}"
                } else {
                    error(output.ifBlank { "清除数据失败" })
                }
            }
        }
    }
}

/** A package removed from the package manager but restorable from a private backup. */
data class FakeUninstallRecord(
    val packageName: String,
    val label: String,
    val userId: Int,
    val versionName: String,
    val versionCode: Long,
    val backupDir: String,
    val apkCount: Int,
    val backedUpAt: Long,
)

/**
 * "Fake uninstall": back up the APK(s), remove the package with `-k` so its
 * data survives, and keep a manifest so it can be installed again later.
 * Backups live under /data/adb so they survive reboots and app-data clears.
 */
object FakeUninstallRepository {
    private const val ROOT = "/data/adb/ksu/fake-uninstall"
    // Backups created by older builds lived under /data/adb/yusu. Keep reading them
    // so already-hidden apps remain visible and restorable; new hides use ROOT above.
    private const val LEGACY_ROOT = "/data/adb/yusu/fake-uninstall"

    internal val backupRoots: List<String> = listOf(ROOT, LEGACY_ROOT)

    /** Whether [parent] is a fake-uninstall backup root (new or legacy location). */
    internal fun isBackupRoot(parent: String): Boolean {
        val norm = parent.trimEnd('/').ifEmpty { "/" }
        return backupRoots.any { norm == it }
    }

    /**
     * Path of the APK bundle backing a package-named directory directly inside a
     * fake-uninstall root, or null when [parent] is not such a root / [name] is not
     * a package-like directory name. Used by the file browser to show the app icon.
     */
    internal fun backupApksPath(parent: String, name: String): String? {
        if (!isBackupRoot(parent)) return null
        if (!name.matches(Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+"))) return null
        return "${parent.trimEnd('/')}/$name/backup.apks"
    }

    private fun String.shellQuote(): String = "'" + replace("'", "'\\''") + "'"

    private fun exec(cmd: String): Shell.Result {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        return getRootShell().newJob().add(cmd).to(out, err).exec()
    }

    /** All packages currently hidden by fake-uninstall, newest first. */
    fun list(): List<FakeUninstallRecord> {
        val found = listOf(ROOT, LEGACY_ROOT).flatMap { root ->
            exec("find ${root.shellQuote()} -mindepth 2 -maxdepth 2 -name manifest -type f 2>/dev/null").out
        }
        return found.mapNotNull { line ->
            val path = line.trim().ifBlank { return@mapNotNull null }
            runCatching {
                val props = FileManagerRepository.readText(path).lineSequence()
                    .mapNotNull { row ->
                        val at = row.indexOf('=')
                        if (at <= 0) null else row.substring(0, at) to row.substring(at + 1)
                    }.toMap()
                FakeUninstallRecord(
                    packageName = props["package"].orEmpty(),
                    label = runCatching { URLDecoder.decode(props["label"].orEmpty(), "UTF-8") }
                        .getOrDefault(props["label"].orEmpty()),
                    userId = props["userId"]?.toIntOrNull() ?: 0,
                    versionName = runCatching { URLDecoder.decode(props["versionName"].orEmpty(), "UTF-8") }
                        .getOrDefault(props["versionName"].orEmpty()),
                    versionCode = props["versionCode"]?.toLongOrNull() ?: 0L,
                    backupDir = FileManagerRepository.parent(path),
                    apkCount = props["apkCount"]?.toIntOrNull() ?: 0,
                    backedUpAt = props["backedUpAt"]?.toLongOrNull() ?: 0L,
                )
            }.getOrNull()?.takeIf { it.packageName.isNotBlank() }
        }.sortedByDescending { it.backedUpAt }
    }

    /**
     * Back up base + split APKs into a `.apks` bundle, then uninstall with `-k`.
     * The app disappears from the launcher, Settings and `pm list packages`,
     * while /data/data and external data stay untouched for a later restore.
     */
    suspend fun hide(entry: InstalledAppEntry): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (entry.packageName == "android" || entry.packageName == "com.android.systemui" ||
                entry.packageName == ksuApp.packageName
            ) error("禁止伪卸载核心系统组件或当前管理器")
            if (entry.isSystem && !entry.isUpdatedSystem) {
                error("系统内置应用不支持伪卸载，请使用冻结功能")
            }

            val dir = "${ROOT}/${entry.packageName}"
            if (!exec("mkdir -p -- ${dir.shellQuote()}").isSuccess) error("无法创建备份目录")

            val apks = (listOf(entry.sourceDir) + entry.splitSourceDirs).filter { it.isNotBlank() }
            if (apks.isEmpty()) error("未找到可备份的 APK")
            val archivePath = "$dir/backup.apks"
            FileManagerRepository.openWriteStream(archivePath).buffered().use { out ->
                java.util.zip.ZipOutputStream(out).use { zip ->
                    apks.forEachIndexed { index, apk ->
                        val entryName = if (index == 0) "base.apk" else "split_$index.apk"
                        zip.putNextEntry(java.util.zip.ZipEntry(entryName))
                        FileManagerRepository.openStream(apk).use { input -> input.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }

            val manifest = buildString {
                append("package=").append(entry.packageName).append('\n')
                append("label=").append(URLEncoder.encode(entry.label, "UTF-8")).append('\n')
                append("userId=").append(entry.userId).append('\n')
                append("versionName=").append(URLEncoder.encode(entry.versionName, "UTF-8")).append('\n')
                append("versionCode=").append(entry.versionCode).append('\n')
                append("apkCount=").append(apks.size).append('\n')
                append("backedUpAt=").append(System.currentTimeMillis()).append('\n')
            }
            FileManagerRepository.writeText("$dir/manifest", manifest)

            val res = exec("cmd package uninstall -k --user ${entry.userId} ${entry.packageName.shellQuote()} 2>&1")
            val output = (res.out + res.err).joinToString("\n").trim()
            if (!res.isSuccess || !output.contains("Success", ignoreCase = true)) {
                error("伪卸载失败：$output（备份已保留在 $dir）")
            }
            PackageIconResolver.refreshSync()
            "已伪卸载：${entry.label}（数据已保留，可在“已隐藏应用”中还原）"
        }
    }

    /** Reinstall from the preserved `.apks` bundle using the same split installer. */
    suspend fun restore(record: FakeUninstallRecord): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            // Kotlin interpolation: brace the property so the whole value is used,
            // not `$record` (its toString) followed by a literal `.backupDir/...`.
            val backupDir = record.backupDir.trimEnd('/')
            val archivePath = "$backupDir/backup.apks"
            // /data/adb is not visible to the unprivileged app process, so java.io.File.isFile
            // always reports false here even when the root-owned backup is intact.
            if (!FileManagerRepository.exists(archivePath)) error("备份文件缺失：$archivePath")
            // Stage into app cache: pm and the archive reader cannot access the
            // privileged /data/adb path directly.
            val staged = File(ksuApp.cacheDir, "fake-uninstall-${record.packageName}.apks")
            try {
                FileManagerRepository.openStream(archivePath).use { input ->
                    staged.outputStream().buffered().use { input.copyTo(it) }
                }
                when (val result = FileManagerRepository.installApk(staged.absolutePath)) {
                    is FileManagerRepository.InstallResult.Success -> Unit
                    else -> error("还原失败：$result")
                }
            } finally {
                runCatching { staged.delete() }
            }
            // Remove the entire backup directory (manifest + backup.apks). Deleting only
            // the manifest left stale entries in the hidden list and kept the cached
            // bundle on disk, so the package still appeared as "hidden" after restore.
            // Guard the rm -rf with a strict path whitelist: only our own backup dirs.
            require(backupDir == ROOT || backupDir == LEGACY_ROOT ||
                backupDir.startsWith("$ROOT/") || backupDir.startsWith("$LEGACY_ROOT/")
            ) { "拒绝清理非法备份路径：$backupDir" }
            val cleaned = exec("rm -rf -- ${backupDir.shellQuote()}")
            if (!cleaned.isSuccess) error("还原成功，但清理备份目录失败：$backupDir")
            PackageIconResolver.refreshSync()
            "已还原：${record.label}"
        }
    }
}
