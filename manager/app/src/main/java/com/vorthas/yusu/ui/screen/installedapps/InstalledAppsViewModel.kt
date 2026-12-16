package com.vorthas.yusu.ui.screen.installedapps

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vorthas.yusu.data.filemanager.FakeUninstallRecord
import com.vorthas.yusu.data.filemanager.FakeUninstallRepository
import com.vorthas.yusu.data.filemanager.InstalledAppDetails
import com.vorthas.yusu.data.filemanager.InstalledAppEntry
import com.vorthas.yusu.data.filemanager.InstalledAppRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.util.Locale

enum class InstalledAppSortMode(val label: String) {
    UPDATE_TIME("更新时间"),
    NAME("应用名称"),
    SIZE("安装包大小"),
    INSTALL_TIME("安装时间"),
    UID("UID"),
    TARGET_SDK("TargetSDK"),
}

data class InstalledAppsUiState(
    val loading: Boolean = true,
    val busyLabel: String? = null,
    val allApps: List<InstalledAppEntry> = emptyList(),
    val userApps: List<InstalledAppEntry> = emptyList(),
    val systemApps: List<InstalledAppEntry> = emptyList(),
    val tabIndex: Int = 0,
    val query: String = "",
    val sortMode: InstalledAppSortMode = InstalledAppSortMode.UPDATE_TIME,
    val ascending: Boolean = false,
    val selectedKeys: Set<String> = emptySet(),
    val activeDetail: InstalledAppEntry? = null,
    val activeExtraDetails: InstalledAppDetails? = null,
    val detailLoading: Boolean = false,
    val lastExtractedPath: String? = null,
    /** Apps removed via fake-uninstall and waiting to be restored. */
    val fakeUninstalls: List<FakeUninstallRecord> = emptyList(),
    val showFakeUninstalls: Boolean = false,
    val message: String? = null,
) {
    val visibleList: List<InstalledAppEntry>
        get() = if (tabIndex == 0) userApps else systemApps
}

class InstalledAppsViewModel : ViewModel() {
    private val _state = MutableStateFlow(InstalledAppsUiState())
    val state: StateFlow<InstalledAppsUiState> = _state.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _state.update { it.copy(loading = true) }
            val loaded = runCatching { InstalledAppRepository.loadAllApps() }
                .getOrDefault(emptyList())
            val cur = _state.value
            val (users, systems) = withContext(Dispatchers.Default) {
                filterAndSort(loaded, cur.query, cur.sortMode, cur.ascending)
            }
            val updatedDetail = cur.activeDetail?.let { prev -> loaded.find { it.key == prev.key } }
            _state.update {
                it.copy(
                    loading = false,
                    allApps = loaded,
                    userApps = users,
                    systemApps = systems,
                    selectedKeys = it.selectedKeys.intersect(loaded.mapTo(HashSet()) { a -> a.key }),
                    activeDetail = updatedDetail,
                )
            }
        }
    }

    fun setTab(index: Int) {
        _state.update { it.copy(tabIndex = index.coerceIn(0, 1), selectedKeys = emptySet()) }
    }

    fun setQuery(query: String) {
        _state.update { it.copy(query = query) }
        recomputeVisible()
    }

    fun setSort(mode: InstalledAppSortMode, ascending: Boolean = defaultAscendingFor(mode)) {
        _state.update { it.copy(sortMode = mode, ascending = ascending) }
        recomputeVisible()
    }

    fun toggleSortDirection() {
        _state.update { it.copy(ascending = !it.ascending) }
        recomputeVisible()
    }

    private fun defaultAscendingFor(mode: InstalledAppSortMode): Boolean = when (mode) {
        InstalledAppSortMode.NAME, InstalledAppSortMode.UID -> true
        InstalledAppSortMode.UPDATE_TIME, InstalledAppSortMode.INSTALL_TIME,
        InstalledAppSortMode.SIZE, InstalledAppSortMode.TARGET_SDK -> false
    }

    private fun recomputeVisible() {
        val snapshot = _state.value
        viewModelScope.launch(Dispatchers.Default) {
            val (users, systems) = filterAndSort(
                snapshot.allApps,
                snapshot.query,
                snapshot.sortMode,
                snapshot.ascending,
            )
            _state.update { it.copy(userApps = users, systemApps = systems) }
        }
    }

    private fun filterAndSort(
        all: List<InstalledAppEntry>,
        rawQuery: String,
        sortMode: InstalledAppSortMode,
        ascending: Boolean,
    ): Pair<List<InstalledAppEntry>, List<InstalledAppEntry>> {
        val q = rawQuery.trim().lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            all
        } else {
            all.filter { app ->
                app.label.lowercase(Locale.ROOT).contains(q) ||
                    app.pinyin.contains(q) ||
                    app.packageName.lowercase(Locale.ROOT).contains(q) ||
                    app.uid.toString().contains(q) ||
                    (app.sharedUserId?.lowercase(Locale.ROOT)?.contains(q) == true)
            }
        }

        val collator = Collator.getInstance(Locale.getDefault())
        val baseComp: Comparator<InstalledAppEntry> = when (sortMode) {
            InstalledAppSortMode.NAME -> Comparator { a, b ->
                val c = collator.compare(a.label, b.label)
                if (c != 0) c else a.packageName.compareTo(b.packageName)
            }
            InstalledAppSortMode.UPDATE_TIME -> compareBy<InstalledAppEntry> { it.lastUpdateTime }
                .thenBy(collator) { it.label }
            InstalledAppSortMode.INSTALL_TIME -> compareBy<InstalledAppEntry> { it.firstInstallTime }
                .thenBy(collator) { it.label }
            InstalledAppSortMode.SIZE -> compareBy<InstalledAppEntry> { it.apkSize }
                .thenBy(collator) { it.label }
            InstalledAppSortMode.UID -> compareBy<InstalledAppEntry> { it.uid }
                .thenBy(collator) { it.label }
            InstalledAppSortMode.TARGET_SDK -> compareBy<InstalledAppEntry> { it.targetSdk }
                .thenBy(collator) { it.label }
        }
        val finalComp = if (ascending) baseComp else baseComp.reversed()
        val sorted = filtered.sortedWith(finalComp)
        return sorted.partition { !it.isSystem }
    }

    fun toggleSelect(key: String) {
        _state.update { s ->
            val next = if (key in s.selectedKeys) s.selectedKeys - key else s.selectedKeys + key
            s.copy(selectedKeys = next)
        }
    }

    fun selectAllVisible() {
        _state.update { s ->
            val allVisible = s.visibleList.mapTo(LinkedHashSet()) { it.key }
            val next = if (s.selectedKeys.containsAll(allVisible)) emptySet() else allVisible
            s.copy(selectedKeys = next)
        }
    }

    fun clearSelection() {
        _state.update { it.copy(selectedKeys = emptySet()) }
    }

    fun openDetail(entry: InstalledAppEntry) {
        _state.update {
            it.copy(
                activeDetail = entry,
                activeExtraDetails = null,
                detailLoading = true,
                lastExtractedPath = null,
            )
        }
        viewModelScope.launch {
            val details = runCatching { InstalledAppRepository.inspectDetails(entry) }
                .getOrDefault(InstalledAppDetails())
            _state.update { s ->
                if (s.activeDetail?.key == entry.key) {
                    s.copy(activeExtraDetails = details, detailLoading = false)
                } else s
            }
        }
    }

    fun closeDetail() {
        _state.update { it.copy(activeDetail = null, activeExtraDetails = null, detailLoading = false) }
    }

    fun launchApp(context: Context, entry: InstalledAppEntry) {
        viewModelScope.launch {
            InstalledAppRepository.launchApp(context, entry).onFailure { err ->
                _state.update { it.copy(message = err.message ?: "启动失败") }
            }
        }
    }

    fun extractSingle(entry: InstalledAppEntry, targetDir: String, baseOnly: Boolean = false) {
        viewModelScope.launch {
            _state.update { it.copy(busyLabel = "正在提取 ${entry.label}…") }
            val res = InstalledAppRepository.extractAppPackage(entry, targetDir, baseOnly = baseOnly)
            res.fold(
                onSuccess = { outPath ->
                    _state.update {
                        it.copy(
                            busyLabel = null,
                            lastExtractedPath = outPath,
                            message = "已提取至 $outPath",
                        )
                    }
                },
                onFailure = { err ->
                    _state.update { it.copy(busyLabel = null, message = "提取失败：${err.message}") }
                },
            )
        }
    }

    fun extractSelected(targetDir: String) {
        val snapshot = _state.value
        val targets = snapshot.allApps.filter { it.key in snapshot.selectedKeys }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            var ok = 0
            var lastPath: String? = null
            for ((idx, app) in targets.withIndex()) {
                _state.update { it.copy(busyLabel = "正在提取 (${idx + 1}/${targets.size})：${app.label}…") }
                InstalledAppRepository.extractAppPackage(app, targetDir).onSuccess {
                    ok++
                    lastPath = it
                }
            }
            _state.update {
                it.copy(
                    busyLabel = null,
                    selectedKeys = emptySet(),
                    lastExtractedPath = lastPath,
                    message = "成功提取 $ok/${targets.size} 个安装包至 $targetDir",
                )
            }
        }
    }

    fun uninstallSingle(
        entry: InstalledAppEntry,
        keepData: Boolean,
        uninstallUpdatesOnly: Boolean = false,
    ) {
        viewModelScope.launch {
            _state.update { it.copy(busyLabel = "正在卸载 ${entry.label}…") }
            val res = InstalledAppRepository.uninstallApp(entry, keepData, uninstallUpdatesOnly)
            res.fold(
                onSuccess = { msg ->
                    _state.update {
                        it.copy(
                            busyLabel = null,
                            activeDetail = if (uninstallUpdatesOnly) it.activeDetail else null,
                            message = msg,
                        )
                    }
                    refresh()
                },
                onFailure = { err ->
                    _state.update { it.copy(busyLabel = null, message = "卸载失败：${err.message}") }
                },
            )
        }
    }

    fun uninstallSelected(keepData: Boolean) {
        val snapshot = _state.value
        val targets = snapshot.allApps.filter { it.key in snapshot.selectedKeys }
        if (targets.isEmpty()) return
        viewModelScope.launch {
            var ok = 0
            var firstErr: String? = null
            for ((idx, app) in targets.withIndex()) {
                _state.update { it.copy(busyLabel = "正在卸载 (${idx + 1}/${targets.size})：${app.label}…") }
                InstalledAppRepository.uninstallApp(app, keepData = keepData)
                    .onSuccess { ok++ }
                    .onFailure { if (firstErr == null) firstErr = it.message }
            }
            _state.update {
                it.copy(
                    busyLabel = null,
                    selectedKeys = emptySet(),
                    message = buildString {
                        append("已卸载 $ok/${targets.size} 个应用")
                        if (firstErr != null) append("（部分失败：$firstErr）")
                    },
                )
            }
            refresh()
        }
    }

    fun loadFakeUninstalls() {
        viewModelScope.launch(Dispatchers.IO) {
            val records = runCatching { FakeUninstallRepository.list() }.getOrDefault(emptyList())
            _state.update { it.copy(fakeUninstalls = records) }
        }
    }

    fun setShowFakeUninstalls(show: Boolean) {
        _state.update { it.copy(showFakeUninstalls = show) }
        if (show) loadFakeUninstalls()
    }

    /** Remove the app from the package manager while keeping its data and a restore backup. */
    fun fakeUninstall(entry: InstalledAppEntry) {
        viewModelScope.launch {
            _state.update { it.copy(busyLabel = "正在伪卸载 ${entry.label}…") }
            FakeUninstallRepository.hide(entry).fold(
                onSuccess = { msg ->
                    _state.update { it.copy(busyLabel = null, activeDetail = null, message = msg) }
                    refresh()
                    loadFakeUninstalls()
                },
                onFailure = { err ->
                    _state.update { it.copy(busyLabel = null, message = "伪卸载失败：${err.message}") }
                },
            )
        }
    }

    fun restoreFakeUninstall(record: FakeUninstallRecord) {
        viewModelScope.launch {
            _state.update { it.copy(busyLabel = "正在还原 ${record.label}…") }
            FakeUninstallRepository.restore(record).fold(
                onSuccess = { msg ->
                    _state.update { it.copy(busyLabel = null, message = msg) }
                    refresh()
                    loadFakeUninstalls()
                },
                onFailure = { err ->
                    _state.update { it.copy(busyLabel = null, message = "还原失败：${err.message}") }
                },
            )
        }
    }

    fun toggleFreeze(entry: InstalledAppEntry) {
        viewModelScope.launch {
            val enable = !entry.enabled
            _state.update { it.copy(busyLabel = if (enable) "正在解冻 ${entry.label}…" else "正在冻结 ${entry.label}…") }
            InstalledAppRepository.setAppEnabled(entry, enable).fold(
                onSuccess = { msg ->
                    _state.update { it.copy(busyLabel = null, message = msg) }
                    refresh()
                },
                onFailure = { err ->
                    _state.update { it.copy(busyLabel = null, message = err.message ?: "操作失败") }
                },
            )
        }
    }

    fun forceStop(entry: InstalledAppEntry) {
        viewModelScope.launch {
            InstalledAppRepository.forceStopApp(entry).fold(
                onSuccess = { msg -> _state.update { it.copy(message = msg) } },
                onFailure = { err -> _state.update { it.copy(message = err.message ?: "强行停止失败") } },
            )
        }
    }

    fun clearStorage(entry: InstalledAppEntry, cacheOnly: Boolean) {
        viewModelScope.launch {
            _state.update { it.copy(busyLabel = if (cacheOnly) "正在清除缓存…" else "正在清除应用数据…") }
            InstalledAppRepository.clearAppStorage(entry, cacheOnly).fold(
                onSuccess = { msg -> _state.update { it.copy(busyLabel = null, message = msg) } },
                onFailure = { err -> _state.update { it.copy(busyLabel = null, message = err.message ?: "清除失败") } },
            )
        }
    }

    fun messageShown() {
        _state.update { it.copy(message = null) }
    }
}
