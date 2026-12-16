package com.vorthas.yusu.ui.screen.filemanager

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vorthas.yusu.data.filemanager.ArchiveOperations
import com.vorthas.yusu.data.filemanager.FileKind
import com.vorthas.yusu.data.filemanager.FileManagerRepository
import com.vorthas.yusu.data.filemanager.FileViewerRepository
import com.vorthas.yusu.data.filemanager.PackageIconResolver
import com.vorthas.yusu.ksuApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vorthas.yusu.R
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode
import com.vorthas.yusu.ui.navigation3.LocalNavigator
import com.vorthas.yusu.ui.navigation3.Route

internal const val INSTALLED_APPS_NAV_KEY = "installed_apps_nav"

@Composable
fun FileManagerScreen(
    bottomPadding: Dp = Dp.Unspecified,
    onRunScript: (String) -> Unit = {},
    initialPath: String? = null,
    requestId: Long = 0L,
    /** True for the main-screen pager instance: consume external open requests. */
    usePendingReveal: Boolean = false,
    /** ACTION_GET_CONTENT picker: tapping a file returns its Uri to the caller. */
    pickMode: Boolean = false,
    onPick: (String?) -> Unit = {},
) {
    val navigator = LocalNavigator.current
    val uiMode = LocalUiMode.current
    val context = LocalContext.current
    val viewModel = viewModel<FileManagerViewModel>()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val activityViewModel = com.vorthas.yusu.ui.LocalActivityViewModel.current
    val pendingReveal by activityViewModel.pendingRevealPath.collectAsStateWithLifecycle()
    // Triple(pane, realOrExtractedPath, displayPath)
    var apkDialogTarget by remember { mutableStateOf<Triple<Int, String, String>?>(null) }
    var conflictApplyAll by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        PackageIconResolver.ensureLoaded()
    }

    LaunchedEffect(navigator) {
        navigator.observeResult<String>(INSTALLED_APPS_NAV_KEY).collect { action ->
            navigator.clearResult(INSTALLED_APPS_NAV_KEY)
            when {
                action.startsWith("reveal:") -> {
                    val targetPath = action.removePrefix("reveal:")
                    if (targetPath.isNotBlank()) viewModel.reveal(state.activePane, targetPath)
                }
                action.startsWith("dir:") -> {
                    val dirPath = action.removePrefix("dir:")
                    if (dirPath.isNotBlank()) {
                        viewModel.navigate(state.activePane, FileManagerRepository.resolveLink(dirPath))
                    }
                }
                action.startsWith("browse:") -> {
                    val apkPath = action.removePrefix("browse:")
                    if (apkPath.isNotBlank()) {
                        viewModel.navigate(
                            state.activePane,
                            FileViewerRepository.archiveVirtualPath(FileManagerRepository.resolveLink(apkPath), ""),
                        )
                    }
                }
                action == "refresh" -> {
                    viewModel.refresh(0)
                    viewModel.refresh(1)
                }
            }
        }
    }

    // External "Open with" → reveal in the active pane. Two entry points:
    //  - the main-screen pager consumes MainActivityViewModel.pendingRevealPath
    //  - a standalone Route.FileManager can still be opened with initialPath
    // A changing key re-runs the effect even for the same file opened twice.
    LaunchedEffect(requestId, initialPath, pendingReveal, usePendingReveal) {
        val path = if (usePendingReveal) pendingReveal else initialPath
        if (path != null) {
            viewModel.reveal(state.activePane, path)
            if (usePendingReveal) activityViewModel.consumeReveal()
        }
    }

    BackHandler(enabled = state.panes.getOrNull(state.activePane)?.selected?.isNotEmpty() == true) {
        viewModel.clearSelection(state.activePane)
    }
    // Picker mode: backing out cancels the request to the calling app.
    androidx.activity.compose.BackHandler(enabled = pickMode) { onPick(null) }

    // Picker mode: start where the user last browsed (MT Manager behaviour), so
    // files in bookmarked/private folders are immediately reachable. No dialog —
    // the top bar title shows "Select file" for the whole session.
    LaunchedEffect(pickMode) {
        if (pickMode) {
            viewModel.setPickMode(true)
            com.vorthas.yusu.data.filemanager.HomePathRepository(context).getLastDir()?.let { last ->
                viewModel.navigate(state.activePane, last)
            }
        }
    }

    LaunchedEffect(state.message) {
        state.message?.let { message ->
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            viewModel.messageShown()
        }
    }

    // Symlinks are resolved once here so every UI variant (and the search dialog)
    // navigates to the target instead of trying to list/open the link itself.
    fun resolve(path: String): String = FileManagerRepository.resolveLink(path)

    fun routeViewerChoice(pane: Int, realPath: String, displayPath: String, choice: String, displayName: String? = null) {
        when (choice) {
            "archive" -> viewModel.navigate(pane, FileViewerRepository.archiveVirtualPath(realPath, ""))
            "apk_info", "apks" -> apkDialogTarget = Triple(pane, realPath, displayPath)
            "image", "svg", "ninepatch" -> navigator.push(Route.TextEditor(realPath, openAs = "image", displayName = displayName))
            "video", "audio" -> navigator.push(Route.TextEditor(realPath, openAs = "video", displayName = displayName))
            "hex" -> navigator.push(Route.TextEditor(realPath, openAs = "hex", displayName = displayName))
            "xml" -> navigator.push(Route.TextEditor(realPath, openAs = "xml", displayName = displayName))
            "dex" -> navigator.push(Route.TextEditor(realPath, openAs = "dex", displayName = displayName))
            else -> navigator.push(Route.TextEditor(realPath, openAs = "text", displayName = displayName))
        }
    }

    fun openAs(pane: Int, path: String, choice: String) {
        val virtual = FileViewerRepository.parseArchiveVirtual(path)
        if (virtual != null) {
            val (archive, entry) = virtual
            val display = entry.substringAfterLast('/')
            val displayFull = ArchiveOperations.formatDisplayPath(path)
            scope.launch(Dispatchers.IO) {
                val extracted = runCatching { FileViewerRepository.extractEntry(archive, entry, ksuApp.cacheDir) }
                    .getOrNull()
                withContext(Dispatchers.Main) {
                    if (extracted != null) {
                        routeViewerChoice(pane, extracted.path, displayFull, choice, displayName = display)
                    } else {
                        Toast.makeText(context, "无法预览该条目", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            return
        }
        val target = resolve(path)
        if (FileManagerRepository.isDirectory(target)) {
            viewModel.navigate(pane, target)
        } else {
            routeViewerChoice(pane, target, target, choice)
        }
    }

    fun open(pane: Int, path: String) {
        val virtual = FileViewerRepository.parseArchiveVirtual(path)
        if (virtual != null) {
            // A file inside an archive: extract it to cache, then pick, inspect APK, or preview.
            val (archive, entry) = virtual
            val display = entry.substringAfterLast('/')
            val displayFull = ArchiveOperations.formatDisplayPath(path)
            scope.launch(Dispatchers.IO) {
                val extracted = runCatching { FileViewerRepository.extractEntry(archive, entry, ksuApp.cacheDir) }
                    .getOrNull()
                withContext(Dispatchers.Main) {
                    if (extracted != null) {
                        when {
                            pickMode -> onPick(extracted.path)
                            FileManagerRepository.isApkPath(entry) -> apkDialogTarget = Triple(pane, extracted.path, displayFull)
                            FileViewerRepository.archiveKind(entry) != null ->
                                viewModel.navigate(pane, FileViewerRepository.archiveVirtualPath(extracted.path, ""))
                            else -> navigator.push(Route.TextEditor(extracted.path, displayName = display))
                        }
                    } else {
                        Toast.makeText(context, "无法预览该条目", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            return
        }
        val target = resolve(path)
        if (FileManagerRepository.isDirectory(target)) {
            viewModel.navigate(pane, target)
        } else if (pickMode) {
            // Upload picker: hand the real file back to the calling app (never execute/install/open).
            onPick(target)
        } else if (FileManagerRepository.isApkPath(target)) {
            // MT2 style: tapping an APK shows the APK info dialog with "查看 / 取消 / 安装".
            apkDialogTarget = Triple(pane, target, target)
        } else if (FileViewerRepository.archiveKind(target) != null) {
            // MT2 style: browse the archive in THIS pane; the other pane is untouched.
            viewModel.navigate(pane, FileViewerRepository.archiveVirtualPath(target, ""))
        } else {
            val sniffed = FileManagerRepository.sniff(target)
            if (sniffed == FileKind.ARCHIVE) {
                viewModel.navigate(pane, FileViewerRepository.archiveVirtualPath(target, ""))
            } else {
                val openAsChoice = when (sniffed) {
                    FileKind.IMAGE -> "image"
                    FileKind.VIDEO -> "video"
                    FileKind.SQLITE -> "sqlite"
                    FileKind.PDF -> "pdf"
                    else -> "text"
                }
                navigator.push(Route.TextEditor(target, openAsChoice))
            }
        }
    }

    val actions = FileManagerActions(
        onBack = { navigator.pop() },
        onRefresh = { viewModel.refresh(state.activePane) },
        onPullRefresh = { pane -> viewModel.pullRefresh(pane) },
        onNavigate = { pane, path -> viewModel.navigate(pane, resolve(path)) },
        onPaneBack = { pane -> viewModel.back(pane) },
        onPaneForward = { pane -> viewModel.forward(pane) },
        onSwap = viewModel::swap,
        onUp = { pane -> viewModel.up(pane) },
        onSelect = { pane, path -> viewModel.toggle(pane, path) },
        onSelectOnly = { pane, path -> viewModel.selectOnly(pane, path) },
        onSelectRange = { pane, from, to -> viewModel.selectRange(pane, from, to) },
        onClearSelection = { pane -> viewModel.clearSelection(pane) },
        onActivePane = { pane -> viewModel.active(pane) },
        onCopy = viewModel::copy,
        onMove = viewModel::move,
        onTransfer = { move -> viewModel.transfer(move) },
        onPaste = viewModel::paste,
        onResolveConflict = { policy, applyToAll -> viewModel.resolveConflict(policy, applyToAll) },
        onCancelConflict = viewModel::cancelConflict,
        onSelectAll = viewModel::selectAll,
        onInvertSelection = viewModel::invertSelection,
        onCycleSort = viewModel::cycleSort,
        onSetSort = viewModel::setSort,
        onSaveScroll = viewModel::saveScrollPosition,
        onDelete = viewModel::delete,
        onExtract = viewModel::extract,
        onExtractHere = viewModel::extractHere,
        onCompress = { paths, name, format -> viewModel.compress(paths, name, format) },
        onCancelOperation = viewModel::cancelOperation,
        onNewFolder = { pane, name -> viewModel.newFolder(pane, name) },
        onNewFile = { pane, name -> viewModel.newFile(pane, name) },
        onRename = { from, to -> viewModel.rename(from, to) },
        onChmod = { mode, recursive -> viewModel.chmod(mode, recursive) },
        onChmodPath = { path, mode, recursive -> viewModel.chmodPath(path, mode, recursive) },
        onOpenEditor = { path -> open(state.activePane, path) },
        onOpenEditorFirst = {
            state.panes.getOrNull(state.activePane)?.selected?.firstOrNull()?.let {
                open(state.activePane, it)
            }
        },
        onOpenTerminal = {
            navigator.push(Route.Terminal())
        },
        onInstallApk = { path -> viewModel.installApk(path) },
        onMessageShown = viewModel::messageShown,
        onToggleBookmark = viewModel::toggleBookmark,
        onSetHome = { pane, path -> viewModel.setHome(pane, path) },
        onShowBookmarks = viewModel::showBookmarks,
        onHideBookmarks = viewModel::hideBookmarks,
        onNavigateBookmark = { path -> viewModel.navigate(state.activePane, resolve(path)) },
        onUpdateBookmark = viewModel::updateBookmark,
        onMoveBookmark = viewModel::moveBookmark,
        onRemoveBookmark = viewModel::removeBookmark,
        onReveal = { pane, path -> viewModel.reveal(pane, path) },
        onBrowseArchive = { pane, path ->
            viewModel.navigate(pane, FileViewerRepository.archiveVirtualPath(resolve(path), ""))
        },
        onOpenAs = { pane, path, choice -> openAs(pane, path, choice) },
        onOpenInstalledApps = {
            val activePath = state.panes.getOrNull(state.activePane)?.path
            val exportDir = activePath?.let { p ->
                FileViewerRepository.parseArchiveVirtual(p)?.let { FileManagerRepository.parent(it.first) } ?: p
            }
            navigator.navigateForResult(Route.InstalledApps(exportDir), INSTALLED_APPS_NAV_KEY)
        },
    )

    when (uiMode) {
        UiMode.Miuix -> FileManagerScreenMiuix(state, actions, bottomPadding, onRunScript)
        UiMode.Material -> FileManagerScreenMaterial(state, actions, bottomPadding, onRunScript)
    }

    // MT-style conflict dialog: never silently overwrite an existing destination.
    LaunchedEffect(state.pendingConflict) {
        if (state.pendingConflict == null) conflictApplyAll = false
    }
    state.pendingConflict?.let { name ->
        AlertDialog(
            onDismissRequest = actions.onCancelConflict,
            title = { Text("目标已存在") },
            text = {
                Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp)) {
                    Text("“$name” 已存在于目标目录。${state.conflictRemaining} 个冲突待处理。")
                    Text("选择处理方式，或勾选“应用到全部剩余项”。", style = MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked = conflictApplyAll, onCheckedChange = { conflictApplyAll = it })
                        Text("应用到全部剩余项", style = MaterialTheme.typography.bodySmall)
                    }
                    // Keep all choices in one right-aligned flow. AlertDialog's confirm/dismiss
                    // slots use different alignments and made these buttons wrap unevenly.
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = actions.onCancelConflict) { Text("取消") }
                        TextButton(onClick = { actions.onResolveConflict(ConflictPolicy.SKIP, conflictApplyAll) }) {
                            Text("跳过")
                        }
                        TextButton(onClick = { actions.onResolveConflict(ConflictPolicy.RENAME, conflictApplyAll) }) {
                            Text("重命名")
                        }
                        TextButton(onClick = { actions.onResolveConflict(ConflictPolicy.OVERWRITE, conflictApplyAll) }) {
                            Text("覆盖")
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {},
        )
    }

    apkDialogTarget?.let { (targetPane, realPath, displayPath) ->
        ApkDetailDialog(
            path = realPath,
            displayPath = displayPath,
            onDismiss = { apkDialogTarget = null },
            onBrowse = {
                apkDialogTarget = null
                viewModel.navigate(targetPane, FileViewerRepository.archiveVirtualPath(realPath, ""))
            },
            onInstall = {
                apkDialogTarget = null
                viewModel.installApk(realPath)
            },
        )
    }

    // MT-style extraction dialog: a small window with the current file and a bar,
    // not a full-screen blocking scrim. Cancel cooperatively stops after the current
    // entry, and the repository removes any partially written file.
    state.operation?.let { op ->
        AlertDialog(
            onDismissRequest = actions.onCancelOperation,
            title = {
                Text(
                    stringResource(
                        if (op.kind == FileOperationKind.COMPRESS) R.string.fm_compress_title
                        else R.string.fm_extracting_title
                    )
                )
            },
            text = {
                androidx.compose.foundation.layout.Column {
                    Text(text = op.label, style = MaterialTheme.typography.bodyMedium)
                    if (op.total > 0) {
                        if (op.current > 0) {
                            LinearProgressIndicator(
                                progress = { (op.current.toFloat() / op.total).coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp)
                                    .height(6.dp),
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp)
                                    .height(6.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = actions.onCancelOperation) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}
