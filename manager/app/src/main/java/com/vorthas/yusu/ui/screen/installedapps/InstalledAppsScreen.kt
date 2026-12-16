package com.vorthas.yusu.ui.screen.installedapps

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.AcUnit
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vorthas.yusu.data.filemanager.FileManagerRepository
import com.vorthas.yusu.data.filemanager.InstalledAppDetails
import com.vorthas.yusu.data.filemanager.InstalledAppEntry
import com.vorthas.yusu.data.filemanager.InstalledAppRepository
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode
import com.vorthas.yusu.ui.component.AppIconImage
import com.vorthas.yusu.ui.component.material.ChromeEdge
import com.vorthas.yusu.ui.component.material.WallpaperChromeZone
import com.vorthas.yusu.ui.component.material.expressiveTopAppBarColors
import com.vorthas.yusu.ui.navigation3.LocalNavigator
import com.vorthas.yusu.ui.screen.filemanager.INSTALLED_APPS_NAV_KEY
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold
import top.yukonga.miuix.kmp.basic.TopAppBar as MiuixTopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
private fun appScreenSurface(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.surface
    UiMode.Material -> MaterialTheme.colorScheme.surface
}

@Composable
private fun appDialogSurface(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.background
    UiMode.Material -> MaterialTheme.colorScheme.surfaceContainerHigh
}

@Composable
private fun appCardSurface(): Color {
    val wp = LocalFolkWallpaperTokens.current
    if (wp != null) {
        return wp.group.fill
    }
    return when (LocalUiMode.current) {
        UiMode.Miuix -> MiuixTheme.colorScheme.surfaceContainer
        UiMode.Material -> MaterialTheme.colorScheme.surfaceContainerLow
    }
}

@Composable
private fun appTextColor(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.onBackground
    UiMode.Material -> MaterialTheme.colorScheme.onSurface
}

@Composable
private fun appMutedColor(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.onBackground.copy(alpha = 0.68f)
    UiMode.Material -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun appPrimaryColor(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.primary
    UiMode.Material -> MaterialTheme.colorScheme.primary
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstalledAppsScreen(targetDir: String? = null) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val uiMode = LocalUiMode.current
    val wpTokens = LocalFolkWallpaperTokens.current
    val viewModel = viewModel<InstalledAppsViewModel>()
    val state by viewModel.state.collectAsStateWithLifecycle()

    val effectiveExportDir = remember(targetDir) {
        targetDir?.takeIf { it.isNotBlank() } ?: "/storage/emulated/0/Download"
    }

    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var batchUninstallConfirm by remember { mutableStateOf(false) }
    var batchKeepData by remember { mutableStateOf(false) }

    BackHandler(enabled = state.selectedKeys.isNotEmpty()) {
        viewModel.clearSelection()
    }
    BackHandler(enabled = state.selectedKeys.isEmpty() && searchExpanded && state.query.isNotEmpty()) {
        viewModel.setQuery("")
        searchExpanded = false
    }

    LaunchedEffect(state.message) {
        state.message?.let { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            viewModel.messageShown()
        }
    }

    val onBack: () -> Unit = {
        if (state.lastExtractedPath != null) {
            navigator.setResult(INSTALLED_APPS_NAV_KEY, "refresh")
        } else {
            navigator.pop()
        }
    }

    val topActions: @Composable () -> Unit = {
        IconButton(onClick = {
            searchExpanded = !searchExpanded
            if (!searchExpanded && state.query.isNotEmpty()) viewModel.setQuery("")
        }) {
            Icon(
                imageVector = if (searchExpanded) Icons.Filled.Close else Icons.Outlined.Search,
                contentDescription = "搜索",
                tint = appTextColor(),
            )
        }
        Box {
            IconButton(onClick = { sortMenuOpen = true }) {
                Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "排序", tint = appTextColor())
            }
            DropdownMenu(
                expanded = sortMenuOpen,
                onDismissRequest = { sortMenuOpen = false },
                containerColor = appDialogSurface(),
            ) {
                InstalledAppSortMode.entries.forEach { mode ->
                    val selected = state.sortMode == mode
                    DropdownMenuItem(
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = mode.label,
                                    color = if (selected) appPrimaryColor() else appTextColor(),
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    modifier = Modifier.weight(1f),
                                )
                                if (selected) {
                                    Spacer(Modifier.width(8.dp))
                                    Icon(
                                        imageVector = if (state.ascending) Icons.Filled.ArrowUpward else Icons.Filled.ArrowDownward,
                                        contentDescription = null,
                                        tint = appPrimaryColor(),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        },
                        onClick = {
                            if (selected) viewModel.toggleSortDirection() else viewModel.setSort(mode)
                            sortMenuOpen = false
                        },
                    )
                }
            }
        }
        IconButton(onClick = { viewModel.setShowFakeUninstalls(true) }) {
            Icon(Icons.Filled.VisibilityOff, contentDescription = "已隐藏应用", tint = appTextColor())
        }
        IconButton(onClick = viewModel::refresh) {
            Icon(Icons.Filled.Refresh, contentDescription = "刷新", tint = appTextColor())
        }
    }

    val body: @Composable (PaddingValues) -> Unit = { padding ->
        InstalledAppsBody(
            state = state,
            searchExpanded = searchExpanded,
            exportDir = effectiveExportDir,
            padding = padding,
            onTabSelect = viewModel::setTab,
            onQueryChange = viewModel::setQuery,
            onToggleSelect = viewModel::toggleSelect,
            onSelectAll = viewModel::selectAllVisible,
            onClearSelection = viewModel::clearSelection,
            onBatchExtract = { viewModel.extractSelected(effectiveExportDir) },
            onBatchUninstall = { batchUninstallConfirm = true },
            onOpenDetail = viewModel::openDetail,
        )
    }

    when (uiMode) {
        UiMode.Miuix -> {
            MiuixScaffold(
                containerColor = if (wpTokens != null) Color.Transparent else appScreenSurface(),
                topBar = {
                    WallpaperChromeZone(edge = ChromeEdge.Top) {
                        MiuixTopAppBar(
                            color = if (wpTokens != null) Color.Transparent else appScreenSurface(),
                            title = "已安装应用",
                            navigationIcon = {
                                IconButton(onClick = onBack) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = appTextColor())
                                }
                            },
                            actions = { topActions() },
                        )
                    }
                },
                popupHost = {},
            ) { padding -> body(padding) }
        }
        UiMode.Material -> {
            Scaffold(
                containerColor = if (wpTokens != null) Color.Transparent else appScreenSurface(),
                topBar = {
                    WallpaperChromeZone(edge = ChromeEdge.Top) {
                        TopAppBar(
                            title = { Text("已安装应用") },
                            navigationIcon = {
                                IconButton(onClick = onBack) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                                }
                            },
                            actions = { topActions() },
                            colors = expressiveTopAppBarColors(),
                            windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                        )
                    }
                },
            ) { padding -> body(padding) }
        }
    }

    state.activeDetail?.let { app ->
        InstalledAppDetailDialog(
            entry = app,
            details = state.activeExtraDetails,
            detailLoading = state.detailLoading,
            exportDir = effectiveExportDir,
            lastExtractedPath = state.lastExtractedPath,
            onDismiss = viewModel::closeDetail,
            onLaunch = { viewModel.launchApp(context, app) },
            onExtract = { baseOnly -> viewModel.extractSingle(app, effectiveExportDir, baseOnly = baseOnly) },
            onBrowseApk = {
                viewModel.closeDetail()
                navigator.setResult(INSTALLED_APPS_NAV_KEY, "browse:${app.sourceDir}")
            },
            onRevealFile = { filePath ->
                viewModel.closeDetail()
                navigator.setResult(INSTALLED_APPS_NAV_KEY, "reveal:$filePath")
            },
            onNavigateDir = { dirPath ->
                viewModel.closeDetail()
                navigator.setResult(INSTALLED_APPS_NAV_KEY, "dir:$dirPath")
            },
            onSystemInfo = { InstalledAppRepository.openSystemAppInfo(context, app.packageName) },
            onForceStop = { viewModel.forceStop(app) },
            onToggleFreeze = { viewModel.toggleFreeze(app) },
            onClearStorage = { cacheOnly -> viewModel.clearStorage(app, cacheOnly = cacheOnly) },
            onUninstall = { keepData, updatesOnly ->
                viewModel.uninstallSingle(app, keepData = keepData, uninstallUpdatesOnly = updatesOnly)
            },
            onFakeUninstall = { viewModel.fakeUninstall(app) },
        )
    }

    if (batchUninstallConfirm) {
        AlertDialog(
            onDismissRequest = { batchUninstallConfirm = false },
            containerColor = appDialogSurface(),
            titleContentColor = appTextColor(),
            textContentColor = appTextColor(),
            title = { Text("批量卸载 (${state.selectedKeys.size} 项)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "确定卸载选中的 ${state.selectedKeys.size} 个应用吗？此操作通过 Root PM 直接执行。",
                        color = appTextColor(),
                        fontSize = 14.sp,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { batchKeepData = !batchKeepData },
                    ) {
                        Checkbox(
                            checked = batchKeepData,
                            onCheckedChange = { batchKeepData = it },
                            colors = CheckboxDefaults.colors(checkedColor = appPrimaryColor()),
                        )
                        Text("保留应用数据与缓存 (-k)", color = appTextColor(), fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    batchUninstallConfirm = false
                    viewModel.uninstallSelected(batchKeepData)
                }) {
                    Text("确认卸载", color = Color(0xFFE53935), fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { batchUninstallConfirm = false }) {
                    Text("取消", color = appMutedColor())
                }
            },
        )
    }

    if (state.showFakeUninstalls) {
        AlertDialog(
            onDismissRequest = { viewModel.setShowFakeUninstalls(false) },
            containerColor = appDialogSurface(),
            titleContentColor = appTextColor(),
            textContentColor = appTextColor(),
            title = { Text("已隐藏应用") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "以下应用已从系统移除但数据完好，可随时还原。",
                        color = appMutedColor(),
                        fontSize = 12.sp,
                    )
                    if (state.fakeUninstalls.isEmpty()) {
                        Text("暂无已隐藏的应用", color = appMutedColor(), fontSize = 13.sp)
                    }
                    state.fakeUninstalls.forEach { record ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(record.label, color = appTextColor(), fontSize = 14.sp)
                                Text(
                                    "${record.packageName} · User ${record.userId} · ${record.versionName}",
                                    color = appMutedColor(),
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = { viewModel.restoreFakeUninstall(record) }) {
                                Text("还原", color = appPrimaryColor())
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.setShowFakeUninstalls(false) }) { Text("关闭") }
            },
        )
    }

    state.busyLabel?.let { busyText ->
        AlertDialog(
            onDismissRequest = {},
            containerColor = appDialogSurface(),
            titleContentColor = appTextColor(),
            textContentColor = appTextColor(),
            title = { Text("正在处理") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(busyText, color = appTextColor(), fontSize = 14.sp)
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = appPrimaryColor(),
                    )
                }
            },
            confirmButton = {},
        )
    }
}

@Composable
private fun InstalledAppsBody(
    state: InstalledAppsUiState,
    searchExpanded: Boolean,
    exportDir: String,
    padding: PaddingValues,
    onTabSelect: (Int) -> Unit,
    onQueryChange: (String) -> Unit,
    onToggleSelect: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onBatchExtract: () -> Unit,
    onBatchUninstall: () -> Unit,
    onOpenDetail: (InstalledAppEntry) -> Unit,
) {
    val textColor = appTextColor()
    val mutedColor = appMutedColor()
    val primaryColor = appPrimaryColor()
    val selectionMode = state.selectedKeys.isNotEmpty()

    Column(
        modifier = Modifier
            .padding(padding)
            .navigationBarsPadding()
            .fillMaxSize(),
    ) {
        if (searchExpanded || state.query.isNotEmpty()) {
            OutlinedTextField(
                value = state.query,
                onValueChange = onQueryChange,
                singleLine = true,
                placeholder = { Text("搜索应用名 / 拼音 / 包名 / UID", color = mutedColor, fontSize = 13.sp) },
                leadingIcon = { Icon(Icons.Outlined.Search, null, tint = mutedColor) },
                trailingIcon = {
                    if (state.query.isNotEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(Icons.Filled.Close, "清空", tint = mutedColor)
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = textColor,
                    unfocusedTextColor = textColor,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                    focusedBorderColor = primaryColor,
                    unfocusedBorderColor = mutedColor.copy(alpha = 0.35f),
                    cursorColor = primaryColor,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }

        // MT2-style dual tabs: User Apps | System Apps
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(appCardSurface())
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val tabLabels = listOf(
                "用户应用 (${state.userApps.size})",
                "系统应用 (${state.systemApps.size})",
            )
            tabLabels.forEachIndexed { idx, title ->
                val active = state.tabIndex == idx
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (active) primaryColor.copy(alpha = 0.18f) else Color.Transparent)
                        .clickable { onTabSelect(idx) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = title,
                        color = if (active) primaryColor else mutedColor,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }

        Text(
            text = "排序：${state.sortMode.label}${if (state.ascending) " ↑" else " ↓"}",
            color = mutedColor,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.loading && state.allApps.isEmpty()) {
                CircularProgressIndicator(
                    color = primaryColor,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else if (state.visibleList.isEmpty()) {
                Text(
                    text = if (state.query.isNotEmpty()) "没有匹配「${state.query}」的应用" else "暂无应用",
                    color = mutedColor,
                    fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(state.visibleList, key = { it.key }) { entry ->
                        InstalledAppRow(
                            entry = entry,
                            selected = entry.key in state.selectedKeys,
                            selectionMode = selectionMode,
                            onClick = {
                                if (selectionMode) onToggleSelect(entry.key) else onOpenDetail(entry)
                            },
                            onLongClick = { onToggleSelect(entry.key) },
                        )
                    }
                }
            }

            if (state.loading && state.allApps.isNotEmpty()) {
                LinearProgressIndicator(
                    color = primaryColor,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(2.dp),
                )
            }
        }

        if (selectionMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(appCardSurface())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "已选 ${state.selectedKeys.size} 项",
                    color = primaryColor,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onSelectAll, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Filled.SelectAll, "全选", tint = primaryColor, modifier = Modifier.size(20.dp))
                }
                TextButton(onClick = onBatchExtract) {
                    Icon(Icons.Filled.Download, null, tint = primaryColor, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("提取", color = primaryColor, fontSize = 13.sp)
                }
                TextButton(onClick = onBatchUninstall) {
                    Icon(Icons.Filled.Delete, null, tint = Color(0xFFE53935), modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("卸载", color = Color(0xFFE53935), fontSize = 13.sp)
                }
                IconButton(onClick = onClearSelection, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Filled.Close, "取消多选", tint = mutedColor, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun InstalledAppRow(
    entry: InstalledAppEntry,
    selected: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val primaryColor = appPrimaryColor()
    val textColor = appTextColor()
    val mutedColor = appMutedColor()
    val bgColor = if (selected) primaryColor.copy(alpha = 0.20f) else appCardSurface()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIconImage(
            applicationInfo = entry.applicationInfo,
            label = entry.label,
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(10.dp)),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = entry.label,
                    color = textColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!entry.enabled) {
                    Spacer(Modifier.width(5.dp))
                    StatusBadge("已冻结", Color(0xFFE53935))
                }
                if (entry.isUpdatedSystem) {
                    Spacer(Modifier.width(5.dp))
                    StatusBadge("已更新", primaryColor)
                }
                if (entry.isSplit) {
                    Spacer(Modifier.width(5.dp))
                    StatusBadge("Split", mutedColor)
                }
                if (entry.userId != 0) {
                    Spacer(Modifier.width(5.dp))
                    StatusBadge("U${entry.userId}", Color(0xFFFF9800))
                }
            }
            Text(
                text = entry.packageName,
                color = mutedColor,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append(entry.versionName.ifBlank { "?" })
                    append(" (${entry.versionCode})")
                    append("  ·  UID ${entry.uid}")
                    append("  ·  ${FileManagerRepository.formatSize(entry.apkSize)}")
                },
                color = mutedColor.copy(alpha = 0.85f),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selectionMode) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onClick() },
                colors = CheckboxDefaults.colors(checkedColor = primaryColor),
            )
        }
    }
}

@Composable
private fun StatusBadge(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(color.copy(alpha = 0.15f))
            .border(0.6.dp, color.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
            .padding(horizontal = 4.dp, vertical = 1.dp),
    ) {
        Text(text = text, color = color, fontSize = 10.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun InstalledAppDetailDialog(
    entry: InstalledAppEntry,
    details: InstalledAppDetails?,
    detailLoading: Boolean,
    exportDir: String,
    lastExtractedPath: String?,
    onDismiss: () -> Unit,
    onLaunch: () -> Unit,
    onExtract: (Boolean) -> Unit,
    onBrowseApk: () -> Unit,
    onRevealFile: (String) -> Unit,
    onNavigateDir: (String) -> Unit,
    onSystemInfo: () -> Unit,
    onForceStop: () -> Unit,
    onToggleFreeze: () -> Unit,
    onClearStorage: (Boolean) -> Unit,
    onUninstall: (Boolean, Boolean) -> Unit,
    onFakeUninstall: () -> Unit,
) {
    val context = LocalContext.current
    val textColor = appTextColor()
    val mutedColor = appMutedColor()
    val primaryColor = appPrimaryColor()

    var confirmUninstall by remember { mutableStateOf(false) }
    var keepDataOnUninstall by remember { mutableStateOf(false) }
    var confirmFakeUninstall by remember { mutableStateOf(false) }
    var confirmClearData by remember { mutableStateOf(false) }
    var showPermissions by remember { mutableStateOf(false) }

    val dateFormatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    fun copyValue(label: String, value: String) {
        if (value.isBlank()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("yusu-app-$label", value))
        Toast.makeText(context, "已复制 $label", Toast.LENGTH_SHORT).show()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = appDialogSurface(),
        titleContentColor = textColor,
        textContentColor = textColor,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                AppIconImage(
                    applicationInfo = entry.applicationInfo,
                    label = entry.label,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(11.dp)),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = entry.label,
                        color = textColor,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = entry.packageName,
                        color = mutedColor,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // MT2-style quick action chip grid
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ActionChipBtn(Icons.AutoMirrored.Filled.OpenInNew, "打开应用", primaryColor, onLaunch)
                    ActionChipBtn(
                        Icons.Filled.Download,
                        if (entry.isSplit) "提取(.apks)" else "提取APK",
                        primaryColor,
                    ) { onExtract(false) }
                    if (entry.isSplit) {
                        ActionChipBtn(Icons.Filled.Download, "仅提基包", primaryColor) { onExtract(true) }
                    }
                    if (entry.sourceDir.isNotBlank()) {
                        ActionChipBtn(Icons.Filled.FolderZip, "浏览APK", primaryColor, onBrowseApk)
                    }
                    ActionChipBtn(Icons.Filled.Info, "系统详情", primaryColor, onSystemInfo)
                    ActionChipBtn(Icons.Filled.Block, "强行停止", Color(0xFFEF6C00), onForceStop)
                    ActionChipBtn(
                        Icons.Filled.AcUnit,
                        if (entry.enabled) "冻结停用" else "解冻启用",
                        Color(0xFF00897B),
                        onToggleFreeze,
                    )
                    ActionChipBtn(Icons.Filled.CleaningServices, "清缓存", mutedColor) {
                        onClearStorage(true)
                    }
                    ActionChipBtn(Icons.Filled.DeleteForever, "清数据", Color(0xFFE53935)) {
                        confirmClearData = true
                    }
                    ActionChipBtn(Icons.Filled.Delete, "卸载", Color(0xFFE53935)) {
                        confirmUninstall = true
                    }
                    ActionChipBtn(Icons.Filled.VisibilityOff, "伪卸载", Color(0xFF6A1B9A)) {
                        confirmFakeUninstall = true
                    }
                }

                if (lastExtractedPath != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(primaryColor.copy(alpha = 0.12f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "已提取：${lastExtractedPath.substringAfterLast('/')}",
                            color = primaryColor,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { onRevealFile(lastExtractedPath) },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(28.dp),
                        ) {
                            Text("定位", color = primaryColor, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }

                HorizontalDivider(color = mutedColor.copy(alpha = 0.16f))

                val uidDisplay = buildString {
                    append(entry.uid)
                    append("  (User ${entry.userId} · AppId ${entry.appId})")
                    if (entry.sharedUserId != null) append("\nSharedUserId: ${entry.sharedUserId}")
                }
                DetailParamRow("UID", uidDisplay, mutedColor, textColor) { copyValue("UID", entry.uid.toString()) }
                DetailParamRow("包名", entry.packageName, mutedColor, textColor) { copyValue("包名", entry.packageName) }
                val verStr = "${entry.versionName.ifBlank { "?" }} (${entry.versionCode})"
                DetailParamRow("版本", verStr, mutedColor, textColor) { copyValue("版本", verStr) }

                val sdkStr = buildString {
                    append("MinSDK ${entry.minSdk} · TargetSDK ${entry.targetSdk}")
                    if (entry.compileSdk > 0) append(" · CompileSDK ${entry.compileSdk}")
                }
                DetailParamRow("SDK", sdkStr, mutedColor, textColor) { copyValue("SDK", sdkStr) }

                val typeStr = buildString {
                    append(if (entry.isSystem) "系统应用" else "用户应用")
                    if (entry.isUpdatedSystem) append("（已覆盖更新）")
                    append(" · ")
                    append(if (entry.enabled) "已启用" else "已冻结")
                }
                DetailParamRow("状态", typeStr, mutedColor, textColor) { copyValue("状态", typeStr) }

                val sizeStr = buildString {
                    append(FileManagerRepository.formatSize(entry.apkSize))
                    if (entry.isSplit) append("（含 ${entry.splitSourceDirs.size + 1} 个分包）")
                }
                DetailParamRow("大小", sizeStr, mutedColor, textColor) { copyValue("大小", sizeStr) }

                if (entry.sourceDir.isNotBlank()) {
                    DetailPathRow(
                        label = "APK路径",
                        path = entry.sourceDir,
                        mutedColor = mutedColor,
                        textColor = textColor,
                        primaryColor = primaryColor,
                        onCopy = { copyValue("APK路径", entry.sourceDir) },
                        onLocate = { onRevealFile(entry.sourceDir) },
                    )
                }
                DetailPathRow(
                    label = "数据目录",
                    path = entry.dataDir,
                    mutedColor = mutedColor,
                    textColor = textColor,
                    primaryColor = primaryColor,
                    onCopy = { copyValue("数据目录", entry.dataDir) },
                    onLocate = { onNavigateDir(entry.dataDir) },
                )
                DetailPathRow(
                    label = "DE目录",
                    path = entry.deviceProtectedDataDir,
                    mutedColor = mutedColor,
                    textColor = textColor,
                    primaryColor = primaryColor,
                    onCopy = { copyValue("DE目录", entry.deviceProtectedDataDir) },
                    onLocate = { onNavigateDir(entry.deviceProtectedDataDir) },
                )
                DetailPathRow(
                    label = "外部数据",
                    path = entry.externalDataDir,
                    mutedColor = mutedColor,
                    textColor = textColor,
                    primaryColor = primaryColor,
                    onCopy = { copyValue("外部数据目录", entry.externalDataDir) },
                    onLocate = { onNavigateDir(entry.externalDataDir) },
                )

                if (entry.firstInstallTime > 0L) {
                    val installTimeStr = dateFormatter.format(Date(entry.firstInstallTime))
                    DetailParamRow("安装时间", installTimeStr, mutedColor, textColor) { copyValue("安装时间", installTimeStr) }
                }
                if (entry.lastUpdateTime > 0L) {
                    val updateTimeStr = dateFormatter.format(Date(entry.lastUpdateTime))
                    DetailParamRow("更新时间", updateTimeStr, mutedColor, textColor) { copyValue("更新时间", updateTimeStr) }
                }

                if (detailLoading) {
                    Text("正在读取签名、ABI 与组件信息…", color = mutedColor, fontSize = 12.sp)
                } else if (details != null) {
                    val abiStr = details.abis.joinToString(", ").ifEmpty { "无原生库 (Java/Kotlin)" }
                    DetailParamRow("原生架构", abiStr, mutedColor, textColor) { copyValue("原生架构", abiStr) }
                    if (details.installerPackage != null) {
                        DetailParamRow("安装来源", details.installerPackage, mutedColor, textColor) {
                            copyValue("安装来源", details.installerPackage)
                        }
                    }
                    val compStr = "Activity ${details.activitiesCount} · Service ${details.servicesCount} · " +
                        "Receiver ${details.receiversCount} · Provider ${details.providersCount}"
                    DetailParamRow("四大组件", compStr, mutedColor, textColor) { copyValue("四大组件", compStr) }

                    if (details.signatureSha1.isNotEmpty()) {
                        DetailParamRow("证书SHA1", details.signatureSha1, mutedColor, textColor, monospace = true) {
                            copyValue("证书SHA1", details.signatureSha1)
                        }
                    }
                    if (details.signatureSha256.isNotEmpty()) {
                        DetailParamRow("SHA256", details.signatureSha256, mutedColor, textColor, monospace = true) {
                            copyValue("证书SHA256", details.signatureSha256)
                        }
                    }
                    if (details.signatureMd5.isNotEmpty()) {
                        DetailParamRow("证书MD5", details.signatureMd5, mutedColor, textColor, monospace = true) {
                            copyValue("证书MD5", details.signatureMd5)
                        }
                    }
                    if (details.signatureSubject.isNotEmpty()) {
                        DetailParamRow("签名主体", details.signatureSubject, mutedColor, textColor) {
                            copyValue("签名主体", details.signatureSubject)
                        }
                    }
                    if (details.permissions.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showPermissions = !showPermissions }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("声明权限", color = mutedColor, fontSize = 12.sp, modifier = Modifier.width(64.dp))
                            Text(
                                text = "共 ${details.permissions.size} 项（点击${if (showPermissions) "收起" else "展开"}）",
                                color = primaryColor,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                        if (showPermissions) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(mutedColor.copy(alpha = 0.08f))
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                details.permissions.forEach { perm ->
                                    Text(
                                        text = perm,
                                        color = textColor,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { copyValue("权限", perm) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = primaryColor)
            }
        },
    )

    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            containerColor = appDialogSurface(),
            titleContentColor = textColor,
            textContentColor = textColor,
            title = { Text("卸载 ${entry.label}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("包名：${entry.packageName}\nUID：${entry.uid}", color = mutedColor, fontSize = 12.sp)
                    if (entry.isSystem) {
                        Text(
                            text = "注意：此应用为系统应用，将对当前用户 (User ${entry.userId}) 执行 PM 卸载。卸载核心系统服务可能导致异常。",
                            color = Color(0xFFE53935),
                            fontSize = 12.sp,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { keepDataOnUninstall = !keepDataOnUninstall },
                    ) {
                        Checkbox(
                            checked = keepDataOnUninstall,
                            onCheckedChange = { keepDataOnUninstall = it },
                            colors = CheckboxDefaults.colors(checkedColor = primaryColor),
                        )
                        Text("保留应用数据与缓存 (-k)", color = textColor, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (entry.isUpdatedSystem) {
                        TextButton(onClick = {
                            confirmUninstall = false
                            onUninstall(false, true)
                        }) {
                            Text("仅卸载更新", color = primaryColor)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { confirmUninstall = false }) {
                        Text("取消", color = mutedColor)
                    }
                    TextButton(onClick = {
                        confirmUninstall = false
                        onUninstall(keepDataOnUninstall, false)
                    }) {
                        Text("卸载", color = Color(0xFFE53935), fontWeight = FontWeight.SemiBold)
                    }
                }
            },
            dismissButton = null,
        )
    }

    if (confirmFakeUninstall) {
        AlertDialog(
            onDismissRequest = { confirmFakeUninstall = false },
            containerColor = appDialogSurface(),
            titleContentColor = textColor,
            textContentColor = textColor,
            title = { Text("伪卸载 ${entry.label}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "应用将从启动器、系统设置和包列表中消失，效果与卸载一致；应用数据完整保留，并备份安装包以便之后还原。",
                        color = textColor,
                        fontSize = 13.sp,
                    )
                    Text("包名：${entry.packageName}", color = mutedColor, fontSize = 12.sp)
                    if (entry.isSystem) {
                        Text(
                            "系统内置应用不支持伪卸载，请使用冻结功能。",
                            color = Color(0xFFE53935),
                            fontSize = 12.sp,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmFakeUninstall = false
                    onFakeUninstall()
                }) {
                    Text("伪卸载", color = Color(0xFF6A1B9A), fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmFakeUninstall = false }) { Text("取消", color = mutedColor) }
            },
        )
    }

    if (confirmClearData) {
        AlertDialog(
            onDismissRequest = { confirmClearData = false },
            containerColor = appDialogSurface(),
            titleContentColor = textColor,
            textContentColor = textColor,
            title = { Text("清除全部数据") },
            text = {
                Text(
                    "确定要清空「${entry.label}」的所有内部与外部数据、账号登录态及缓存吗？此操作不可恢复。",
                    color = textColor,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmClearData = false
                    onClearStorage(false)
                }) {
                    Text("确认清除", color = Color(0xFFE53935), fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearData = false }) {
                    Text("取消", color = mutedColor)
                }
            },
        )
    }
}

@Composable
private fun ActionChipBtn(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = tint.copy(alpha = 0.12f),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(4.dp))
            Text(label, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DetailParamRow(
    label: String,
    value: String,
    mutedColor: Color,
    textColor: Color,
    monospace: Boolean = false,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onCopy, onLongClick = onCopy)
            .padding(vertical = 1.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            color = mutedColor,
            fontSize = 12.sp,
            modifier = Modifier.width(64.dp),
        )
        Text(
            text = value,
            color = textColor,
            fontSize = if (monospace) 11.sp else 12.sp,
            fontFamily = if (monospace) FontFamily.Monospace else null,
            modifier = Modifier.weight(1f),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DetailPathRow(
    label: String,
    path: String,
    mutedColor: Color,
    textColor: Color,
    primaryColor: Color,
    onCopy: () -> Unit,
    onLocate: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onCopy, onLongClick = onCopy)
            .padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = mutedColor,
            fontSize = 12.sp,
            modifier = Modifier.width(64.dp),
        )
        Text(
            text = path,
            color = textColor,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(4.dp))
        Surface(
            onClick = onLocate,
            shape = RoundedCornerShape(6.dp),
            color = primaryColor.copy(alpha = 0.14f),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.FolderOpen, null, tint = primaryColor, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(2.dp))
                Text("定位", color = primaryColor, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}
