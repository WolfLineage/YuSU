package com.vorthas.yusu.ui.screen.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.vorthas.yusu.ui.component.material.ChromeEdge
import com.vorthas.yusu.ui.component.material.WallpaperChromeZone
import com.vorthas.yusu.ui.component.material.expressiveTopAppBarColors
import com.vorthas.yusu.ui.theme.LocalEnableBlur
import com.vorthas.yusu.ui.util.rememberBlurBackdrop
import com.vorthas.yusu.wallpaper.FolkWallpaperTokens
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import com.vorthas.yusu.R
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode
import com.vorthas.yusu.ui.navigation3.LocalNavigator
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold

/**
 * Bottom inset for the terminal: when the IME is up it covers the floating bottom
 * bar, so use max(bar space, keyboard) instead of adding them — otherwise a large
 * empty band appears between the toolbar and the keyboard.
 */
@Composable
private fun terminalBottomPadding(bottomPadding: Dp): Dp {
    val imeBottom = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val barBottom = if (bottomPadding == Dp.Unspecified) navBottom else bottomPadding
    return maxOf(barBottom, imeBottom)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalScreenMaterial(
    state: TerminalUiState,
    actions: TerminalActions,
    onResize: (Int, Int) -> Unit,
    bottomPadding: Dp = Dp.Unspecified,
    isVisible: Boolean = true,
) {
    val wpTokens = LocalFolkWallpaperTokens.current
    Scaffold(
        containerColor = if (wpTokens != null) Color.Transparent else MaterialTheme.colorScheme.surface,
        topBar = {
            WallpaperChromeZone(edge = ChromeEdge.Top) {
                LargeFlexibleTopAppBar(
                    title = { Text(stringResource(R.string.terminal)) },
                    navigationIcon = {
                        IconButton(onClick = actions.onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
                        }
                    },
                    actions = {
                        IconButton(onClick = actions.onClear) { Icon(Icons.Filled.Delete, null) }
                    },
                    colors = expressiveTopAppBarColors(),
                    windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                )
            }
        }
    ) { padding ->
        TerminalContent(
            state,
            actions,
            onResize,
            Modifier
                .padding(padding)
                .padding(bottom = terminalBottomPadding(bottomPadding)),
            isVisible,
        )
    }
}

@Composable
internal fun TerminalScreenMiuix(
    state: TerminalUiState,
    actions: TerminalActions,
    onResize: (Int, Int) -> Unit,
    bottomPadding: Dp = Dp.Unspecified,
    isVisible: Boolean = true,
) {
    val wpTokens = LocalFolkWallpaperTokens.current
    val enableBlur = LocalEnableBlur.current
    val backdrop = rememberBlurBackdrop(enableBlur)
    val actionTint = wpTokens?.chrome?.contentColor ?: MiuixTheme.colorScheme.onBackground

    MiuixScaffold(
        containerColor = if (wpTokens != null) Color.Transparent else MiuixTheme.colorScheme.surface,
        topBar = {
            WallpaperChromeZone(edge = ChromeEdge.Top) {
                GlassTopAppBar(
                    backdrop = backdrop,
                    progressiveBlur = true,
                    expandable = false,
                    backgroundAlpha = if (wpTokens != null) ({ 0f }) else ({ 1f }),
                    title = stringResource(R.string.terminal),
                    navigationIcon = {
                        IconButton(onClick = actions.onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回", tint = actionTint)
                        }
                    },
                    actions = {
                        IconButton(onClick = actions.onClear) {
                            Icon(Icons.Filled.Delete, contentDescription = "清空", tint = actionTint)
                        }
                    },
                )
            }
        },
        popupHost = {},
    ) { padding ->
        Box(modifier = if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
            TerminalContent(
                state,
                actions,
                onResize,
                Modifier
                    .padding(padding)
                    .padding(bottom = terminalBottomPadding(bottomPadding)),
                isVisible,
            )
        }
    }
}

@Composable
private fun TerminalContent(
    state: TerminalUiState,
    actions: TerminalActions,
    onResize: (Int, Int) -> Unit,
    modifier: Modifier,
    isVisible: Boolean = true,
) {
    val listState = rememberLazyListState()
    // Measured from the actual output viewport, not from the whole page: the session
    // chips and the toolbar also occupy height, so deriving rows from the page height
    // left the last PTY line behind the IME.
    var outputHeightPx by remember { mutableIntStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val rootView = LocalView.current
    val imeManager = LocalContext.current.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
    val showIme: () -> Unit = {
        focusRequester.requestFocus()
        keyboard?.show()
        runCatching { imeManager.showSoftInput(rootView, InputMethodManager.SHOW_FORCED) }
    }
    var confirmClose by remember { mutableStateOf<Long?>(null) }
    // A blinking block at the emulator's cursor position makes the current input
    // point visible instead of relying on the shell prompt alone.
    var cursorOn by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            cursorOn = !cursorOn
        }
    }
    val activeId = state.activeSessionId
    // The hidden field keeps a local draft of what has already been forwarded, so
    // candidate/composition snapshots are not re-sent. Hardware keys are consumed by
    // onKeyEvent and never reach the field; IME commits arrive via onValueChange.
    val drafts = remember { mutableStateMapOf<Long, String>() }
    val draft = activeId?.let { drafts[it] }.orEmpty()
    val setDraft: (String) -> Unit = { value -> activeId?.let { drafts[it] = value } }
    // One Enter can be reported by an IME as commitText("…\n"), KEYCODE_ENTER and
    // KeyboardActions.onSend. Only the IME-driven paths are debounced; the toolbar
    // button remains immediate.
    var lastImeEnterAt by remember { mutableLongStateOf(0L) }
    // commitText("...\n") can arrive together with KeyboardActions.onSend; debounce
    // only that path. Explicit IME Enter keys must always work (e.g. closing a
    // finished execution session).
    val enterFromCommit: () -> Unit = {
        val now = SystemClock.elapsedRealtime()
        if (now - lastImeEnterAt >= 200L) {
            lastImeEnterAt = now
            actions.onEnter()
        }
        setDraft("")
    }
    val enterDirect: () -> Unit = {
        actions.onEnter()
        setDraft("")
    }
    LaunchedEffect(isVisible) {
        if (!isVisible) keyboard?.hide()
    }
    LaunchedEffect(Unit) {
        TerminalCommandBus.focusRequests.collect { /* intentionally no auto IME */ }
    }
    val density = LocalDensity.current
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        // Convert sp to real pixels; using raw 18f/7.4f made the PTY believe it had a
        // ~170x150 screen, so full-screen apps such as top could not lay out correctly.
        val cellWidth = with(density) { 7.2.sp.toPx() }
        val cellHeight = with(density) { 18.sp.toPx() }
        val columns = with(density) { (maxWidth.toPx() / cellWidth).toInt() }.coerceIn(20, 240)
        // Size the PTY from the measured output viewport. The viewport itself already
        // shrinks when the IME opens (via terminalBottomPadding), so subtracting the
        // IME here as well used to make the PTY disagree with what was on screen.
        val rows = (if (outputHeightPx > 0) (outputHeightPx / cellHeight).toInt()
            else with(density) { (maxHeight.toPx() / cellHeight).toInt() }).coerceIn(4, 120)
        val imeBottom = WindowInsets.ime.asPaddingValues().calculateBottomPadding()
        LaunchedEffect(columns, rows, state.activeSessionId) { onResize(columns, rows) }

        // Jump straight to the newest line; an animated scroll can still be mid-flight
        // when the IME finishes its own animation, leaving a sliver of the last line
        // hidden behind the keyboard.
        LaunchedEffect(rows, state.frame.rows.size, imeBottom) {
            if (state.frame.rows.isNotEmpty()) listState.scrollToItem(state.frame.rows.lastIndex)
        }

        val wpTokens = LocalFolkWallpaperTokens.current
        val tabs = remember(state.sessionTabs, state.sessions) {
            if (state.sessionTabs.isNotEmpty()) {
                state.sessionTabs
            } else {
                state.sessions.map { id -> TerminalTabInfo(id = id) }
            }
        }
        val frameShape = RoundedCornerShape(14.dp)
        val frameBorderColor = wpTokens?.group?.contentColor?.copy(alpha = 0.10f)
            ?: toolTextColor().copy(alpha = 0.08f)
        val terminalBg = if (wpTokens != null) {
            Color(0xFF10151D).copy(
                alpha = (0.50f + 0.40f * wpTokens.group.alpha).coerceIn(0.50f, 0.90f),
            )
        } else {
            Color(0xFF121721)
        }

        Column(modifier = Modifier.fillMaxSize()) {
            // Invisible IME bridge: the terminal canvas itself handles taps, while this field
            // receives hardware/IME keystrokes. There is no separate visible input box.
            BasicTextField(
                value = draft,
                onValueChange = { new ->
                    // Forward only the delta from the local draft. An IME clipboard paste
                    // commits the whole clip at once, so all inserted characters must be
                    // sent; a candidate committed together with "\n" must NOT be sent
                    // twice (it was already forwarded while composing).
                    // Some IMEs commit CR, some LF, some both; treat either as Enter.
                    val hasEnter = new.any { it == '\n' || it == '\r' }
                    val committed = new.filter { it != '\n' && it != '\r' }
                    val delta = imeTextDelta(draft, committed)
                    repeat(delta.deleteCount) { actions.onType("\u007F") }
                    if (delta.insertText.isNotEmpty()) actions.onType(delta.insertText)
                    if (hasEnter) enterFromCommit() else setDraft(new)
                },
                modifier = Modifier
                    .size(1.dp)
                    .alpha(0f)
                    .focusRequester(focusRequester)
                    .onKeyEvent { event ->
                        val native = event.nativeKeyEvent
                        when (native.keyCode) {
                            android.view.KeyEvent.KEYCODE_ENTER,
                            android.view.KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                enterDirect(); true
                            }
                            android.view.KeyEvent.KEYCODE_DEL -> { actions.onType("\u007F"); true }
                            android.view.KeyEvent.KEYCODE_TAB -> { actions.onType("\t"); true }
                            android.view.KeyEvent.KEYCODE_ESCAPE -> { actions.onType("\u001B"); true }
                            android.view.KeyEvent.KEYCODE_DPAD_UP -> { actions.onType("\u001B[A"); true }
                            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { actions.onType("\u001B[B"); true }
                            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> { actions.onType("\u001B[D"); true }
                            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> { actions.onType("\u001B[C"); true }
                            else -> {
                                val unicode = native.unicodeChar
                                if (unicode != 0 && native.metaState and
                                    (android.view.KeyEvent.META_CTRL_ON or
                                        android.view.KeyEvent.META_ALT_ON or
                                        android.view.KeyEvent.META_META_ON) == 0
                                ) {
                                    val ch = unicode.toChar()
                                    actions.onType(ch.toString())
                                    // Mirroring the char into the draft makes the
                                    // subsequent TextField onValueChange a no-op diff.
                                    setDraft(draft + ch)
                                    true
                                } else {
                                    false
                                }
                            }
                        }
                    },
                singleLine = false,
                textStyle = TextStyle(color = Color.Transparent),
                keyboardOptions = KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Ascii,
                    // Default gives IMEs a normal Enter/newline key. Send/Done is
                    // greyed out by some IMEs (e.g. WeType) when the draft is empty.
                    imeAction = ImeAction.Default,
                    autoCorrectEnabled = false,
                ),
                keyboardActions = KeyboardActions(
                    onSend = { enterDirect() },
                    onDone = { enterDirect() },
                    onGo = { enterDirect() },
                    onSearch = { enterDirect() },
                ),
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .clip(frameShape)
                    .border(BorderStroke(0.8.dp, frameBorderColor), frameShape),
            ) {
                BrowserTerminalTabBar(
                    tabs = tabs,
                    activeSessionId = state.activeSessionId,
                    wpTokens = wpTokens,
                    terminalBg = terminalBg,
                    onSelectTab = actions.onSwitchSession,
                    onCloseTab = { tab ->
                        if (tab.finished) {
                            actions.onCloseSession(tab.id)
                        } else {
                            confirmClose = tab.id
                        }
                    },
                    onNewTab = actions.onNewSession,
                )

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .onSizeChanged { outputHeightPx = it.height }
                        .background(terminalBg)
                        .pointerInput(Unit) {
                            detectTapGestures { showIme() }
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    itemsIndexed(state.frame.rows) { rowIndex, cells ->
                        Text(
                            text = renderCells(
                                cells = cells,
                                defaultFg = Color(0xFFDCEBFA),
                                cursorCol = if (rowIndex == state.frame.cursorRow) state.frame.cursorCol else null,
                                cursorOn = cursorOn,
                            ),
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                            ),
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }

            TerminalShortcutBar(
                wpTokens = wpTokens,
                onShowIme = showIme,
                onEnter = { actions.onEnter(); setDraft("") },
                onCopy = actions.onCopyOutput,
                onPaste = actions.onPaste,
                onControl = actions.onControl,
            )

            confirmClose?.let { id ->
                val dialogBg = wpTokens?.overlay?.fill
                    ?: when (LocalUiMode.current) {
                        UiMode.Miuix -> MiuixTheme.colorScheme.surfaceContainer
                        UiMode.Material -> MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                val dialogText = wpTokens?.overlay?.contentColor ?: toolTextColor()
                val dialogMuted = wpTokens?.overlay?.supportingColor ?: toolMutedColor()
                AlertDialog(
                    onDismissRequest = { confirmClose = null },
                    containerColor = dialogBg,
                    titleContentColor = dialogText,
                    textContentColor = dialogMuted,
                    title = { Text("关闭会话") },
                    text = { Text("将终止「会话 $id」及其正在运行的子进程。") },
                    confirmButton = {
                        TextButton(onClick = {
                            actions.onCloseSession(id)
                            confirmClose = null
                        }) { Text("关闭", color = toolAccentColor()) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmClose = null }) { Text("取消", color = dialogMuted) }
                    },
                )
            }
        }
    }
}

@Composable
private fun BrowserTerminalTabBar(
    tabs: List<TerminalTabInfo>,
    activeSessionId: Long?,
    wpTokens: FolkWallpaperTokens?,
    terminalBg: Color,
    onSelectTab: (Long) -> Unit,
    onCloseTab: (TerminalTabInfo) -> Unit,
    onNewTab: () -> Unit,
) {
    val uiMode = LocalUiMode.current
    val stripBg = wpTokens?.group?.fill
        ?: when (uiMode) {
            UiMode.Miuix -> MiuixTheme.colorScheme.surfaceContainer
            UiMode.Material -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
    val activeTabBg = wpTokens?.selection?.fill ?: terminalBg
    val activeTextColor = wpTokens?.selection?.contentColor ?: Color(0xFFEAF2FC)
    val activeIconColor = if (wpTokens != null) activeTextColor else Color(0xFF64B5F6)
    val inactiveTextColor = wpTokens?.group?.supportingColor ?: toolMutedColor()
    val dividerColor = (wpTokens?.group?.contentColor ?: toolTextColor()).copy(alpha = 0.14f)
    val tabShape = RoundedCornerShape(topStart = 10.dp, topEnd = 10.dp)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .background(stripBg)
            .padding(start = 6.dp, end = 6.dp, top = 5.dp),
    ) {
        // Reserve 28.dp ("+" button) + 4.dp spacer + 2.dp rounding slack = 34.dp.
        // Sizing each tab to at most (available - 2.dp) / 2 (capped at 136.dp) guarantees
        // at least 2 full tabs and their close "x" buttons are completely visible in portrait
        // without scrolling, while leaving a peek of any 3rd+ tab to signal horizontal scroll.
        val availableForTabs = (maxWidth - 34.dp).coerceAtLeast(160.dp)
        val tabMaxWidth = ((availableForTabs - 2.dp) / 2).coerceIn(84.dp, 136.dp)
        val tabMinWidth = minOf(90.dp, tabMaxWidth)
        val tabScrollState = rememberScrollState()
        val prevTabCount = remember { mutableIntStateOf(tabs.size) }
        LaunchedEffect(tabs.size, activeSessionId) {
            if (tabs.size > prevTabCount.intValue && tabs.size > 2 && tabs.lastOrNull()?.id == activeSessionId) {
                tabScrollState.animateScrollTo(tabScrollState.maxValue)
            }
            prevTabCount.intValue = tabs.size
        }

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.Bottom,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .fillMaxHeight()
                    .horizontalScroll(tabScrollState),
                verticalAlignment = Alignment.Bottom,
            ) {
                tabs.forEachIndexed { index, tab ->
                    val isActive = tab.id == activeSessionId
                    val nextIsActive = tabs.getOrNull(index + 1)?.id == activeSessionId

                    Row(
                        modifier = Modifier
                            .widthIn(min = tabMinWidth, max = tabMaxWidth)
                            .fillMaxHeight()
                            .clip(tabShape)
                            .background(if (isActive) activeTabBg else Color.Transparent)
                            .clickable { onSelectTab(tab.id) }
                            .padding(start = 8.dp, end = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = null,
                            tint = when {
                                tab.finished -> (if (isActive) activeTextColor else inactiveTextColor).copy(alpha = 0.48f)
                                isActive -> activeIconColor
                                else -> inactiveTextColor
                            },
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = if (tab.finished) "会话 ${tab.id} · 结束" else "会话 ${tab.id}",
                            color = if (isActive) activeTextColor else inactiveTextColor,
                            fontSize = 12.sp,
                            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isActive) activeTextColor.copy(alpha = 0.12f)
                                    else Color.Transparent
                                )
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { onCloseTab(tab) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "关闭会话 ${tab.id}",
                                tint = (if (isActive) activeTextColor else inactiveTextColor).copy(
                                    alpha = if (isActive) 0.9f else 0.72f
                                ),
                                modifier = Modifier.size(13.dp),
                            )
                        }
                    }

                    // Browser-style subtle separator only between two unselected tabs
                    if (!isActive && !nextIsActive && index < tabs.lastIndex) {
                        Box(
                            modifier = Modifier
                                .padding(bottom = 8.dp)
                                .width(1.dp)
                                .height(15.dp)
                                .background(dividerColor),
                        )
                    } else if (index < tabs.lastIndex) {
                        Spacer(modifier = Modifier.width(2.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.width(4.dp))
            Box(
                modifier = Modifier
                    .padding(bottom = 3.dp)
                    .size(28.dp)
                    .clip(CircleShape)
                    .background((wpTokens?.group?.contentColor ?: toolTextColor()).copy(alpha = 0.08f))
                    .clickable { onNewTab() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "新建会话",
                    tint = wpTokens?.group?.contentColor ?: toolTextColor(),
                    modifier = Modifier.size(17.dp),
                )
            }
        }
    }
}

@Composable
private fun TerminalShortcutBar(
    wpTokens: FolkWallpaperTokens?,
    onShowIme: () -> Unit,
    onEnter: () -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onControl: (String) -> Unit,
) {
    val uiMode = LocalUiMode.current
    val keyBg = wpTokens?.group?.fill
        ?: when (uiMode) {
            UiMode.Miuix -> MiuixTheme.colorScheme.surfaceContainer
            UiMode.Material -> MaterialTheme.colorScheme.surfaceContainerHigh
        }
    val keyFg = wpTokens?.group?.contentColor ?: toolTextColor()
    val enterLabel = stringResource(R.string.term_enter)
    val ctrlCLabel = stringResource(R.string.term_ctrl_c)
    val escLabel = stringResource(R.string.term_esc)
    val tabLabel = stringResource(R.string.term_tab)

    val shortcuts = listOf<Pair<String, () -> Unit>>(
        "键盘" to onShowIme,
        enterLabel to onEnter,
        "复制" to onCopy,
        "粘贴" to onPaste,
        ctrlCLabel to { onControl("\u0003") },
        "^D" to { onControl("\u0004") },
        escLabel to { onControl("\u001B") },
        tabLabel to { onControl("\t") },
        "Home" to { onControl("\u001B[H") },
        "End" to { onControl("\u001B[F") },
        "↑" to { onControl("\u001B[A") },
        "↓" to { onControl("\u001B[B") },
        "←" to { onControl("\u001B[D") },
        "→" to { onControl("\u001B[C") },
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        shortcuts.forEach { (label, action) ->
            Surface(
                onClick = action,
                shape = RoundedCornerShape(8.dp),
                color = keyBg,
                contentColor = keyFg,
            ) {
                Box(
                    modifier = Modifier
                        .height(30.dp)
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = keyFg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun toolAccentColor(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.primary
    UiMode.Material -> MaterialTheme.colorScheme.primary
}

@Composable
private fun toolMutedColor(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.onBackground.copy(alpha = 0.7f)
    UiMode.Material -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun toolTextColor(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.onBackground
    UiMode.Material -> MaterialTheme.colorScheme.onSurface
}

@Composable
private fun renderCells(
    cells: List<TerminalCell>,
    defaultFg: Color,
    cursorCol: Int? = null,
    cursorOn: Boolean = true,
): AnnotatedString = buildAnnotatedString {
    cells.forEachIndexed { index, cell ->
        val isCursor = cursorOn && index == cursorCol
        val baseFg = cell.fg?.let { Color(it) } ?: defaultFg
        val fg = if (isCursor) Color(0xFF102238)
            else if (cell.reverse) (cell.bg?.let { Color(it) } ?: Color.Black) else baseFg
        val bg = if (isCursor) Color(0xFFDCEBFA)
            else if (cell.reverse) baseFg else (cell.bg?.let { Color(it) } ?: Color.Transparent)
        withStyle(
            SpanStyle(
                color = fg,
                background = bg,
                fontWeight = if (cell.bold) FontWeight.Bold else FontWeight.Normal,
            )
        ) { append(if (isCursor) ' ' else cell.char) }
    }
    if (cursorOn && cursorCol != null && cursorCol >= cells.size) {
        withStyle(SpanStyle(color = Color(0xFF102238), background = Color(0xFFDCEBFA))) { append('█') }
    }
}

@Composable
fun TerminalPage(
    startPath: String? = null,
    initialCommand: String? = null,
    bottomPadding: Dp = Dp.Unspecified,
    isVisible: Boolean = true,
) {
    val navigator = LocalNavigator.current
    val uiMode = LocalUiMode.current
    val context = LocalContext.current
    val viewModel = viewModel<TerminalViewModel>(key = "terminal-${startPath.orEmpty()}-${initialCommand.orEmpty()}")
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(startPath, initialCommand) { viewModel.connect(startPath, initialCommand) }
    LaunchedEffect(Unit) {
        TerminalCommandBus.commands.collect { command ->
            viewModel.runCommand(command)
        }
    }
    LaunchedEffect(Unit) {
        TerminalCommandBus.executionClosed.collect {
            navigator.pop()
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.messageShown()
        }
    }

    val actions = TerminalActions(
        onBack = { navigator.pop() },
        onType = viewModel::type,
        onEnter = viewModel::enter,
        onControl = viewModel::control,
        onClear = viewModel::clear,
        onNewSession = viewModel::newSession,
        onCloseSession = viewModel::closeSession,
        onSwitchSession = viewModel::switchSession,
        onCopyOutput = {
            val text = state.frame.rows.joinToString("\n") { row ->
                row.joinToString("") { cell -> cell.char.toString() }
            }
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("terminal", text.takeLast(200000)))
            Toast.makeText(context, "已复制终端输出", Toast.LENGTH_SHORT).show()
        },
        onPaste = {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.take(131072)?.let { viewModel.type(it) }
        },
        onMessageShown = viewModel::messageShown,
    )

    when (uiMode) {
        UiMode.Miuix -> TerminalScreenMiuix(state, actions, viewModel::resize, bottomPadding, isVisible)
        UiMode.Material -> TerminalScreenMaterial(state, actions, viewModel::resize, bottomPadding, isVisible)
    }
}
