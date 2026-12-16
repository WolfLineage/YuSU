package com.vorthas.yusu.ui.screen.filemanager

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vorthas.yusu.data.filemanager.ArchiveOperations
import com.vorthas.yusu.data.filemanager.BookmarkRepository
import com.vorthas.yusu.data.filemanager.CompressFormat
import com.vorthas.yusu.data.filemanager.FileEntry
import com.vorthas.yusu.data.filemanager.FileManagerRepository
import com.vorthas.yusu.data.filemanager.FileViewerRepository
import com.vorthas.yusu.data.filemanager.HomePathRepository
import com.vorthas.yusu.data.filemanager.NativeCancelToken
import com.vorthas.yusu.ksuApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Minimum time the operation overlay stays visible so the operation is unmistakable. */
private const val OPERATION_MIN_VISIBLE_MS = 700L

class FileManagerViewModel : ViewModel() {
    private val _state = MutableStateFlow(FileManagerUiState())
    val state: StateFlow<FileManagerUiState> = _state.asStateFlow()

    private val backStacks = listOf(ArrayDeque<String>(), ArrayDeque<String>())
    private val forwardStacks = listOf(ArrayDeque<String>(), ArrayDeque<String>())
    private val scrollPositions = listOf(
        object : LinkedHashMap<String, Pair<Int, Int>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Int, Int>>?): Boolean = size > 200
        },
        object : LinkedHashMap<String, Pair<Int, Int>>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Int, Int>>?): Boolean = size > 200
        },
    )
    // File to select once a pane's refresh finishes (navigate() clears selection).
    private val pendingFocus = arrayOfNulls<String>(2)
    private val bookmarks = BookmarkRepository(ksuApp)
    private val homePaths = HomePathRepository(ksuApp)

    /** Copy/move paused while the user chooses how to resolve name collisions. */
    private data class PendingTransfer(
        val paths: List<String>,
        val sourcePane: Int,
        val destPath: String,
        val destPane: Int,
        val move: Boolean,
        val clearClipboard: Boolean,
        val conflicts: List<String>,
        val decisions: MutableMap<String, ConflictPolicy> = mutableMapOf(),
    )

    private var pendingTransfer: PendingTransfer? = null

    init {
        // Default to the configured home directory for each pane independently.
        val initialLeft = homePaths.get(0) ?: FileManagerRepository.defaultLeft()
        val initialRight = homePaths.get(1) ?: FileManagerRepository.defaultRight()
        _state.value = _state.value.copy(
            panes = listOf(
                _state.value.panes[0].copy(path = initialLeft),
                _state.value.panes[1].copy(path = initialRight),
            )
        )
        refresh(0)
        refresh(1)
    }

    /** Set the given pane's home directory; only that pane's preference is touched. */
    fun setHome(pane: Int, path: String) {
        if (pane !in 0..1) return
        homePaths.set(pane, path)
        message("窗口 ${pane + 1} 首页已设为 $path")
    }

    /** MT-style bookmarks: toggle, list and navigate. */
    fun toggleBookmark(path: String) {
        bookmarks.toggle(path)
        _state.update { it.copy(bookmarks = bookmarks.all()) }
    }

    fun isBookmarked(path: String): Boolean = bookmarks.all().any { it.path == path }

    fun showBookmarks() = _state.update { it.copy(bookmarks = bookmarks.all(), bookmarksOpen = true) }

    fun hideBookmarks() = _state.update { it.copy(bookmarksOpen = false) }

    fun updateBookmark(path: String, note: String, group: String) {
        bookmarks.update(path, note, group)
        _state.update { it.copy(bookmarks = bookmarks.all()) }
    }

    fun moveBookmark(from: Int, to: Int) {
        bookmarks.move(from, to)
        _state.update { it.copy(bookmarks = bookmarks.all()) }
    }

    fun removeBookmark(path: String) {
        bookmarks.remove(path)
        _state.update { it.copy(bookmarks = bookmarks.all()) }
    }

    fun refresh(pane: Int, rebound: Boolean = false) = viewModelScope.launch(Dispatchers.IO) {
        val path = _state.value.panes.getOrNull(pane)?.path ?: return@launch
        // Surface feedback immediately: the pane title flips to "加载中" and the
        // progress bar under it appears while the listing runs. reboundToken is
        // per-pane and only advances for pull-to-refresh, so a gesture on one
        // pane can never be consumed by a refresh on the other.
        _state.update { state -> state.withPane(pane) {
            it.copy(
                loading = true,
                refreshTick = it.refreshTick + 1,
                reboundToken = if (rebound) it.reboundToken + 1 else it.reboundToken,
            )
        } }
        val entries = runCatching {
            val archive = FileViewerRepository.parseArchiveVirtual(path)
            if (archive != null) {
                if (rebound) archiveListingCache.remove(archive.first)
                listArchivePane(archive.first, archive.second)
            } else {
                FileManagerRepository.list(path)
            }
        }
            .onFailure { FileManagerRepository.logFailure("list $path", it) }
            .getOrDefault(emptyList())
        val paneSnapshot = _state.value.panes.getOrNull(pane)
        val sort = paneSnapshot?.sort ?: FileSortMode.NAME
        val ascending = paneSnapshot?.sortAscending ?: true
        val sorted = sortEntries(entries, sort, ascending)
        // No artificial hold: the UI owns the short reveal animation keyed by refreshTick.
        _state.update { state -> state.withPane(pane) { paneState ->
            if (paneState.path != path) return@withPane paneState
            val pathChanged = paneState.loadedPath != path
            val pending = synchronized(pendingFocus) { pendingFocus[pane] }
            if (pending != null && sorted.any { it.path == pending }) {
                synchronized(pendingFocus) { pendingFocus[pane] = null }
                val row = sorted.indexOfFirst { it.path == pending }
                val targetIndex = (if (path != "/") row + 1 else row).coerceAtLeast(0)
                paneState.copy(
                    entries = sorted, loading = false, loadedPath = path,
                    selected = setOf(pending), focusPath = pending,
                    focusTick = paneState.focusTick + 1,
                    scrollIndex = targetIndex,
                    scrollOffset = 0,
                    scrollRestoreTick = paneState.scrollRestoreTick + 1,
                )
            } else if (pathChanged) {
                val saved = synchronized(scrollPositions) { scrollPositions[pane][path] } ?: (0 to 0)
                val totalItems = sorted.size + if (path != "/") 1 else 0
                val maxItemIndex = (totalItems - 1).coerceAtLeast(0)
                val clampedIdx = saved.first.coerceIn(0, maxItemIndex)
                val clampedOff = if (clampedIdx == saved.first) saved.second.coerceAtLeast(0) else 0
                paneState.copy(
                    entries = sorted,
                    loading = false,
                    loadedPath = path,
                    scrollIndex = clampedIdx,
                    scrollOffset = clampedOff,
                    scrollRestoreTick = paneState.scrollRestoreTick + 1,
                )
            } else {
                paneState.copy(entries = sorted, loading = false, loadedPath = path)
            }
        } }
    }

    private fun sortEntries(
        entries: List<FileEntry>,
        mode: FileSortMode,
        ascending: Boolean,
    ): List<FileEntry> {
        val dirComparator = compareBy<FileEntry> { !it.isDirectory }
        val primary: Comparator<FileEntry> = when (mode) {
            FileSortMode.NAME -> compareBy { it.name.lowercase() }
            FileSortMode.SIZE -> compareBy<FileEntry> { it.size }.thenBy { it.name.lowercase() }
            FileSortMode.DATE -> compareBy<FileEntry> { it.lastModified }.thenBy { it.name.lowercase() }
            FileSortMode.TYPE -> compareBy<FileEntry> {
                val dot = it.name.lastIndexOf('.')
                if (dot > 0 && dot < it.name.lastIndex) it.name.substring(dot + 1).lowercase() else ""
            }.thenBy { it.name.lowercase() }
        }
        val ordered = if (ascending) primary else primary.reversed()
        return entries.sortedWith(dirComparator.then(ordered))
    }

    fun saveScrollPosition(pane: Int, path: String, index: Int, offset: Int) {
        if (pane !in 0..1 || path.isBlank()) return
        synchronized(scrollPositions) {
            scrollPositions[pane][path] = index.coerceAtLeast(0) to offset.coerceAtLeast(0)
        }
    }

    /** Pull-to-refresh: same listing work, but flags the pane for rebound + reveal. */
    fun pullRefresh(pane: Int) = refresh(pane, rebound = true)

    /**
     * Reveal a file opened from another app: navigate its parent pane to the
     * containing directory and select the file once the listing is ready.
     */
    fun reveal(pane: Int, filePath: String) {
        if (pane !in 0..1) return
        val parent = FileManagerRepository.parent(filePath)
        synchronized(pendingFocus) { pendingFocus[pane] = filePath }
        navigate(pane, parent)
    }

    /**
     * List immediate children of a directory inside an archive, returned as synthetic
     * FileEntry objects so the panes, selection, sorting and swipe gestures all keep working.
     */
    private fun listArchivePane(archive: String, dir: String): List<FileEntry> {
        val all = archiveListingCache[archive] ?: runCatching {
            FileViewerRepository.listArchive(archive, ksuApp.cacheDir, limit = 100_000).also { archiveListingCache[archive] = it }
        }.onFailure { err ->
            FileManagerRepository.logFailure("listArchive $archive", err)
            message(err.message ?: "无法读取归档")
        }.getOrDefault(emptyList())
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        val childrenNames = HashSet<String>()
        val children = all.mapNotNull { item ->
            val rest = item.name.removePrefix(prefix)
            if (!item.name.startsWith(prefix) || rest.isEmpty()) return@mapNotNull null
            val slash = rest.indexOf('/')
            val name: String
            val isDir: Boolean
            val size: Long
            val entryPath: String
            if (slash < 0) {
                name = rest
                isDir = item.directory
                size = item.size
                entryPath = FileViewerRepository.archiveVirtualPath(archive, item.name.trimEnd('/'))
            } else {
                name = rest.substring(0, slash)
                isDir = true
                size = -1L
                entryPath = FileViewerRepository.archiveVirtualPath(archive, prefix + name)
            }
            if (isDir && childrenNames.contains(name)) return@mapNotNull null
            childrenNames += name
            FileEntry(
                path = entryPath,
                name = name,
                isDirectory = isDir,
                size = size,
                lastModified = -1L,
                mode = if (isDir) "drwxr-xr-x" else "-rw-r--r--",
            )
        }
        return children
    }

    private val archiveListingCache = mutableMapOf<String, List<FileViewerRepository.ArchiveItem>>()

    fun navigate(pane: Int, path: String, fromHistory: Boolean = false) {
        if (path.isBlank()) return
        if (pane == 0) homePaths.setLastDir(path)
        val current = _state.value.panes.getOrNull(pane)?.path.orEmpty()
        if (!fromHistory && path != current) {
            backStacks[pane].addLast(current)
            if (backStacks[pane].size > 100) backStacks[pane].removeFirst()
            forwardStacks[pane].clear()
        }
        publishPath(pane, path)
        refresh(pane)
    }

    fun back(pane: Int) {
        val dest = backStacks[pane].removeLastOrNull() ?: return
        val current = _state.value.panes.getOrNull(pane)?.path.orEmpty()
        forwardStacks[pane].addLast(current)
        publishPath(pane, dest)
        refresh(pane)
    }

    fun forward(pane: Int) {
        val dest = forwardStacks[pane].removeLastOrNull() ?: return
        val current = _state.value.panes.getOrNull(pane)?.path.orEmpty()
        backStacks[pane].addLast(current)
        publishPath(pane, dest)
        refresh(pane)
    }

    private fun publishPath(pane: Int, path: String) {
        _state.update { state ->
            state.withPane(pane) { it.copy(path = path, selected = emptySet(), loading = true) }
                .copy(
                    canBack = backStacks.mapIndexed { i, stack -> if (i == pane) stack.isNotEmpty() else state.canBack[i] },
                    canForward = forwardStacks.mapIndexed { i, stack -> if (i == pane) stack.isNotEmpty() else state.canForward[i] },
                )
        }
    }

    fun swap() = _state.update { state ->
        val b0 = backStacks[0].toList()
        val b1 = backStacks[1].toList()
        backStacks[0].clear(); backStacks[0].addAll(b1)
        backStacks[1].clear(); backStacks[1].addAll(b0)
        val f0 = forwardStacks[0].toList()
        val f1 = forwardStacks[1].toList()
        forwardStacks[0].clear(); forwardStacks[0].addAll(f1)
        forwardStacks[1].clear(); forwardStacks[1].addAll(f0)
        val (s0, s1) = synchronized(scrollPositions) {
            val copy0 = LinkedHashMap(scrollPositions[0])
            val copy1 = LinkedHashMap(scrollPositions[1])
            scrollPositions[0].clear(); scrollPositions[0].putAll(copy1)
            scrollPositions[1].clear(); scrollPositions[1].putAll(copy0)
            (scrollPositions[0][state.panes[1].path] ?: (0 to 0)) to
                (scrollPositions[1][state.panes[0].path] ?: (0 to 0))
        }
        state.copy(
            panes = listOf(
                state.panes[1].copy(
                    scrollIndex = s0.first,
                    scrollOffset = s0.second,
                    scrollRestoreTick = state.panes[1].scrollRestoreTick + 1,
                ),
                state.panes[0].copy(
                    scrollIndex = s1.first,
                    scrollOffset = s1.second,
                    scrollRestoreTick = state.panes[0].scrollRestoreTick + 1,
                ),
            ),
            activePane = 1 - state.activePane,
            canBack = listOf(state.canBack[1], state.canBack[0]),
            canForward = listOf(state.canForward[1], state.canForward[0]),
        )
    }

    fun up(pane: Int) {
        val path = _state.value.panes.getOrNull(pane)?.path ?: return
        val virtual = FileViewerRepository.parseArchiveVirtual(path)
        if (virtual != null) {
            val (archive, dir) = virtual
            if (dir.isEmpty()) {
                // Leaving the archive: land on the archive file's real parent directory.
                archiveListingCache.remove(archive)
                navigate(pane, FileManagerRepository.parent(archive))
            } else {
                val parent = dir.substringBeforeLast('/', "")
                navigate(pane, FileViewerRepository.archiveVirtualPath(archive, parent))
            }
            return
        }
        navigate(pane, FileManagerRepository.parent(path))
    }

    fun active(pane: Int) = _state.update { it.copy(activePane = pane) }

    fun toggle(pane: Int, path: String) = _state.update { state ->
        state.withPane(pane) { paneState ->
            val selected = if (path in paneState.selected) paneState.selected - path else paneState.selected + path
            paneState.copy(selected = selected)
        }
    }

    fun selectOnly(pane: Int, path: String) = _state.update { state ->
        state.withPane(pane) { it.copy(selected = setOf(path)) }
    }

    fun selectRange(pane: Int, from: Int, to: Int) = _state.update { state ->
        state.withPane(pane) { paneState ->
            if (paneState.entries.isEmpty()) return@withPane paneState
            val start = minOf(from, to).coerceIn(0, paneState.entries.lastIndex)
            val end = maxOf(from, to).coerceIn(0, paneState.entries.lastIndex)
            paneState.copy(selected = paneState.entries.subList(start, end + 1).map { it.path }.toSet())
        }
    }

    fun clearSelection(pane: Int) = _state.update { state -> state.withPane(pane) { it.copy(selected = emptySet()) } }

    fun selectAll() = _state.update { state ->
        state.withPane(state.activePane) { pane ->
            pane.copy(selected = pane.entries.map { it.path }.toSet())
        }
    }

    fun invertSelection() = _state.update { state ->
        state.withPane(state.activePane) { pane ->
            pane.copy(selected = pane.entries.map { it.path }.toSet() - pane.selected)
        }
    }

    fun setSort(mode: FileSortMode) {
        val pane = _state.value.activePane
        _state.update { state ->
            state.withPane(pane) { current ->
                val ascending = if (current.sort == mode) {
                    !current.sortAscending
                } else {
                    mode == FileSortMode.NAME || mode == FileSortMode.TYPE
                }
                current.copy(
                    sort = mode,
                    sortAscending = ascending,
                    entries = sortEntries(current.entries, mode, ascending),
                )
            }
        }
    }

    fun cycleSort() {
        val pane = _state.value.activePane
        val current = _state.value.panes.getOrNull(pane)?.sort ?: FileSortMode.NAME
        val next = when (current) {
            FileSortMode.NAME -> FileSortMode.SIZE
            FileSortMode.SIZE -> FileSortMode.DATE
            FileSortMode.DATE -> FileSortMode.TYPE
            FileSortMode.TYPE -> FileSortMode.NAME
        }
        setSort(next)
    }

    fun copy() = stageClipboard(move = false)

    fun move() = stageClipboard(move = true)

    private fun stageClipboard(move: Boolean) = _state.update { state ->
        val pane = state.activePane
        val paths = state.panes.getOrNull(pane)?.selected.orEmpty().toList()
        if (paths.isEmpty()) {
            state.copy(message = "No file selected")
        } else {
            state.copy(clipboard = FileClipboard(paths, move, pane))
        }
    }

    fun paste() = viewModelScope.launch(Dispatchers.IO) {
        val state = _state.value
        val clipboard = state.clipboard ?: return@launch
        val destPane = state.activePane
        val targetDir = state.panes.getOrNull(destPane)?.path ?: return@launch
        val firstSource = clipboard.paths.firstOrNull() ?: return@launch
        if (FileViewerRepository.parseArchiveVirtual(firstSource) == null &&
            FileViewerRepository.parseArchiveVirtual(targetDir) == null &&
            FileManagerRepository.parent(firstSource).trimEnd('/') == targetDir.trimEnd('/')
        ) {
            message("Already in source directory")
            return@launch
        }
        executeTransfer(
            paths = clipboard.paths,
            sourcePane = clipboard.sourcePane,
            destPath = targetDir,
            destPane = destPane,
            move = clipboard.move,
            clearClipboard = true,
        )
    }

    fun delete() = viewModelScope.launch(Dispatchers.IO) {
        val state = _state.value
        val pane = state.activePane
        val paths = state.panes.getOrNull(pane)?.selected.orEmpty().toList()
        if (paths.isEmpty()) {
            message("No file selected")
            return@launch
        }
        val virtualPairs = paths.mapNotNull { FileViewerRepository.parseArchiveVirtual(it) }
        if (virtualPairs.isNotEmpty()) {
            val archive = virtualPairs.first().first
            val innerPaths = virtualPairs.map { it.second }.filter { it.isNotEmpty() }
            val result = runCatching {
                ArchiveOperations.deleteArchiveEntries(archive, innerPaths, ksuApp.cacheDir)
            }
            archiveListingCache.remove(archive)
            result.onSuccess { removed ->
                message(if (removed > 0) "已从归档删除 $removed 个条目" else "未删除任何条目")
            }.onFailure { err ->
                FileManagerRepository.logFailure("deleteArchiveEntries $archive", err)
                message(err.message ?: "删除失败")
            }
            clearSelection(pane)
            refresh(pane)
            refresh(1 - pane)
            return@launch
        }
        val failed = paths.count { !FileManagerRepository.delete(it) }
        message(if (failed == 0) "Deleted" else "$failed deletion(s) failed")
        clearSelection(pane)
        refresh(pane)
    }

    /** MT-style direct transfer from the focused pane to the other pane (normal & archive). */
    fun transfer(move: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        val state = _state.value
        val pane = state.activePane
        val destPane = 1 - pane
        val dest = state.panes.getOrNull(destPane)?.path ?: return@launch
        val paths = state.panes.getOrNull(pane)?.selected.orEmpty().toList()
        if (paths.isEmpty()) {
            message("No file selected")
            return@launch
        }
        executeTransfer(
            paths = paths,
            sourcePane = pane,
            destPath = dest,
            destPane = destPane,
            move = move,
            clearClipboard = false,
        )
    }

    private suspend fun executeTransfer(
        paths: List<String>,
        sourcePane: Int,
        destPath: String,
        destPane: Int,
        move: Boolean,
        clearClipboard: Boolean,
    ) {
        val virtualSources = paths.mapNotNull { FileViewerRepository.parseArchiveVirtual(it) }
        val destVirtual = FileViewerRepository.parseArchiveVirtual(destPath)

        // Case 1: Archive -> Normal directory (MT2 direct extract/copy or move out of archive)
        if (virtualSources.isNotEmpty() && destVirtual == null) {
            val archive = virtualSources.first().first
            val innerPaths = virtualSources.map { it.second }.filter { it.isNotEmpty() }
            if (innerPaths.isEmpty()) {
                message("No file selected")
                return
            }
            if (move && !ArchiveOperations.isWritableArchive(archive)) {
                message("暂不支持从只读归档格式移动（请使用复制/解压）")
                return
            }
            operationCancelled.set(false)
            val startedAt = System.currentTimeMillis()
            val verb = if (move) "移动" else "复制/解压"
            _state.update {
                it.copy(
                    operation = FileOperation(
                        label = "正在${verb} ${innerPaths.size} 项…",
                        current = 0,
                        total = 0,
                        kind = FileOperationKind.EXTRACT,
                    )
                )
            }
            var errorText: String? = null
            val outcome = runCatching {
                ArchiveOperations.transferFromArchive(
                    archivePath = archive,
                    selectedInnerPaths = innerPaths,
                    targetDir = destPath,
                    move = move,
                    cacheDir = ksuApp.cacheDir,
                    cancelled = { operationCancelled.get() },
                    onProgress = { done ->
                        _state.update { s ->
                            s.operation?.copy(label = "正在${verb}（已完成 $done 个文件）…")
                                ?.let { op -> s.copy(operation = op) } ?: s
                        }
                    },
                )
            }.onFailure { err ->
                FileManagerRepository.logFailure("transferFromArchive $archive", err)
                errorText = err.message
            }.getOrNull()

            if (move) archiveListingCache.remove(archive)
            if (!operationCancelled.get()) {
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed < OPERATION_MIN_VISIBLE_MS) delay(OPERATION_MIN_VISIBLE_MS - elapsed)
                _state.update { it.copy(operation = null) }
                val msg = when {
                    outcome == null -> errorText?.takeIf { it.isNotBlank() } ?: "${verb}失败"
                    outcome.cancelled -> "操作已取消"
                    outcome.files == 0 && outcome.directories == 0 -> "未找到可${verb}的条目"
                    else -> "已${verb} ${outcome.files} 个文件 → $destPath"
                }
                message(msg)
            }
            clearSelection(sourcePane)
            if (clearClipboard) _state.update { it.copy(clipboard = null) }
            refresh(sourcePane)
            if (destPane != sourcePane) refresh(destPane)
            return
        }

        // Case 2: Normal directory -> Writable archive (MT2 reverse copy/move into ZIP subpath)
        if (virtualSources.isEmpty() && destVirtual != null) {
            val (destArchive, destSubdir) = destVirtual
            if (!ArchiveOperations.isWritableArchive(destArchive)) {
                message("仅支持向 ZIP 类归档写入文件")
                return
            }
            operationCancelled.set(false)
            val startedAt = System.currentTimeMillis()
            val verb = if (move) "移动" else "复制"
            _state.update {
                it.copy(
                    operation = FileOperation(
                        label = "正在${verb} ${paths.size} 项到归档…",
                        current = 0,
                        total = 0,
                        kind = FileOperationKind.COMPRESS,
                    )
                )
            }
            var errorText: String? = null
            val outcome = runCatching {
                ArchiveOperations.transferIntoArchive(
                    sourcePaths = paths,
                    destArchivePath = destArchive,
                    destSubdir = destSubdir,
                    move = move,
                    cacheDir = ksuApp.cacheDir,
                    cancelled = { operationCancelled.get() },
                    onProgress = { done ->
                        _state.update { s ->
                            s.operation?.copy(label = "正在写入归档（已完成 $done 个文件）…")
                                ?.let { op -> s.copy(operation = op) } ?: s
                        }
                    },
                )
            }.onFailure { err ->
                FileManagerRepository.logFailure("transferIntoArchive $destArchive", err)
                errorText = err.message
            }.getOrNull()

            archiveListingCache.remove(destArchive)
            if (!operationCancelled.get()) {
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed < OPERATION_MIN_VISIBLE_MS) delay(OPERATION_MIN_VISIBLE_MS - elapsed)
                _state.update { it.copy(operation = null) }
                val destDisplay = ArchiveOperations.formatDisplayPath(destPath)
                val msg = when {
                    outcome == null -> errorText?.takeIf { it.isNotBlank() } ?: "${verb}到归档失败"
                    outcome.cancelled -> "操作已取消"
                    outcome.files == 0 && outcome.directories == 0 -> "没有可写入的常规文件或目录"
                    else -> "已${verb} ${outcome.files} 个文件 → $destDisplay"
                }
                message(msg)
            }
            clearSelection(sourcePane)
            if (clearClipboard) _state.update { it.copy(clipboard = null) }
            refresh(sourcePane)
            if (destPane != sourcePane) refresh(destPane)
            return
        }

        // Case 3: Archive -> Archive (stage through temp dir into writable destination ZIP)
        if (virtualSources.isNotEmpty() && destVirtual != null) {
            val srcArchive = virtualSources.first().first
            val innerPaths = virtualSources.map { it.second }.filter { it.isNotEmpty() }
            val (destArchive, destSubdir) = destVirtual
            if (srcArchive == destArchive) {
                message("不能在同一归档内直接传输")
                return
            }
            if (!ArchiveOperations.isWritableArchive(destArchive)) {
                message("仅支持向 ZIP 类归档写入文件")
                return
            }
            if (move && !ArchiveOperations.isWritableArchive(srcArchive)) {
                message("暂不支持从只读归档格式移动（请使用复制/解压）")
                return
            }
            operationCancelled.set(false)
            val startedAt = System.currentTimeMillis()
            val verb = if (move) "移动" else "复制"
            _state.update {
                it.copy(
                    operation = FileOperation(
                        label = "正在跨归档${verb} ${innerPaths.size} 项…",
                        current = 0,
                        total = 0,
                        kind = FileOperationKind.COMPRESS,
                    )
                )
            }
            val stageDir = File(ksuApp.cacheDir, "fm-arc-xarc/${UUID.randomUUID()}").apply { mkdirs() }
            var errorText: String? = null
            val outcome = try {
                runCatching {
                    val extracted = ArchiveOperations.transferFromArchive(
                        archivePath = srcArchive,
                        selectedInnerPaths = innerPaths,
                        targetDir = stageDir.absolutePath,
                        move = false,
                        cacheDir = ksuApp.cacheDir,
                        cancelled = { operationCancelled.get() },
                    )
                    if (extracted.cancelled || operationCancelled.get()) {
                        extracted
                    } else {
                        val stagedChildren = stageDir.listFiles()?.map { it.absolutePath }.orEmpty()
                        val added = ArchiveOperations.transferIntoArchive(
                            sourcePaths = stagedChildren,
                            destArchivePath = destArchive,
                            destSubdir = destSubdir,
                            move = false,
                            cacheDir = ksuApp.cacheDir,
                            cancelled = { operationCancelled.get() },
                        )
                        if (move && !added.cancelled && !operationCancelled.get() &&
                            (added.files > 0 || added.directories > 0)
                        ) {
                            ArchiveOperations.deleteArchiveEntries(
                                srcArchive, innerPaths, ksuApp.cacheDir, cancelled = { operationCancelled.get() }
                            )
                        }
                        added
                    }
                }.onFailure { err ->
                    FileManagerRepository.logFailure("transferArchiveToArchive $srcArchive -> $destArchive", err)
                    errorText = err.message
                }.getOrNull()
            } finally {
                runCatching { stageDir.deleteRecursively() }
            }
            archiveListingCache.remove(destArchive)
            if (move) archiveListingCache.remove(srcArchive)
            if (!operationCancelled.get()) {
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed < OPERATION_MIN_VISIBLE_MS) delay(OPERATION_MIN_VISIBLE_MS - elapsed)
                _state.update { it.copy(operation = null) }
                val destDisplay = ArchiveOperations.formatDisplayPath(destPath)
                val msg = when {
                    outcome == null -> errorText?.takeIf { it.isNotBlank() } ?: "${verb}失败"
                    outcome.cancelled -> "操作已取消"
                    else -> "已${verb} ${outcome.files} 个文件 → $destDisplay"
                }
                message(msg)
            }
            clearSelection(sourcePane)
            if (clearClipboard) _state.update { it.copy(clipboard = null) }
            refresh(sourcePane)
            if (destPane != sourcePane) refresh(destPane)
            return
        }

        // Case 4: Normal directory -> Normal directory. MT Manager asks before
        // overwriting instead of silently replacing an existing file/folder.
        val conflicts = paths.filter { path ->
            FileManagerRepository.exists(FileManagerRepository.joinPath(destPath, path.substringAfterLast('/')))
        }
        if (conflicts.isNotEmpty()) {
            pendingTransfer = PendingTransfer(
                paths, sourcePane, destPath, destPane, move, clearClipboard, conflicts
            )
            showNextConflict()
            return
        }
        finishNormalTransfer(paths, sourcePane, destPath, destPane, move, clearClipboard, emptyMap())
    }

    private fun showNextConflict() {
        val pending = pendingTransfer ?: return
        val next = pending.conflicts.firstOrNull { !pending.decisions.containsKey(it) }
        _state.update {
            it.copy(
                pendingConflict = next?.substringAfterLast('/'),
                conflictRemaining = pending.conflicts.size - pending.decisions.size,
            )
        }
    }

    /** Resolve one (or, with [applyToAll], every remaining) name collision. */
    fun resolveConflict(policy: ConflictPolicy, applyToAll: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        val pending = pendingTransfer ?: return@launch
        val current = pending.conflicts.firstOrNull { !pending.decisions.containsKey(it) } ?: return@launch
        pending.decisions[current] = policy
        if (applyToAll) pending.conflicts.forEach { pending.decisions.putIfAbsent(it, policy) }
        if (pending.decisions.size < pending.conflicts.size) {
            showNextConflict()
            return@launch
        }
        pendingTransfer = null
        _state.update { it.copy(pendingConflict = null, conflictRemaining = 0) }
        finishNormalTransfer(
            pending.paths, pending.sourcePane, pending.destPath, pending.destPane,
            pending.move, pending.clearClipboard, pending.decisions,
        )
    }

    fun cancelConflict() {
        pendingTransfer = null
        _state.update { it.copy(pendingConflict = null, conflictRemaining = 0) }
        message("已取消操作")
    }

    private fun finishNormalTransfer(
        paths: List<String>,
        sourcePane: Int,
        destPath: String,
        destPane: Int,
        move: Boolean,
        clearClipboard: Boolean,
        decisions: Map<String, ConflictPolicy>,
    ) {
        var skipped = 0
        val errors = paths.mapNotNull { path ->
            if (decisions[path] == ConflictPolicy.SKIP) {
                skipped++
                return@mapNotNull null
            }
            val target = FileManagerRepository.joinPath(destPath, path.substringAfterLast('/'))
            val finalTarget = if (decisions[path] == ConflictPolicy.RENAME) {
                FileManagerRepository.uniqueDestination(target)
            } else target
            runCatching {
                if (move) FileManagerRepository.move(path, finalTarget)
                else FileManagerRepository.copy(path, finalTarget)
            }.getOrElse { it.message }
        }
        val verb = if (move) "移动" else "复制"
        val suffix = if (skipped > 0) "（跳过 $skipped 项）" else ""
        message(
            if (errors.isEmpty()) "已$verb ${paths.size - skipped} 项 → $destPath$suffix"
            else errors.first()
        )
        clearSelection(sourcePane)
        if (clearClipboard) _state.update { it.copy(clipboard = null) }
        refresh(sourcePane)
        if (destPane != sourcePane) refresh(destPane)
    }

    fun chmod(mode: String, recursive: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        val state = _state.value
        val pane = state.activePane
        val paths = state.panes.getOrNull(pane)?.selected.orEmpty().toList()
        if (paths.isEmpty()) {
            message("No file selected")
            return@launch
        }
        val errors = paths.mapNotNull { FileManagerRepository.chmod(it, mode, recursive) }
        message(if (errors.isEmpty()) "Permissions updated" else errors.first())
        refresh(pane)
    }

    /** Apply a mode to one explicit path from the properties dialog, independent of selection/focus. */
    fun chmodPath(path: String, mode: String, recursive: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        val pane = _state.value.panes.indexOfFirst { path in it.selected || it.entries.any { e -> e.path == path } }
            .let { if (it >= 0) it else _state.value.activePane }
        val error = FileManagerRepository.chmod(path, mode, recursive)
        message(if (error == null) "权限已更新" else error)
        refresh(pane)
    }

    /** Set by the dialog's Cancel button; checked between archive entries. */
    private val operationCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val activeCancelToken = java.util.concurrent.atomic.AtomicReference<NativeCancelToken?>(null)

    /** Request cooperative cancellation; the current entry is rolled back by the repository. */
    fun cancelOperation() {
        operationCancelled.set(true)
        activeCancelToken.get()?.cancel()
        val compressing = _state.value.operation?.kind == FileOperationKind.COMPRESS
        _state.update { it.copy(operation = null) }
        message(
            ksuApp.getString(
                if (compressing) com.vorthas.yusu.R.string.fm_compress_cancelled
                else com.vorthas.yusu.R.string.fm_extract_cancelled
            )
        )
    }

    /**
     * Compress the selected paths into a new archive in the active pane. The dialog
     * supplies the base name and format; the archive is always created in the pane the
     * user is looking at so it appears immediately after the refresh.
     */
    fun compress(sources: List<String>, name: String, format: CompressFormat) =
        viewModelScope.launch(Dispatchers.IO) {
            operationCancelled.set(false)
            val pane = _state.value.activePane
            val dir = _state.value.panes.getOrNull(pane)?.path ?: return@launch
            if (FileViewerRepository.parseArchiveVirtual(dir) != null ||
                sources.any { FileViewerRepository.parseArchiveVirtual(it) != null }
            ) {
                message(ksuApp.getString(com.vorthas.yusu.R.string.fm_compress_failed, "不支持在压缩包内部直接压缩"))
                return@launch
            }
            val base = name.trim().trimEnd('/')
            if (base.isBlank() || base == "." || base == ".." || base.contains('/') || base.contains('\\')) {
                message(ksuApp.getString(com.vorthas.yusu.R.string.fm_compress_invalid_name))
                return@launch
            }
            val withExtension = if (base.lowercase().endsWith(format.extension.lowercase())) {
                base
            } else {
                base + format.extension
            }
            val archivePath = FileManagerRepository.joinPath(dir, withExtension)

            val startedAt = System.currentTimeMillis()
            _state.update {
                it.copy(operation = FileOperation(
                    label = ksuApp.getString(com.vorthas.yusu.R.string.fm_compressing, sources.size),
                    current = 0, total = sources.size,
                    kind = FileOperationKind.COMPRESS,
                ))
            }
            var failure: String? = null
            val result = runCatching {
                NativeCancelToken().use { token ->
                    activeCancelToken.set(token)
                    if (operationCancelled.get()) token.cancel()
                    try {
                        FileManagerRepository.compress(
                            sources = sources,
                            archivePath = archivePath,
                            format = format,
                            cancelled = { operationCancelled.get() },
                            cancelToken = token,
                            onTotal = { totalFiles ->
                                _state.update { state ->
                                    state.operation?.copy(total = totalFiles.coerceAtLeast(1))
                                        ?.let { state.copy(operation = it) } ?: state
                                }
                            },
                            onProgress = { done ->
                                _state.update { state ->
                                    state.operation?.copy(current = done)?.let { state.copy(operation = it) } ?: state
                                }
                            },
                        )
                    } finally {
                        activeCancelToken.compareAndSet(token, null)
                    }
                }
            }.onFailure {
                FileManagerRepository.logFailure("compress $archivePath", it)
                failure = it.message
            }.getOrNull()

            if (!operationCancelled.get()) {
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed < OPERATION_MIN_VISIBLE_MS) delay(OPERATION_MIN_VISIBLE_MS - elapsed)
                _state.update { it.copy(operation = null) }
                message(
                    when {
                        result == null -> ksuApp.getString(
                            com.vorthas.yusu.R.string.fm_compress_failed,
                            failure?.takeIf { it.isNotBlank() } ?: "未知错误",
                        )
                        result.cancelled -> ksuApp.getString(com.vorthas.yusu.R.string.fm_compress_cancelled)
                        else -> ksuApp.getString(
                            com.vorthas.yusu.R.string.fm_compress_complete,
                            result.files, withExtension,
                        )
                    }
                )
                clearSelection(pane)
                refresh(pane)
            }
        }

    /** Extract selected archives (or selected entries inside an archive) into the opposite pane. */
    fun extract() {
        val state = _state.value
        val pane = state.activePane
        val target = 1 - pane
        val selected = state.panes.getOrNull(pane)?.selected.orEmpty().toList()
        if (selected.any { FileViewerRepository.parseArchiveVirtual(it) != null }) {
            val dest = state.panes.getOrNull(target)?.path ?: return
            viewModelScope.launch(Dispatchers.IO) {
                executeTransfer(
                    paths = selected,
                    sourcePane = pane,
                    destPath = dest,
                    destPane = target,
                    move = false,
                    clearClipboard = false,
                )
            }
            return
        }
        val rawDest = state.panes.getOrNull(target)?.path ?: state.panes.getOrNull(pane)?.path ?: return
        val dir = FileViewerRepository.parseArchiveVirtual(rawDest)?.let { FileManagerRepository.parent(it.first) } ?: rawDest
        extractInto(dir, refreshPanes = listOf(pane, target))
    }

    /**
     * Extract selected archives (or selected entries inside an archive) into the pane where
     * they were selected. When browsing inside an archive, land in that archive file's parent
     * directory instead of trying to write into the virtual path.
     */
    fun extractHere() {
        val state = _state.value
        val pane = state.activePane
        val rawDir = state.panes.getOrNull(pane)?.path ?: return
        val virtual = FileViewerRepository.parseArchiveVirtual(rawDir)
        val dir = virtual?.let { FileManagerRepository.parent(it.first) } ?: rawDir
        val selected = state.panes.getOrNull(pane)?.selected.orEmpty().toList()
        if (selected.any { FileViewerRepository.parseArchiveVirtual(it) != null }) {
            viewModelScope.launch(Dispatchers.IO) {
                executeTransfer(
                    paths = selected,
                    sourcePane = pane,
                    destPath = dir,
                    destPane = pane,
                    move = false,
                    clearClipboard = false,
                )
            }
            return
        }
        extractInto(dir, refreshPanes = listOf(pane))
    }

    private fun extractInto(dir: String, refreshPanes: List<Int>) = viewModelScope.launch(Dispatchers.IO) {
        operationCancelled.set(false)
        val state = _state.value
        val pane = state.activePane
        val archives = state.panes.getOrNull(pane)?.selected.orEmpty()
            .filter { FileViewerRepository.parseArchiveVirtual(it) == null && FileViewerRepository.archiveKind(it) != null }
            .toList()
        if (archives.isEmpty()) {
            message(ksuApp.getString(com.vorthas.yusu.R.string.fm_extract_no_selection))
            return@launch
        }

        // Visible progress from the first frame: the operation overlay stays up for at
        // least OPERATION_MIN_VISIBLE_MS so even a tiny archive gives unambiguous feedback.
        val startedAt = System.currentTimeMillis()
        _state.update {
            it.copy(operation = FileOperation(
                label = ksuApp.getString(com.vorthas.yusu.R.string.fm_extracting, archives.size),
                current = 0, total = archives.size,
                kind = FileOperationKind.EXTRACT,
            ))
        }
        var files = 0
        var failed = 0
        var firstError: String? = null
        NativeCancelToken().use { token ->
            activeCancelToken.set(token)
            if (operationCancelled.get()) token.cancel()
            try {
                for (index in archives.indices) {
                    val archive = archives[index]
                    _state.update {
                        it.copy(operation = FileOperation(
                            label = ksuApp.getString(
                                com.vorthas.yusu.R.string.fm_extracting_item,
                                index + 1, archives.size, archive.substringAfterLast('/'),
                            ),
                            current = index + 1, total = archives.size,
                            kind = FileOperationKind.EXTRACT,
                        ))
                    }
                    val result = runCatching {
                        FileManagerRepository.extract(
                            archivePath = archive,
                            target = dir,
                            cancelled = { operationCancelled.get() },
                            cancelToken = token,
                        )
                    }
                        .onFailure {
                            FileManagerRepository.logFailure("extract $archive", it)
                            if (firstError == null) firstError = it.message
                        }
                        .getOrNull()
                    if (result == null) failed++ else files += result.files
                    if (operationCancelled.get()) break
                }
            } finally {
                activeCancelToken.compareAndSet(token, null)
            }
        }
        if (operationCancelled.get()) {
            if (files > 0) refreshPanes.distinct().forEach(::refresh)
            return@launch
        }
        val elapsed = System.currentTimeMillis() - startedAt
        if (elapsed < OPERATION_MIN_VISIBLE_MS) delay(OPERATION_MIN_VISIBLE_MS - elapsed)
        _state.update { it.copy(operation = null) }

        val summary = ksuApp.getString(
            com.vorthas.yusu.R.string.fm_extract_complete, files, dir,
        ) + if (failed > 0) {
            val detail = firstError?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            " " + ksuApp.getString(com.vorthas.yusu.R.string.fm_extract_failed_count, failed) + detail
        } else ""
        message(summary)
        clearSelection(pane)
        // Refresh every pane that can see the new folders. Without this the listing
        // stays stale and users think the extraction did nothing.
        refreshPanes.distinct().forEach(::refresh)
    }

    fun newFolder(pane: Int, name: String) = viewModelScope.launch(Dispatchers.IO) {
        if (name.isBlank() || name.contains('/')) {
            message("Invalid folder name")
            return@launch
        }
        val dir = _state.value.panes.getOrNull(pane)?.path ?: return@launch
        val path = dir.trimEnd('/') + "/" + name
        message(if (FileManagerRepository.mkdir(path)) "Created" else "Failed to create folder")
        refresh(pane)
    }

    fun newFile(pane: Int, name: String) = viewModelScope.launch(Dispatchers.IO) {
        if (name.isBlank() || name.contains('/')) {
            message("Invalid file name")
            return@launch
        }
        val dir = _state.value.panes.getOrNull(pane)?.path ?: return@launch
        val path = dir.trimEnd('/') + "/" + name
        message(if (FileManagerRepository.createFile(path)) "Created" else "Failed to create file")
        refresh(pane)
    }

    fun rename(from: String, newName: String) = viewModelScope.launch(Dispatchers.IO) {
        if (newName.isBlank() || newName.contains('/')) {
            message("Invalid name")
            return@launch
        }
        val target = FileManagerRepository.parent(from).trimEnd('/') + "/" + newName
        val error = FileManagerRepository.rename(from, target)
        message(error ?: "Renamed")
        val pane = _state.value.activePane
        clearSelection(pane)
        refresh(pane)
    }

    /** Root package-manager install of an APK; result is surfaced via [message]. */
    fun installApk(
        path: String,
        allowDowngrade: Boolean = false,
        forceStop: Boolean = false,
    ): kotlinx.coroutines.Job = viewModelScope.launch(Dispatchers.IO) {
        withContext(Dispatchers.Main) {
            _state.update { it.copy(busy = true) }
            message(ksuApp.getString(com.vorthas.yusu.R.string.installing_apk))
        }
        val outcome = FileManagerRepository.installApk(path, allowDowngrade, forceStop)
        var retry: (() -> Unit)? = null
        val msg: String = when (outcome) {
            is FileManagerRepository.InstallResult.Success ->
                ksuApp.getString(com.vorthas.yusu.R.string.install_success)

            is FileManagerRepository.InstallResult.Downgrade ->
                if (!allowDowngrade) {
                    // Auto-retry with -d once: the user explicitly tapped install.
                    retry = { installApk(path, allowDowngrade = true, forceStop = forceStop) }
                    ksuApp.getString(com.vorthas.yusu.R.string.installing_apk)
                } else "降级安装失败：${outcome.detail}"

            is FileManagerRepository.InstallResult.AppRunning ->
                if (!forceStop) {
                    retry = { installApk(path, allowDowngrade = allowDowngrade, forceStop = true) }
                    ksuApp.getString(com.vorthas.yusu.R.string.installing_apk)
                } else "应用正在运行且无法停止：${outcome.detail}"

            is FileManagerRepository.InstallResult.Unreadable ->
                "无法读取 APK（特权目录）：${outcome.detail}"
            is FileManagerRepository.InstallResult.SignatureMismatch ->
                "签名冲突，请先卸载旧版：${outcome.detail}"
            is FileManagerRepository.InstallResult.InsufficientStorage ->
                "存储空间不足：${outcome.detail}"
            is FileManagerRepository.InstallResult.ParseFailed ->
                "APK 解析失败：${outcome.detail}"
            is FileManagerRepository.InstallResult.Failed ->
                "${ksuApp.getString(com.vorthas.yusu.R.string.install_failed)}: " +
                    (outcome.code?.let { "$it " } ?: "") + outcome.detail
        }
        withContext(Dispatchers.Main) {
            _state.update { it.copy(busy = false) }
            message(msg)
            retry?.invoke()
        }
    }

    fun setPickMode(enabled: Boolean) = _state.update { it.copy(pickMode = enabled) }

    fun message(text: String) = _state.update { it.copy(message = text, busy = false) }

    fun messageShown() = _state.update { it.copy(message = null) }

    private fun FileManagerUiState.withPane(
        pane: Int,
        block: (PaneUiState) -> PaneUiState,
    ): FileManagerUiState = copy(
        panes = panes.mapIndexed { index, value -> if (index == pane) block(value) else value }
    )
}
