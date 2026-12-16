package com.vorthas.yusu.data.filemanager

import android.util.Log
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuFileInputStream
import com.topjohnwu.superuser.io.SuFileOutputStream
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.ui.util.getRootShell
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.util.Locale

/** A single row in a file-manager pane. */
data class FileEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val mode: String,
    /** Raw symlink target (`ls -l` right-hand side) when this entry is a link. */
    val linkTarget: String? = null,
) {
    val isLink: Boolean get() = linkTarget != null
}

/** Result of an archive extraction, with the number of files written. */
data class ExtractResult(val files: Int, val skipped: Int)

/** Formats offered by the file manager's "compress" action. */
enum class CompressFormat(val extension: String) {
    ZIP(".zip"), TAR(".tar"), SEVEN_Z(".7z"),
}

/** Result of a compression run; a cancelled run deletes its partial output. */
data class CompressResult(val files: Int, val skipped: Int, val cancelled: Boolean)

/** One path to write into a new archive, with its sanitized relative name. */
internal data class CompressSource(
    val name: String,
    val path: String?,
    val isDirectory: Boolean,
    val size: Long,
)

/**
 * Content kind used to select a safe viewer. Sniffed from header bytes first; the file
 * name is only a fallback hint. Binary/archive files must never be handed to a text
 * field: replacing their NUL bytes produces millions of U+FFFD chars and Compose text
 * layout then blocks the main thread indefinitely.
 */
enum class FileKind {
    TEXT, ARCHIVE, ELF, DEX, IMAGE, VIDEO, PDF, SQLITE, BINARY,
}

/** One bounded read. Holds at most `bytes.size` bytes in memory. */
data class FilePage(
    val offset: Long,
    val totalBytes: Long,
    val bytes: ByteArray,
    val text: String,
    val kind: FileKind,
) {
    val atEnd: Boolean get() = offset + bytes.size >= totalBytes

    /** 16 bytes per row with an ASCII column; built only for binary pages. */
    fun hexDump(): String = buildString(bytes.size * 4) {
        for (rowStart in bytes.indices step 16) {
            append(String.format(Locale.ROOT, "%08X  ", offset + rowStart))
            for (i in 0 until 16) {
                val index = rowStart + i
                if (index < bytes.size) {
                    append(String.format(Locale.ROOT, "%02X", bytes[index].toInt() and 0xFF))
                } else {
                    append("  ")
                }
                append(' ')
                if (i == 7) append(' ')
            }
            append(" |")
            for (i in 0 until 16) {
                val index = rowStart + i
                if (index < bytes.size) {
                    val value = bytes[index].toInt() and 0xFF
                    append(if (value in 0x20..0x7E) value.toChar() else '.')
                } else {
                    append(' ')
                }
            }
            append("|\n")
        }
    }
}

/**
 * Root-aware file operations for the built-in file manager.
 *
 * Listing and stream IO go through libsu's SuFile/SuFileInputStream; mutations that would be
 * awkward through the File API (recursive delete, rename across mounts, chmod) go through the
 * existing privileged shell. Every path used in a shell command is single-quoted.
 */
object FileManagerRepository {
    private const val TAG = "FileManagerRepo"

    /** Canonical primary-storage path; avoid the /sdcard symlink so path-derived checks are stable. */
    fun defaultLeft(): String = "/storage/emulated/0"

    fun defaultRight(): String = "/data/adb"

    /** POSIX-style single-quote, safe for interpolation into a shell command. */
    private fun String.shellQuote(): String = "'" + replace("'", "'\\''") + "'"

    /**
     * Shell for all file-manager operations.
     *
     * Use the GLOBAL mount namespace (`su -g`): KernelSU's default inherited namespace can expose
     * only the manager's own app data plus a few world-traversable system entries, which is why
     * /data/data, /data/user_de and app install directories looked empty even though MT Manager
     * listed them normally. The global namespace gives the file manager the same unfiltered view
     * as a standard root file manager.
     */
    private fun fmShell(): Shell = getRootShell(globalMnt = true)

    /** Bind SuFile to the global root shell so all checks/IO use an unfiltered privileged session. */
    private fun rootFile(path: String): SuFile = SuFile(path).apply { setShell(fmShell()) }

    private fun modeOf(file: SuFile): String = buildString {
        append(if (file.isDirectory) 'd' else '-')
        append(if (file.canRead()) 'r' else '-')
        append(if (file.canWrite()) 'w' else '-')
        append(if (file.canExecute()) 'x' else '-')
    }

    fun joinPath(directory: String, name: String): String = directory.trimEnd('/') + "/" + name

    fun parent(path: String): String {
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        val slash = normalized.lastIndexOf('/')
        return if (slash <= 0) "/" else normalized.substring(0, slash)
    }

    /** Raw `readlink` target, or null when [path] is not a symlink. */
    fun readLink(path: String): String? = runCatching {
        exec("readlink -- ${path.shellQuote()}").out.firstOrNull()?.trim()?.ifBlank { null }
    }.getOrDefault(null)

    /** Lexically resolve `.`/`..` without touching the filesystem. */
    private fun normalizePath(path: String): String {
        val absolute = path.startsWith("/")
        val parts = mutableListOf<String>()
        for (part in path.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") {
                    parts.removeAt(parts.lastIndex)
                } else if (!absolute) {
                    parts.add("..")
                }
                else -> parts.add(part)
            }
        }
        return (if (absolute) "/" else "") + parts.joinToString("/")
    }

    /**
     * Follow a symlink chain to its final path. Relative targets are resolved against the
     * link's parent directory. Bounded depth protects against link loops.
     */
    fun resolveLink(path: String, maxDepth: Int = 16): String {
        var current = path
        repeat(maxDepth) {
            val target = readLink(current) ?: return normalizePath(current)
            current = if (target.startsWith("/")) target
            else parent(current).trimEnd('/') + "/" + target
            current = normalizePath(current)
        }
        return current
    }

    /**
     * Run a command on the file-manager shell.
     *
     * IMPORTANT: libsu 6.0.0's `Job.exec()` WITHOUT external output lists loses stdout in
     * this environment (returns code=0 with EMPTY output for every command, even `echo`),
     * while the `Job.to(out, err)` variant works reliably. All shell access in this
     * repository MUST go through this helper.
     */
    private fun exec(vararg cmd: String): Shell.Result {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        return fmShell().newJob().add(*cmd).to(out, err).exec()
    }

    private val lsFieldSplit = Regex("\\s+")

    /**
     * MT Manager-style raw view for Android's scoped-storage directories.
     *
     * FUSE only exposes the directories belonging to the calling uid under
     * /storage/emulated/0/Android/data (and /obb). Even a privileged shell can
     * get a filtered view there, which is why some apps' data folders appeared
     * empty while MT Manager listed them from the backing /data/media/0 path.
     * Returns the real filesystem path plus the prefix to map entries back to.
     */
    private fun rawListingPath(path: String): Pair<String, String?> {
        val legacyRoot = "/storage/emulated/0"
        val inScoped = path == "$legacyRoot/Android/data" ||
            path.startsWith("$legacyRoot/Android/data/") ||
            path == "$legacyRoot/Android/obb" ||
            path.startsWith("$legacyRoot/Android/obb/")
        if (!inScoped) return path to null
        val raw = "/data/media/0" + path.removePrefix(legacyRoot)
        // Do not gate on SuFile.exists(): if that probe fails, the raw listing itself is still
        // authoritative and collect() will fall back to the FUSE view only when `ls` fails.
        // Map entries from the backing path back to the user-visible sdcard path.
        return raw to "/data/media/0"
    }

    /**
     * Package-manager backed supplement for privileged app containers.
     *
     * Android's app-data tree is only readable by root and, on some builds, the inherited
     * root-shell mount namespace still exposes only the manager's own data. `pm list packages -f`
     * is visible without root, so rebuilding the container entries from installed packages keeps
     * /data/data, /data/user/<id>, /data/user_de/<id>, /data/app and Android/data|obb navigable
     * even when a raw `ls` view is incomplete. Entries are added only when the path really exists
     * in the global root shell, so this never creates phantom folders.
     */
    private fun packageBackedEntries(path: String): List<FileEntry> {
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        val userRoot = Regex("^/data/user/(\\d+)$").matchEntire(normalized)?.groupValues?.get(1)
        val userDeRoot = Regex("^/data/user_de/(\\d+)$").matchEntire(normalized)?.groupValues?.get(1)
        val legacyRoot = "/storage/emulated/0"
        val supported = normalized == "/data/data" || normalized == "/data/app" ||
            userRoot != null || userDeRoot != null ||
            normalized == "$legacyRoot/Android/data" || normalized == "$legacyRoot/Android/obb"
        if (!supported) return emptyList()

        val result = runCatching { exec("pm list packages -f") }.getOrNull() ?: return emptyList()
        val entries = LinkedHashMap<String, FileEntry>()
        result.out.forEach { rawLine ->
            val line = rawLine.trim()
            if (!line.startsWith("package:")) return@forEach
            val body = line.removePrefix("package:")
            val separator = body.lastIndexOf('=')
            if (separator <= 0) return@forEach
            val source = body.substring(0, separator)
            val pkg = body.substring(separator + 1).trim()
            if (pkg.isBlank()) return@forEach

            val candidates = mutableListOf<String>()
            when {
                normalized == "/data/app" && source.startsWith("/data/app/") -> {
                    candidates += source.substringBeforeLast('/', "")
                }
                normalized == "/data/data" -> candidates += "/data/data/$pkg"
                userRoot != null -> candidates += "/data/user/$userRoot/$pkg"
                userDeRoot != null -> candidates += "/data/user_de/$userDeRoot/$pkg"
                normalized == "$legacyRoot/Android/data" -> candidates += "$legacyRoot/Android/data/$pkg"
                normalized == "$legacyRoot/Android/obb" -> candidates += "$legacyRoot/Android/obb/$pkg"
            }
            candidates.filter { it.isNotBlank() }.forEach { candidate ->
                if (entries.containsKey(candidate)) return@forEach
                val probe = if (candidate.startsWith("$legacyRoot/Android/")) {
                    "/data/media/0" + candidate.removePrefix(legacyRoot)
                } else candidate
                if (!isDirectory(probe)) return@forEach
                entries[candidate] = FileEntry(
                    path = candidate,
                    name = candidate.substringAfterLast('/'),
                    isDirectory = true,
                    size = 0L,
                    lastModified = 0L,
                    mode = "drwx------",
                )
            }
        }
        return entries.values.toList()
    }

    private fun withPackageBackedEntries(path: String, entries: List<FileEntry>): List<FileEntry> {
        val supplement = packageBackedEntries(path)
        if (supplement.isEmpty()) return entries
        return (entries + supplement).distinctBy { it.path.trimEnd('/') }
    }

    fun list(path: String): List<FileEntry> {
        // Fast path: ONE shell round-trip parses every entry (permissions, size, date,
        // type). The naive per-file SuFile.isDirectory/length/lastModified/canX approach
        // costs ~6 shell round-trips PER ENTRY, which made large folders take seconds.
        // A trailing slash is REQUIRED: `ls -l` does not follow a symlinked argument
        // (/sdcard -> /storage/...), but `/sdcard/` forces traversal into the target.
        val (fsPath, displayRoot) = rawListingPath(path)
        fun collect(targetPath: String, prefix: String?): List<FileEntry>? {
            val lsTarget = if (targetPath == "/") "/" else targetPath.trimEnd('/') + "/"
            val result = runCatching { exec("ls -Apl -- ${lsTarget.shellQuote()}") }
                .onFailure { Log.d(TAG, "list exec threw: $it") }
                .getOrNull() ?: return null
            if (!result.isSuccess) return null
            val lines = result.out.filter { it.isNotBlank() && !it.startsWith("total ") }
            val parsed = lines.map { line -> line to parseLsLine(line, targetPath) }
            val entries = buildList {
                parsed.forEach { (_, entry) -> entry?.let(::add) }
                // A single unusual entry must never make an otherwise readable
                // directory appear incomplete. Recover rejected lines with stat().
                parsed.forEach { (line, entry) ->
                    if (entry == null) parseLenientLsLine(line, targetPath)?.let(::add)
                }
            }
            if (entries.isEmpty() && lines.isNotEmpty()) return emptyList()
            return entries.map { entry ->
                if (prefix == null || !entry.path.startsWith(prefix)) entry
                else entry.copy(path = "/storage/emulated/0" + entry.path.removePrefix(prefix))
            }
        }

        val sort = compareBy<FileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() }
        val primary = collect(fsPath, displayRoot)
        if (primary != null) return withPackageBackedEntries(path, primary).sortedWith(sort)
        // Scoped-storage fallback: the FUSE view may hide other apps' directories.
        if (displayRoot != null && fsPath != path) {
            val fallback = collect(path, null)
            if (fallback != null) return withPackageBackedEntries(path, fallback).sortedWith(sort)
        }
        // Fallback: SuFile per-file queries (slow but robust).
        return withPackageBackedEntries(path, listFallback(path)).sortedWith(sort)
    }

    /**
     * Parse one `ls -Apl` line relative to [directory]; null for headers/total lines.
     *
     * Tokenizing instead of a fixed regex is deliberate: the old regex silently
     * dropped every entry whose permission field carried an ACL ('+') or SELinux
     * ('.') marker, and every entry using the classic `MMM dd HH:MM` timestamp.
     * Both are common inside /data/app, /data/data and FUSE-backed Android/data.
     */
    private fun parseLsLine(line: String, directory: String): FileEntry? {
        if (line.isBlank() || line.startsWith("total ")) return null
        val tokens = line.trim().split(lsFieldSplit)
        if (tokens.size < 8) return null
        val perms = tokens[0]
        if (perms.length !in 10..11 || perms[0] !in "-dlbcpsD") return null
        if (!perms.substring(1, 10).all { it in "rwxstSTxX-?" }) return null
        val size = tokens[4].toLongOrNull() ?: 0L
        // `ls -l` uses "YYYY-MM-DD HH:MM" on toybox; some builds use "MMM dd HH:MM".
        val isoDate = tokens[5].length == 10 && tokens[5][4] == '-'
        val nameStart = if (isoDate) 7 else 8
        if (tokens.size <= nameStart) return null
        val tail = tokens.drop(nameStart).joinToString(" ")
        val separator = " -> "
        val isLink = perms.startsWith('l')
        val rawName = tail.substringBefore(separator).trim()
        if (rawName.isEmpty()) return null
        val name = rawName.trimEnd('/')
        if (name.isEmpty() || name == "." || name == "..") return null
        val linkTarget = if (isLink && tail.contains(separator)) {
            tail.substringAfter(separator).trim().ifBlank { null }
        } else null
        val lastModified = if (isoDate) parseLsDate(tokens[5], tokens[6])
        else parseClassicLsDate(tokens[5], tokens[6], tokens[7])
        return FileEntry(
            path = directory.trimEnd('/') + "/" + name,
            name = name,
            isDirectory = perms.startsWith('d') || rawName.endsWith('/'),
            size = if (perms.startsWith('d') || rawName.endsWith('/')) 0L else size,
            lastModified = lastModified,
            mode = perms,
            linkTarget = linkTarget,
        )
    }

    /** Last-resort parser: recovers the name from a line the tokenizer rejected. */
    private fun parseLenientLsLine(line: String, directory: String): FileEntry? {
        val name = line.trim().split(lsFieldSplit).lastOrNull().orEmpty().trimStart('/')
            .ifEmpty { return null }
        if (name == "." || name == ".." || name.contains(" -> ")) return null
        val path = joinPath(directory, name)
        val dir = isDirectory(path)
        return FileEntry(
            path = path,
            name = name,
            isDirectory = dir,
            size = if (dir) 0L else fileSize(path),
            lastModified = runCatching { rootFile(path).lastModified() }.getOrDefault(0L),
            mode = runCatching { modeOf(rootFile(path)) }.getOrDefault("----"),
            linkTarget = readLink(path),
        )
    }

    private fun parseLsDate(date: String, time: String): Long = runCatching {
        val localDate = java.time.LocalDate.parse(date)
        val localTime = runCatching { java.time.LocalTime.parse(time) }
            .getOrElse { java.time.LocalTime.MIN }
        java.time.ZonedDateTime.of(localDate, localTime, java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private fun parseClassicLsDate(month: String, day: String, time: String): Long = runCatching {
        val monthValue = java.time.Month.valueOf(month.uppercase(Locale.ROOT)).value
        var date = java.time.LocalDate.now()
            .withMonth(monthValue)
            .withDayOfMonth(day.toInt())
        if (date.isAfter(java.time.LocalDate.now())) date = date.minusYears(1)
        java.time.ZonedDateTime.of(
            date,
            runCatching { java.time.LocalTime.parse(time) }.getOrDefault(java.time.LocalTime.MIN),
            java.time.ZoneId.systemDefault(),
        ).toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private fun listFallback(path: String): List<FileEntry> {
        val directory = rootFile(path)
        if (!directory.isDirectory) return emptyList()
        val files = runCatching { directory.listFiles() }.getOrNull() ?: return emptyList()
        return files
            .map { file ->
                FileEntry(
                    path = file.path,
                    name = file.name.ifEmpty { file.path },
                    isDirectory = file.isDirectory,
                    size = if (file.isDirectory) 0L else runCatching { file.length() }.getOrDefault(0L),
                    lastModified = runCatching { file.lastModified() }.getOrDefault(0L),
                    mode = runCatching { modeOf(file) }.getOrDefault("----"),
                    linkTarget = readLink(file.path),
                )
            }
            .sortedWith(compareBy<FileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    /** A search hit with its type pre-resolved, so the UI needs no follow-up stat. */
    data class SearchResult(val path: String, val isDir: Boolean)

    /**
     * Recursive case-insensitive name search under [path], capped at 200 results.
     * Runs find twice (dirs, then everything else) so each hit carries its type —
     * the result consumer may disappear (dialog dismissed) before a follow-up
     * stat could run, which silently cancelled some result taps.
     */
    fun search(path: String, query: String): List<SearchResult> {
        if (query.isBlank()) return emptyList()
        // Sanitize the glob: keep letters/digits/CJK/spaces/dots/dashes/underscores only.
        val escaped = query.filter { it.isLetterOrDigit() || it in " .-_（）()中文" || it.code > 0x2E7F }.trim()
        if (escaped.isEmpty()) return emptyList()
        // toybox find does NOT follow a symlinked starting point (/sdcard -> /storage/...),
        // so resolve the real path first and search there.
        val realPath = runCatching {
            exec("realpath ${path.shellQuote()}").out.firstOrNull()?.trim().orEmpty()
        }.getOrElse {
            logFailure("realpath $path", it)
            ""
        }.ifBlank { path.trimEnd('/') }
        val cap = "head -n 200"
        val dirCmd = "find ${realPath.shellQuote()} -maxdepth 6 -type d -iname '*$escaped*' 2>/dev/null | $cap"
        val fileCmd = "find ${realPath.shellQuote()} -maxdepth 6 ! -type d -iname '*$escaped*' 2>/dev/null | $cap"
        val dirs = runCatching { exec(dirCmd).out }.getOrElse { logFailure("search '$query'", it); return emptyList() }
        val files = runCatching { exec(fileCmd).out }.getOrDefault(emptyList())
        // Map results back to the user-facing path (e.g. keep /sdcard prefix instead of
        // /storage/emulated/0) so result rows read the same as the file list.
        val display = path.trimEnd('/')
        fun rewrite(list: List<String>) = if (realPath != display) {
            list.map { it.replaceFirst(realPath, display) }
        } else list
        return (rewrite(dirs).map { SearchResult(it, true) } +
            rewrite(files).map { SearchResult(it, false) })
            .filter { it.path.isNotBlank() }
            .take(200)
    }

/** Structured outcome of an APK install, so the UI can react per failure type. */
sealed class InstallResult {
    data object Success : InstallResult()
    /** System server could not read the file (FUSE/private dir). */
    data class Unreadable(val detail: String) : InstallResult()
    /** Installed version is newer than the APK; pass [allowDowngrade] to retry with -d. */
    data class Downgrade(val detail: String, val allowDowngrade: Boolean = false) : InstallResult()
    /** Target app is currently running; [forceStop] retries after stopping it. */
    data class AppRunning(val packageName: String, val detail: String, val forceStop: Boolean = false) : InstallResult()
    data class SignatureMismatch(val detail: String) : InstallResult()
    data class InsufficientStorage(val detail: String) : InstallResult()
    data class ParseFailed(val detail: String) : InstallResult()
    data class Failed(val code: String?, val detail: String) : InstallResult()
}

    /** Install an APK (or `.apks` / `.xapk` split bundle) through the root package manager. */
    fun installApk(path: String, allowDowngrade: Boolean = false, forceStop: Boolean = false): InstallResult {
        val lowerName = path.substringAfterLast('/').lowercase()
        if (lowerName.endsWith(".apks") || lowerName.endsWith(".xapk")) {
            return installSplitApkBundle(path, allowDowngrade)
        }

        // system_server cannot read APKs from FUSE paths (/sdcard, Android/data/...):
        // "System server has no access to read file context u:object_r:fuse:s0".
        // Copy into /data/local/tmp (which pm can read) and install from there.
        val staged = "/data/local/tmp/yusu_install_${System.currentTimeMillis()}.apk"
        val stagedOk = runCatching {
            exec("cp -- ${path.shellQuote()} ${staged.shellQuote()} && chmod 0644 ${staged.shellQuote()}")
        }.getOrNull()?.isSuccess == true
        if (!stagedOk) {
            exec("rm -f ${staged.shellQuote()}")
            return InstallResult.Unreadable("Cannot read APK (FUSE/private dir)")
        }

        // Stop the target app when requested, so an in-use APK can be replaced.
        if (forceStop) {
            apkInfo(path, ksuApp.cacheDir, ksuApp.packageManager)?.packageName?.let { pkg ->
                if (pkg.isNotBlank()) runCatching { exec("am force-stop ${pkg.shellQuote()}") }
            }
        }

        val flag = if (allowDowngrade) "-d" else ""
        val command = buildString {
            append("pm install -r --user 0 ")
            if (flag.isNotEmpty()) append("$flag ")
            append("-- ${staged.shellQuote()} 2>&1")
        }
        val result = runCatching { exec(command) }
            .getOrElse { return InstallResult.Failed(null, it.message ?: "Install failed") }
        exec("rm -f ${staged.shellQuote()}")

        return parsePmInstallOutput(result).also {
            if (it is InstallResult.Success) PackageIconResolver.refreshAsync()
        }
    }

    private fun installSplitApkBundle(bundlePath: String, allowDowngrade: Boolean): InstallResult {
        val cacheStage = File(ksuApp.cacheDir, "fm-apks-install/${System.currentTimeMillis()}").apply { mkdirs() }
        val remoteStage = "/data/local/tmp/yusu_apks_${System.currentTimeMillis()}"
        return try {
            val allItems = runCatching { FileViewerRepository.listArchive(bundlePath, ksuApp.cacheDir, limit = 500) }
                .getOrDefault(emptyList())
            val apkEntries = allItems.filter { !it.directory && it.name.endsWith(".apk", ignoreCase = true) }
            if (apkEntries.isEmpty()) return InstallResult.ParseFailed("压缩包内未找到 APK 分包")

            ArchiveOperations.transferFromArchive(
                archivePath = bundlePath,
                selectedInnerPaths = apkEntries.map { it.name },
                targetDir = cacheStage.absolutePath,
                move = false,
                cacheDir = ksuApp.cacheDir,
            )
            val extractedApks = cacheStage.walkTopDown().filter { it.isFile && it.name.endsWith(".apk", true) }.toList()
            if (extractedApks.isEmpty()) return InstallResult.ParseFailed("解压分包失败")

            exec("mkdir -p ${remoteStage.shellQuote()}")
            val remoteFiles = ArrayList<Pair<String, Long>>(extractedApks.size)
            for ((idx, apk) in extractedApks.withIndex()) {
                val rPath = "$remoteStage/split_$idx.apk"
                val ok = exec("cp -- ${apk.absolutePath.shellQuote()} ${rPath.shellQuote()} && chmod 0644 ${rPath.shellQuote()}").isSuccess
                if (!ok) return InstallResult.Unreadable("无法暂存分包 ${apk.name}")
                remoteFiles += rPath to apk.length()
            }

            val flag = if (allowDowngrade) "-d " else ""
            val createRes = exec("pm install-create -r --user 0 $flag 2>&1")
            val createOut = (createRes.out + createRes.err).joinToString("\n")
            val sessionId = Regex("\\[(\\d+)]").find(createOut)?.groupValues?.getOrNull(1)
                ?: return InstallResult.Failed(null, createOut.take(200))

            for ((idx, pair) in remoteFiles.withIndex()) {
                val (rPath, len) = pair
                val wRes = exec("pm install-write -S $len $sessionId split_$idx.apk ${rPath.shellQuote()} 2>&1")
                if (!wRes.isSuccess) {
                    exec("pm install-abandon $sessionId >/dev/null 2>&1")
                    return parsePmInstallOutput(wRes)
                }
            }
            val commitRes = exec("pm install-commit $sessionId 2>&1")
            parsePmInstallOutput(commitRes).also {
                if (it is InstallResult.Success) PackageIconResolver.refreshAsync()
            }
        } finally {
            runCatching { cacheStage.deleteRecursively() }
            runCatching { exec("rm -rf ${remoteStage.shellQuote()}") }
        }
    }

    private fun parsePmInstallOutput(result: Shell.Result): InstallResult {
        val output = (result.out + result.err).joinToString("\n").trim()
        val code = Regex("Failure\\s*\\[(INSTALL_FAILED_[A-Z0-9_]+)\\]", RegexOption.IGNORE_CASE)
            .find(output)?.groupValues?.get(1)
        val detail = output.lineSequence().lastOrNull { it.isNotBlank() }?.take(300) ?: ""
        return when {
            output.contains("Success", ignoreCase = true) && result.isSuccess -> InstallResult.Success
            code == "INSTALL_FAILED_VERSION_DOWNGRADE" -> InstallResult.Downgrade(detail)
            code == "INSTALL_FAILED_UPDATE_INCOMPATIBLE" || code == "INSTALL_FAILED_SIGNATURE_MISMATCH" ->
                InstallResult.SignatureMismatch(detail)
            code == "INSTALL_FAILED_INSUFFICIENT_STORAGE" -> InstallResult.InsufficientStorage(detail)
            code?.contains("PARSE") == true || code == "INSTALL_FAILED_INVALID_APK" -> InstallResult.ParseFailed(detail)
            code == "INSTALL_FAILED_USER_RESTRICTED" || code == "INSTALL_FAILED_VERIFICATION_FAILURE" ->
                InstallResult.Failed(code, detail)
            else -> InstallResult.Failed(code, detail)
        }
    }

    /**
     * Parse APK metadata. Directly readable APKs are parsed in-place with zero file copies;
     * privileged locations are streamed into [cacheDir] and parsed there.
     */
    fun apkInfo(path: String, cacheDir: File, pm: android.content.pm.PackageManager): ApkInfo? =
        runCatching {
            val direct = File(path)
            var staged: File? = null
            val localPath = if (direct.isFile && direct.canRead()) {
                direct.absolutePath
            } else {
                val tmp = File.createTempFile("ysu_apk", ".apk", cacheDir.apply { mkdirs() })
                staged = tmp
                SuFileInputStream.open(rootFile(path)).use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                tmp.absolutePath
            }
            try {
                val packageInfo = pm.getPackageArchiveInfo(localPath, 0) ?: return null
                val app = packageInfo.applicationInfo ?: return null
                app.sourceDir = localPath
                app.publicSourceDir = localPath
                val size = if (direct.isFile && direct.canRead()) direct.length() else fileSize(path)
                val installed = runCatching { pm.getPackageInfo(packageInfo.packageName, 0) }.getOrNull()
                ApkInfo(
                    label = pm.getApplicationLabel(app).toString(),
                    packageName = packageInfo.packageName,
                    versionName = packageInfo.versionName ?: "",
                    versionCode = packageInfo.longVersionCode,
                    minSdk = app.minSdkVersion,
                    targetSdk = app.targetSdkVersion,
                    fileSize = size,
                    installedVersionName = installed?.versionName,
                    installedVersionCode = installed?.longVersionCode,
                )
            } finally {
                staged?.let { runCatching { it.delete() } }
            }
        }.getOrNull()

    data class ApkInfo(
        val label: String,
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val minSdk: Int = 0,
        val targetSdk: Int = 0,
        val fileSize: Long = 0L,
        val installedVersionName: String? = null,
        val installedVersionCode: Long? = null,
    )

    /** Open a root-aware stream for callers that need to parse a file incrementally. */
    fun openStream(path: String): java.io.InputStream = SuFileInputStream.open(rootFile(path))

    fun exists(path: String): Boolean = runCatching { rootFile(path).exists() }.getOrDefault(false)

    fun isDirectory(path: String): Boolean = runCatching { rootFile(path).isDirectory }.getOrDefault(false)

    /** Change permissions with an octal mode such as 0755, including 4-digit special bits. */
    fun chmod(path: String, mode: String, recursive: Boolean): String? {
        if (!mode.matches(Regex("[0-7]{3,4}"))) return "Invalid mode"
        val cmd = "chmod ${if (recursive) "-R " else ""}$mode -- ${path.shellQuote()}"
        val result = exec(cmd)
        return if (result.isSuccess) null else result.err.joinToString("\n").ifBlank { "chmod failed" }
    }

    /**
     * Convert an `ls -l` symbolic permission string (e.g. "drwxrws---") to a
     * 4-digit octal mode ("2770") for editing in the properties dialog.
     * Returns null when the input is not a 10-character ls mode.
     */
    fun symbolicToOctal(mode: String): String? {
        if (mode.length != 10) return null
        // Position of each triad's execute character: user=3, group=6, other=9.
        // Lowercase s/t means setuid/setgid/sticky WITH execute; uppercase means
        // WITHOUT execute — only the lowercase form contributes the x bit.
        fun triadValue(xPos: Int): Int {
            var value = 0
            if (mode[xPos - 2] == 'r') value += 4
            if (mode[xPos - 1] == 'w') value += 2
            if (mode[xPos] == 'x' || mode[xPos] == 's' || mode[xPos] == 't') value += 1
            return value
        }
        val special = (if (mode[3] == 's' || mode[3] == 'S') 4 else 0) +
            (if (mode[6] == 's' || mode[6] == 'S') 2 else 0) +
            (if (mode[9] == 't' || mode[9] == 'T') 1 else 0)
        return "$special${triadValue(3)}${triadValue(6)}${triadValue(9)}"
    }

    /**
     * Build a 4-digit octal mode from the MT-style permission checkbox matrix:
     * [read]/[write]/[execute] each have three entries for owner/group/other.
     * setUid/setGid/sticky map to the leading special digit (4/2/1).
     */
    fun modeFromChecks(
        read: BooleanArray,
        write: BooleanArray,
        execute: BooleanArray,
        setUid: Boolean,
        setGid: Boolean,
        sticky: Boolean,
    ): String {
        fun triad(i: Int): Int = (if (read.getOrNull(i) == true) 4 else 0) +
            (if (write.getOrNull(i) == true) 2 else 0) +
            (if (execute.getOrNull(i) == true) 1 else 0)
        val special = (if (setUid) 4 else 0) + (if (setGid) 2 else 0) + (if (sticky) 1 else 0)
        return "$special${triad(0)}${triad(1)}${triad(2)}"
    }

    /** Inverse of [modeFromChecks]: expand a 4-digit octal mode into the MT checkbox matrix. */
    fun checksFromOctal(octal: String): PermissionChecks {
        val full = octal.padStart(4, '0').takeLast(4)
        val special = full[0] - '0'
        val digits = full.drop(1).map { it - '0' }
        if (special !in 0..7 || digits.size != 3 || digits.any { it !in 0..7 }) return PermissionChecks()
        return PermissionChecks(
            read = booleanArrayOf(*digits.map { it and 4 != 0 }.toBooleanArray()),
            write = booleanArrayOf(*digits.map { it and 2 != 0 }.toBooleanArray()),
            execute = booleanArrayOf(*digits.map { it and 1 != 0 }.toBooleanArray()),
            setUid = special and 4 != 0,
            setGid = special and 2 != 0,
            sticky = special and 1 != 0,
        )
    }

    data class PermissionChecks(
        val read: BooleanArray = booleanArrayOf(false, false, false),
        val write: BooleanArray = booleanArrayOf(false, false, false),
        val execute: BooleanArray = booleanArrayOf(false, false, false),
        val setUid: Boolean = false,
        val setGid: Boolean = false,
        val sticky: Boolean = false,
    )

    /** Display form used by MT: symbolic bits without the type char, plus the octal in parentheses. */
    fun octalToDisplay(octal: String): String {
        // Normalize to 4 digits so the leading special bit is always at index 0.
        val full = octal.padStart(4, '0').takeLast(4)
        val special = full[0] - '0'
        val digits = full.drop(1).map { it - '0' }
        if (special !in 0..7 || digits.any { it !in 0..7 }) return octal
        val chars = digits.mapIndexed { i, d ->
            val base = if (d and 4 != 0) "r" else "-"
            val mid = if (d and 2 != 0) "w" else "-"
            val hasX = d and 1 != 0
            val hasSpecial = (i == 0 && special and 4 != 0) ||
                (i == 1 && special and 2 != 0) ||
                (i == 2 && special and 1 != 0)
            val last = when {
                hasX && hasSpecial -> if (i == 2) "t" else "s"
                hasX -> "x"
                hasSpecial -> if (i == 2) "T" else "S"
                else -> "-"
            }
            base + mid + last
        }.joinToString("")
        // MT shows the 3 permission digits in parentheses (e.g. rw-r--r--(644)).
        return "$chars(${full.drop(1)})"
    }

    /** First bytes of a file, used to tell ELF binaries from shell scripts. */
    fun readHeader(path: String, count: Int = 4): ByteArray =
        SuFileInputStream.open(rootFile(path)).use { input ->
            val buffer = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(buffer, read, count - read)
                if (n <= 0) break
                read += n
            }
            buffer.copyOf(read)
        }

    private fun ByteArray.prefix(vararg values: Int): Boolean =
        size >= values.size && values.indices.all { this[it].toInt() and 0xFF == values[it] }

    private fun ByteArray.ascii(value: String): Boolean =
        size >= value.length && value.indices.all { this[it].toInt().toChar() == value[it] }

    /**
     * Identify the real content type from an 8 KB header (extension is only a hint).
     * Mirrors the reference tool's `SmartFileOpener`: binary and archive files are
     * routed to a hex/chunk viewer instead of the whole-file text editor.
     */
    /** APK detection shared by the file manager and external "Open with" handling.
     *  IM apps and downloaders append numeric or backup suffixes to duplicates (foo.apk.1). */
    fun isApkPath(path: String): Boolean {
        val name = path.substringAfterLast('/')
        val lower = name.lowercase()
        if (lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".apkm") || lower.endsWith(".xapk")) return true
        return Regex("\\.(apk|apks|apkm|xapk)(\\.\\d+|\\.bak|\\.orig|\\.tmp)+$").containsMatchIn(lower)
    }

    fun sniff(path: String): FileKind {
        val head = runCatching { readHeader(path, 8 * 1024) }.getOrDefault(ByteArray(0))
        val byMagic = when {
            head.prefix(0x50, 0x4B, 0x03, 0x04) || head.prefix(0x50, 0x4B, 0x05, 0x06) ||
                head.prefix(0x50, 0x4B, 0x07, 0x08) || head.prefix(0x1F, 0x8B) ||
                head.prefix(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) ||
                head.prefix(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) ||
                head.prefix(0x52, 0x61, 0x72, 0x21) -> FileKind.ARCHIVE
            head.prefix(0x7F, 0x45, 0x4C, 0x46) -> FileKind.ELF
            head.ascii("dex\n") -> FileKind.DEX
            head.prefix(0x89, 0x50, 0x4E, 0x47) || head.prefix(0xFF, 0xD8, 0xFF) ||
                head.ascii("GIF8") || head.ascii("BM") ||
                (head.ascii("RIFF") && head.size >= 12 && head.asciiAt(8, "WEBP")) -> FileKind.IMAGE
            head.asciiAt(4, "ftyp") -> FileKind.VIDEO
            head.prefix(0x1A, 0x45, 0xDF, 0xA3) -> FileKind.VIDEO
            head.ascii("%PDF") -> FileKind.PDF
            head.ascii("SQLite format 3") -> FileKind.SQLITE
            head.prefix(0xFF, 0xFE) || head.prefix(0xFE, 0xFF) ||
                head.prefix(0xEF, 0xBB, 0xBF) -> FileKind.TEXT
            else -> null
        }
        if (byMagic != null) return byMagic

        val name = path.substringAfterLast('/').lowercase()
        val byName = when {
            FileViewerRepository.archiveKind(path) != null -> FileKind.ARCHIVE
            listOf("so", "o", "elf").any { name.endsWith(".$it") } -> FileKind.ELF
            name.endsWith(".dex") -> FileKind.DEX
            listOf("png", "jpg", "jpeg", "gif", "webp", "bmp").any { name.endsWith(".$it") } -> FileKind.IMAGE
            listOf("mp4", "mkv", "webm", "mov", "avi", "flv", "3gp", "ts", "m4v")
                .any { name.endsWith(".$it") } -> FileKind.VIDEO
            name.endsWith(".pdf") -> FileKind.PDF
            listOf("db", "sqlite", "sqlite3").any { name.endsWith(".$it") } -> FileKind.SQLITE
            else -> null
        }
        if (byName != null) return byName

        // NUL / C0 controls (excluding tab, LF, CR, FF) are a reliable binary signal.
        var suspicious = 0
        for (byte in head) {
            val value = byte.toInt() and 0xFF
            if (value == 0 || (value < 0x20 && value !in intArrayOf(9, 10, 12, 13))) suspicious++
        }
        return if (head.isNotEmpty() && suspicious * 20 > head.size) FileKind.BINARY else FileKind.TEXT
    }

    private fun ByteArray.asciiAt(index: Int, value: String): Boolean =
        size >= index + value.length && value.indices.all { this[index + it].toInt().toChar() == value[it] }

    private fun decodePageText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val detected = TextEncoding.detect(bytes)
        return TextEncoding.decodeAll(bytes, detected)
    }

    /**
     * Read a single bounded window at [offset] (64 KiB at most in practice). Never reads
     * the whole file, so binary blobs and GB-sized logs cannot stall text layout. The
     * libsu stream is a pipe, so random access is implemented by bounded skip reads.
     */
    fun readPage(path: String, offset: Long, maxBytes: Int, kind: FileKind): FilePage {
        val total = fileSize(path)
        val start = offset.coerceAtLeast(0L).coerceAtMost(maxOf(0L, total - 1))
        val bytes = SuFileInputStream.open(rootFile(path)).buffered().use { input ->
            var skipped = 0L
            val scratch = ByteArray(16 * 1024)
            while (skipped < start) {
                val want = minOf(scratch.size.toLong(), start - skipped).toInt()
                val count = input.read(scratch, 0, want)
                if (count <= 0) break
                skipped += count
            }
            val want = minOf(maxBytes.toLong(), maxOf(0L, total - skipped)).toInt()
            val buffer = ByteArray(want)
            var read = 0
            while (read < want) {
                val count = input.read(buffer, read, want - read)
                if (count <= 0) break
                read += count
            }
            buffer.copyOf(read)
        }
        return FilePage(start, total, bytes, if (kind == FileKind.TEXT) decodePageText(bytes) else "", kind)
    }

    /**
     * Read a small text file with the charset detected from its head. Callers may pass
     * an explicit charset when the user overrides auto-detection in the editor.
     */
    fun readText(path: String, charset: Charset = Charsets.UTF_8, bomLength: Int = 0): String {
        val bytes = SuFileInputStream.open(rootFile(path)).buffered().use { it.readBytes() }
        return TextEncoding.decodeAll(bytes, TextEncoding.Detected(charset, "", bomLength))
    }

    /** Read up to [maxBytes] raw bytes from [path] (used for bounded AXML/DEX decoding). */
    fun readBytesCapped(path: String, maxBytes: Int): ByteArray {
        val cap = maxBytes.coerceIn(0, 64 * 1024 * 1024)
        val direct = File(path)
        val stream: InputStream = if (direct.isFile && direct.canRead()) {
            direct.inputStream()
        } else {
            SuFileInputStream.open(rootFile(path))
        }
        return stream.buffered().use { input ->
            val out = java.io.ByteArrayOutputStream(minOf(cap, 64 * 1024))
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total < cap) {
                val want = minOf(buf.size, cap - total)
                val n = input.read(buf, 0, want)
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toByteArray()
        }
    }

    /** File size in bytes via a single stat shell call. */
    fun fileSize(path: String): Long = runCatching {
        rootFile(path).length()
    }.getOrDefault(0L)

    /**
     * Size of a whole directory tree in bytes (MT Manager's "total size").
     *
     * `stat` on a directory only returns the inode size (typically 4096), which
     * is why large folders showed a tiny size in the properties dialog. `du -sb`
     * walks the tree in a single shell round-trip and reports apparent bytes.
     * A bounded recursive walk is kept as a fallback for toybox builds without
     * `-b`; symlinks are never followed so a link cycle cannot hang the dialog.
     */
    fun directorySize(path: String): Long {
        if (!isDirectory(path)) return fileSize(path)
        val du = runCatching { exec("du -sb -- ${path.shellQuote()} 2>/dev/null | head -n 1") }
            .getOrNull()
            ?.out?.firstOrNull()
            ?.trim()?.substringBefore('\t')?.toLongOrNull()
        if (du != null) return du

        var total = 0L
        var visited = 0
        val pending = ArrayDeque(listOf(path))
        val seen = HashSet<String>()
        while (pending.isNotEmpty() && visited < 200_000) {
            val dir = pending.removeLast()
            if (!seen.add(dir.trimEnd('/').ifEmpty { "/" })) continue
            for (entry in list(dir)) {
                visited++
                if (entry.isDirectory && entry.linkTarget == null) pending.add(entry.path)
                else if (!entry.isDirectory) total += entry.size.coerceAtLeast(0L)
            }
        }
        return total
    }

    /**
     * Stream the first [maxBytes] of a file as UTF-8 text. Used by the text editor for
     * huge files: reading them whole blows the heap (the reported crash) and a multi-MB
     * string cannot be rendered by a text field anyway. The read stops on a char boundary
     * so the tail never ends mid-surrogate.
     */
    fun readTextCapped(path: String, maxBytes: Int): String =
        SuFileInputStream.open(rootFile(path)).buffered().use { input ->
            val buffer = ByteArray(maxBytes)
            var read = 0
            while (read < maxBytes) {
                val n = input.read(buffer, read, maxBytes - read)
                if (n <= 0) break
                read += n
            }
            var text = String(buffer, 0, read, Charsets.UTF_8)
            // Trim an incomplete multi-byte sequence at the cut point (last byte(s) of a
            // truncated UTF-8 char decode as U+FFFD replacement chars).
            while (text.isNotEmpty() && text.last() == '�') {
                // Drop replacement chars at the very end (up to 3 per truncated char).
                text = text.dropLast(1)
                if (text.length < read / 3) break // safety net, never strip the whole file
            }
            text
        }

    fun writeText(path: String, text: String, charset: Charset = Charsets.UTF_8) {
        val file = File(path)
        file.parent?.let { rootFile(it).mkdirs() }
        SuFileOutputStream.open(rootFile(path)).bufferedWriter(charset).use { it.write(text) }
    }

    /** Open the fastest readable InputStream (direct File when permitted, else libsu root stream). */
    fun openFastStream(path: String): InputStream {
        val direct = File(path)
        return if (direct.isFile && direct.canRead()) {
            direct.inputStream()
        } else {
            SuFileInputStream.open(rootFile(path))
        }
    }

    /** Open a root-capable OutputStream preserving existing inode permissions/SELinux context. */
    fun openWriteStream(path: String): java.io.OutputStream {
        val file = File(path)
        file.parent?.let { rootFile(it).mkdirs() }
        return SuFileOutputStream.open(rootFile(path))
    }

    fun mkdir(path: String): Boolean = runCatching { rootFile(path).mkdirs() }.getOrDefault(false)

    fun createFile(path: String): Boolean = runCatching {
        exec("touch -- ${path.shellQuote()}").isSuccess
    }.getOrDefault(false)

    fun delete(path: String): Boolean {
        if (path == "/" || path.isBlank()) return false
        return exec("rm -rf -- ${path.shellQuote()}").isSuccess
    }

    fun rename(from: String, to: String): String? {
        if (from == to || from.isBlank() || to.isBlank()) return "Invalid path"
        val result = exec("mv -f -- ${from.shellQuote()} ${to.shellQuote()}")
        return if (result.isSuccess) null else result.err.joinToString("\n").ifBlank { "Rename failed" }
    }

    fun copy(from: String, to: String): String? {
        if (from == to) return "Source and destination are the same"
        val cmd = buildString {
            append("cp -a -- ${from.shellQuote()} ${to.shellQuote()}")
        }
        val result = exec(cmd)
        return if (result.isSuccess) null else result.err.joinToString("\n").ifBlank { "Copy failed" }
    }

    fun move(from: String, to: String): String? {
        if (from == to) return "Source and destination are the same"
        val result = exec("mv -f -- ${from.shellQuote()} ${to.shellQuote()}")
        return if (result.isSuccess) null else result.err.joinToString("\n").ifBlank { "Move failed" }
    }

    /**
     * Choose a free destination name for MT-style "rename" conflict handling.
     * `foo.apk` becomes `foo (1).apk`, then `foo (2).apk`, and so on. Existing
     * directories get the same treatment so a whole tree can be pasted safely.
     */
    fun uniqueDestination(target: String): String {
        if (!exists(target)) return target
        val name = target.substringAfterLast('/')
        val parent = parent(target)
        val dot = name.lastIndexOf('.')
        // Do not treat a leading dot (hidden file) as an extension separator.
        val extension = if (dot > 0) name.substring(dot) else ""
        val base = if (dot > 0) name.substring(0, dot) else name
        for (index in 1..9999) {
            val candidate = joinPath(parent, "$base ($index)$extension")
            if (!exists(candidate)) return candidate
        }
        return joinPath(parent, "$base (${System.currentTimeMillis()})$extension")
    }

    private fun suIoBridge(): ArchiveIoBridge = object : ArchiveIoBridge {
        override fun openRead(path: String): InputStream = SuFileInputStream.open(rootFile(path))
        override fun mkdirs(path: String) {
            rootFile(path).mkdirs()
        }
        override fun openWrite(path: String): OutputStream = SuFileOutputStream.open(rootFile(path))
        override fun deleteFile(path: String) {
            runCatching { rootFile(path).delete() }
        }
    }

    /**
     * Extract an archive into `<target>/<archive base name>`. MT Manager creates a folder
     * named after the archive instead of scattering its entries into the destination; the
     * same rule is applied here for every supported format. Entry names are sanitized:
     * absolute paths, '..' components and backslash separators are rejected/normalized so
     * an untrusted archive cannot write outside that folder.
     */
    fun extract(
        archivePath: String,
        target: String,
        cancelled: () -> Boolean = { false },
        cancelToken: NativeCancelToken? = null,
    ): ExtractResult {
        val kind = FileViewerRepository.archiveKind(archivePath)
        if (kind == FileViewerRepository.ArchiveKind.RAR) {
            throw UnsupportedOperationException("当前构建不支持 RAR 格式")
        }
        if (cancelled()) return ExtractResult(0, 0)
        val destination = extractionDestination(target, archivePath)
        val directIn = File(archivePath).let { it.isFile && it.canRead() }
        val destParent = File(target)
        val directFsOut = destParent.isDirectory && destParent.canWrite()
        var stagedLocal: File? = null
        val archiveLocalPath: String? = when {
            directIn -> archivePath
            kind == FileViewerRepository.ArchiveKind.SEVENZ -> {
                FileViewerRepository.copyToCache(
                    archivePath,
                    ksuApp.cacheDir,
                    "arc",
                    512L * 1024 * 1024,
                ).also { stagedLocal = it }.absolutePath
            }
            else -> null
        }
        val bridge = if (archiveLocalPath == null || !directFsOut) suIoBridge() else null
        return try {
            val res = NativeArchive.nativeExtract(
                archiveLocalPath = archiveLocalPath,
                archivePath = archivePath,
                targetDir = destination,
                directFsOut = directFsOut,
                ioBridge = bridge,
                cancelToken = cancelToken?.rawHandle() ?: 0L,
            )
            ExtractResult(res[0].toInt(), res[1].toInt())
        } finally {
            stagedLocal?.let { runCatching { it.delete() } }
        }
    }

    /** Destination directory used by [extract]: one folder per archive, named after it. */
    internal fun extractionDestination(target: String, archivePath: String): String =
        joinPath(target.trimEnd('/'), FileViewerRepository.archiveBaseName(archivePath))

    /**
     * Expand selected paths into archive entries. Symlinks and duplicate paths are skipped
     * so a selected directory tree cannot recurse into itself through a link.
     */
    internal fun collectCompressSources(
        sources: List<String>,
        isDirectory: (String) -> Boolean,
        isLink: (String) -> Boolean,
        listChildren: (String) -> List<FileEntry>,
        sizeOf: (String) -> Long,
        cancelled: () -> Boolean,
    ): Pair<List<CompressSource>, Int> {
        val entries = mutableListOf<CompressSource>()
        val visited = HashSet<String>()
        var skipped = 0

        fun visit(path: String, name: String, link: Boolean, size: Long) {
            if (cancelled()) return
            if (link || !visited.add(path.trimEnd('/').ifEmpty { "/" })) {
                skipped++
                return
            }
            val safe = sanitizeEntry(name) ?: run { skipped++; return }
            if (isDirectory(path)) {
                entries += CompressSource("$safe/", null, true, 0)
                for (child in listChildren(path).sortedBy { it.name.lowercase() }) {
                    if (cancelled()) break
                    visit(joinPath(path, child.name), "$safe/${child.name}", child.isLink, child.size)
                }
            } else {
                entries += CompressSource(safe, path, false, size.coerceAtLeast(0))
            }
        }

        for (source in sources) {
            if (cancelled()) break
            val name = source.trimEnd('/').trimEnd('\\').substringAfterLast('/').substringAfterLast('\\')
            if (name.isBlank()) {
                skipped++
                continue
            }
            visit(source, name, isLink(source), sizeOf(source))
        }
        return entries to skipped
    }

    /**
     * Compress [sources] into [archivePath]. The archive is named by the caller (the
     * context-menu dialog) and placed in the current pane's directory. A cancelled run
     * removes its partial output so the destination never contains a corrupt archive.
     */
    fun compress(
        sources: List<String>,
        archivePath: String,
        format: CompressFormat,
        cancelled: () -> Boolean = { false },
        cancelToken: NativeCancelToken? = null,
        onTotal: (Int) -> Unit = {},
        onProgress: (Int) -> Unit = {},
    ): CompressResult {
        if (isDirectory(archivePath)) {
            throw IOException("目标路径已存在同名文件夹")
        }
        val (entries, skipped) = collectCompressSources(
            sources = sources,
            isDirectory = { isDirectory(it) },
            isLink = { readLink(it) != null },
            listChildren = { list(it) },
            sizeOf = { runCatching { rootFile(it).length() }.getOrDefault(0L) },
            cancelled = cancelled,
        )
        if (cancelled()) return CompressResult(0, skipped, true)
        if (entries.isEmpty()) throw IOException("没有可压缩的常规文件或目录")
        val normalizedOut = normalizePath(archivePath)
        if (entries.any { !it.isDirectory && it.path != null && normalizePath(it.path) == normalizedOut }) {
            throw IOException("输出压缩包与待压缩文件重名")
        }
        onTotal(entries.count { !it.isDirectory })

        val directFsIn = entries.all { entry ->
            entry.isDirectory || entry.path == null || File(entry.path).let { f -> f.isFile && f.canRead() }
        }
        val outParent = File(parent(archivePath))
        val directFsOut = outParent.isDirectory && outParent.canWrite()
        val sevenZTemp: File? = if (format == CompressFormat.SEVEN_Z && !directFsOut) {
            File.createTempFile("yusu-compress", ".7z", ksuApp.cacheDir.apply { mkdirs() })
        } else {
            null
        }
        val bridge = if (!directFsIn || !directFsOut) suIoBridge() else null
        val formatCode = when (format) {
            CompressFormat.ZIP -> NativeArchive.FORMAT_ZIP
            CompressFormat.TAR -> NativeArchive.FORMAT_TAR
            CompressFormat.SEVEN_Z -> NativeArchive.FORMAT_SEVEN_Z
        }
        val sourceNames = Array(entries.size) { entries[it].name }
        val sourcePaths = Array(entries.size) { entries[it].path }
        val sourceIsDir = BooleanArray(entries.size) { entries[it].isDirectory }
        val sourceSizes = LongArray(entries.size) { entries[it].size }
        val progressCallback = object : IntProgressCallback {
            override fun onProgress(count: Int) {
                onProgress(count)
            }
        }
        return try {
            val res = NativeArchive.nativeCompress(
                sourceNames = sourceNames,
                sourcePaths = sourcePaths,
                sourceIsDir = sourceIsDir,
                sourceSizes = sourceSizes,
                outPath = archivePath,
                sevenZTempPath = sevenZTemp?.absolutePath,
                format = formatCode,
                directFsIn = directFsIn,
                directFsOut = directFsOut,
                ioBridge = bridge,
                cancelToken = cancelToken?.rawHandle() ?: 0L,
                progress = progressCallback,
            )
            CompressResult(res[0].toInt(), skipped, res[1] != 0L)
        } finally {
            sevenZTemp?.let { runCatching { it.delete() } }
        }
    }

    internal fun sanitizeEntry(raw: String): String? {
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith('/')) return null
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        return if (parts.isEmpty()) null else parts.joinToString("/")
    }

    data class StorageStats(val usedBytes: Long, val totalBytes: Long) {
        val availableBytes: Long get() = (totalBytes - usedBytes).coerceAtLeast(0L)
        val fraction: Float get() = if (totalBytes > 0L) (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    }

    /** Query filesystem capacity for [path] via StatFs, falling back to root `df -k` when restricted. */
    fun storageStats(path: String): StorageStats? {
        runCatching {
            val stat = android.os.StatFs(path)
            val total = stat.totalBytes
            val avail = stat.availableBytes
            if (total > 0L) {
                return StorageStats(usedBytes = (total - avail).coerceAtLeast(0L), totalBytes = total)
            }
        }
        val result = runCatching { exec("df -k ${path.shellQuote()} | tail -n 1") }.getOrNull() ?: return null
        val line = result.out.lastOrNull()?.trim().orEmpty()
        val parts = line.split(Regex("\\s+"))
        // Expected columns: Filesystem 1K-blocks Used Available Use% Mounted
        if (parts.size >= 4) {
            val totalKb = parts[1].toLongOrNull() ?: return null
            val usedKb = parts[2].toLongOrNull() ?: return null
            if (totalKb > 0L) {
                return StorageStats(usedBytes = usedKb * 1024L, totalBytes = totalKb * 1024L)
            }
        }
        return null
    }

    fun formatSize(size: Long): String = when {
        size <= 0 -> "0 B"
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0)
        size < 1024L * 1024 * 1024 -> "%.1f MB".format(size / (1024.0 * 1024))
        else -> "%.2f GB".format(size / (1024.0 * 1024 * 1024))
    }

    fun logFailure(what: String, error: Throwable) {
        Log.w(TAG, "$what failed", error)
    }
}
