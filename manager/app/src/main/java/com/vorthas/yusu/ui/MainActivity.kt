package com.vorthas.yusu.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults.flingBehavior
import androidx.compose.foundation.pager.PagerDefaults.pageNestedScrollConnection
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vorthas.yusu.Natives
import com.vorthas.yusu.R
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.data.repository.applyUsbDebuggingPreference
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.media.MediaFeedback
import com.vorthas.yusu.media.SoundEffectManager
import com.vorthas.yusu.ui.component.bottombar.BottomBar
import com.vorthas.yusu.ui.component.bottombar.MainPagerState
import com.vorthas.yusu.ui.component.bottombar.NavigationBadgeState
import com.vorthas.yusu.ui.component.bottombar.NavigationRailMaterial
import com.vorthas.yusu.ui.component.bottombar.NavigationRailMiuix
import com.vorthas.yusu.ui.component.bottombar.WithMiuixPageRailInsets
import com.vorthas.yusu.ui.component.bottombar.rememberMainPagerState
import com.vorthas.yusu.ui.component.bottombar.rememberMaterialNavigationRailState
import com.vorthas.yusu.ui.component.bottombar.rememberMiuixNavigationRailState
import com.vorthas.yusu.ui.component.bottombar.useNavigationRail
import com.vorthas.yusu.ui.component.dialog.GlassModalFocusHost
import com.vorthas.yusu.ui.component.miuix.GlassMenuHost
import com.vorthas.yusu.ui.component.miuix.GlassSearchRoute
import com.vorthas.yusu.ui.component.rememberThemeImportRequest
import com.vorthas.yusu.ui.navigation3.IntentDispatcher
import com.vorthas.yusu.ui.navigation3.LocalNavigator
import com.vorthas.yusu.ui.navigation3.Navigator
import com.vorthas.yusu.ui.navigation3.Route
import com.vorthas.yusu.ui.navigation3.rememberNavigator
import com.vorthas.yusu.ui.navigation3.wallpaperPageFor
import com.vorthas.yusu.ui.navigation3.wallpaperPageForMainIndex
import com.vorthas.yusu.ui.screen.about.AboutScreen
import com.vorthas.yusu.ui.screen.appprofile.AppProfileScreen
import com.vorthas.yusu.ui.screen.colorpalette.ColorPaletteScreen
import com.vorthas.yusu.ui.screen.executemoduleaction.ExecuteModuleActionScreen
import com.vorthas.yusu.ui.screen.filemanager.FileManagerScreen
import com.vorthas.yusu.ui.screen.flash.FlashScreen
import com.vorthas.yusu.ui.screen.home.HomePager
import com.vorthas.yusu.ui.screen.home.LocalHomeLayoutStyle
import com.vorthas.yusu.ui.screen.install.InstallScreen
import com.vorthas.yusu.ui.screen.installedapps.InstalledAppsScreen
import com.vorthas.yusu.ui.screen.module.ModulePager
import com.vorthas.yusu.ui.screen.modulerepo.ModuleRepoDetailScreen
import com.vorthas.yusu.ui.screen.modulerepo.ModuleRepoScreen
import com.vorthas.yusu.ui.screen.scriptrun.ScriptRunScreen
import com.vorthas.yusu.ui.screen.settings.SettingPager
import com.vorthas.yusu.ui.screen.sulog.SulogScreen
import com.vorthas.yusu.ui.screen.susfs.SusfsScreen
import com.vorthas.yusu.ui.screen.superuser.SuperUserPager
import com.vorthas.yusu.ui.screen.terminal.TerminalPage
import com.vorthas.yusu.ui.screen.template.AppProfileTemplateScreen
import com.vorthas.yusu.ui.screen.templateeditor.TemplateEditorScreen
import com.vorthas.yusu.ui.screen.texteditor.TextEditorPage
import com.vorthas.yusu.ui.screen.themestore.MyThemesScreen
import com.vorthas.yusu.ui.screen.themestore.ThemeStoreScreen
import com.vorthas.yusu.ui.screen.wallpaper.WallpaperGalleryScreen
import com.vorthas.yusu.ui.screen.wallpaper.WallpaperScreen
import com.vorthas.yusu.ui.theme.KernelSUTheme
import com.vorthas.yusu.ui.theme.LocalColorMode
import com.vorthas.yusu.ui.theme.LocalEnableBlur
import com.vorthas.yusu.ui.theme.LocalEnableFloatingBottomBar
import com.vorthas.yusu.ui.theme.LocalEnableFloatingBottomBarBlur
import com.vorthas.yusu.ui.theme.LocalEnableNavigationBadge
import com.vorthas.yusu.ui.theme.LocalModuleDescriptionMaxLines
import com.vorthas.yusu.ui.theme.ThemeController
import com.vorthas.yusu.ui.util.LocalPageBackdrop
import com.vorthas.yusu.ui.util.getSuperuserCount
import com.vorthas.yusu.ui.util.install
import com.vorthas.yusu.ui.util.rememberBlurBackdrop
import com.vorthas.yusu.ui.util.rememberContentReady
import com.vorthas.yusu.ui.viewmodel.MainActivityViewModel
import com.vorthas.yusu.ui.viewmodel.MainPagerConfig
import com.vorthas.yusu.ui.viewmodel.ModuleViewModel
import com.vorthas.yusu.ui.viewmodel.SuperUserViewModel
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import com.vorthas.yusu.wallpaper.LocalWallpaperPage
import com.vorthas.yusu.wallpaper.ThemeLanguage
import com.vorthas.yusu.wallpaper.WallpaperBackgroundLayer
import com.vorthas.yusu.wallpaper.isVideoWallpaperActive
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PagerGestureNestedScrollConnection
import top.yukonga.miuix.kmp.utils.PagerInterceptionMode
import top.yukonga.miuix.kmp.utils.PagerNavigationSpringSpec
import top.yukonga.miuix.kmp.utils.pagerGestureOverride

class MainActivity : ComponentActivity() {

    private val intentChannel = Channel<Intent>(capacity = Channel.BUFFERED)
    private var contentReady = false
    /** Set while composed; hands a picked file Uri back to the calling app. */
    private var pickResultSender: ((String?) -> Unit)? = null
    private var splashStartedAt = 0L
    // External file opens skip the decorative splash delay so the jump feels instant.
    private var splashAnimationDurationMs = 500L

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(ThemeLanguage.wrap(newBase))
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev?.action == MotionEvent.ACTION_UP) {
            MediaFeedback.touch(this)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onStop() {
        SoundEffectManager.release()
        super.onStop()
    }

    @SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        splashStartedAt = SystemClock.uptimeMillis()
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            SoundEffectManager.playStartup(this)
        }
        // Opening a file from another app should land immediately, not wait out the splash.
        if (intent?.action == Intent.ACTION_VIEW ||
            intent?.action == Intent.ACTION_INSTALL_PACKAGE ||
            intent?.action == Intent.ACTION_GET_CONTENT ||
            intent?.action == Intent.ACTION_OPEN_DOCUMENT ||
            intent?.action == Intent.ACTION_PICK
        ) {
            splashAnimationDurationMs = 0L
        }
        // The switch defaults to off; enforce it once the manager is opened so the
        // default also applies on devices where the boot receiver is disabled.
        lifecycleScope.launch(Dispatchers.IO) { applyUsbDebuggingPreference() }
        splashScreen.setKeepOnScreenCondition {
            !contentReady || SystemClock.uptimeMillis() - splashStartedAt < splashAnimationDurationMs
        }

        val isManager = Natives.isManager
        if (isManager && Natives.kernelUAPIVersion == Natives.managerUAPIVersion) install()

        if (savedInstanceState == null) intent?.let { intentChannel.trySend(it) }

        setContent {
            val viewModel = viewModel<MainActivityViewModel>()
            val moduleViewModel = viewModel<ModuleViewModel>()
            // Upload picker mode: hand the selected file back to the calling app.
            // StartPick is dispatched through IntentDispatcher (covers cold + warm start).
            pickResultSender = { path ->
                if (path == null) {
                    // User backed out of the picker.
                    setResult(android.app.Activity.RESULT_CANCELED)
                    viewModel.endPick()
                    finish()
                } else {
                    // Stage into our cache so the caller can read the content Uri.
                    // Keep the ORIGINAL file name (a fixed "picked" name loses the
                    // source identity and shows up as "picked.1" in WeChat/QQ).
                    val staged = runCatching {
                        val source = java.io.File(path)
                        val dir = java.io.File(cacheDir, "pick").apply { mkdirs() }
                        dir.listFiles()?.forEach { it.delete() }
                        val target = java.io.File(dir, source.name)
                        com.vorthas.yusu.data.filemanager.FileManagerRepository.openStream(path).use { input ->
                            target.outputStream().use { output -> input.copyTo(output) }
                        }
                        target
                    }.getOrNull()
                    val uri = staged?.let {
                        runCatching {
                            androidx.core.content.FileProvider.getUriForFile(
                                this@MainActivity, "${packageName}.fileprovider", it
                            )
                        }.getOrNull()
                    }
                    if (uri != null) {
                        setResult(
                            android.app.Activity.RESULT_OK,
                            Intent().setDataAndType(
                                uri,
                                contentResolver.getType(uri) ?: "application/octet-stream",
                            )
                                .putExtra("yusu_source_path", path)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        )
                        viewModel.endPick()
                        finish()
                    } else {
                        Toast.makeText(this@MainActivity, R.string.open_failed, Toast.LENGTH_SHORT).show()
                    }
                }
            }
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val selectedMainPage by viewModel.selectedMainPage.collectAsStateWithLifecycle()
            val settingsRepo = remember { SettingsRepositoryImpl() }
            var themePrefsVersion by remember { mutableIntStateOf(0) }
            var homeLayoutStyle by remember { mutableStateOf(settingsRepo.homeLayoutStyle) }
            DisposableEffect(Unit) {
                val prefs = ksuApp.getSharedPreferences("settings", Context.MODE_PRIVATE)
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    when (key) {
                        null,
                        "color_mode",
                        "miuix_monet",
                        "key_color",
                        "color_style",
                        "color_spec",
                        "use_system_dynamic_color",
                        "color_generation_mode",
                        "color_contrast",
                        -> themePrefsVersion++
                    }
                    if (key == null || key == "home_layout_style") {
                        homeLayoutStyle = settingsRepo.homeLayoutStyle
                    }
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            }
            val appSettings = remember(uiState.appSettings, themePrefsVersion) {
                ThemeController.getAppSettings()
            }
            val uiMode = uiState.uiMode
            val darkMode = appSettings.colorMode.isDark || (appSettings.colorMode.isSystem && isSystemInDarkTheme())

            DisposableEffect(darkMode) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    ) { darkMode },
                    navigationBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    ) { darkMode },
                )
                window.isNavigationBarContrastEnforced = false
                onDispose { }
            }

            val navigator = rememberNavigator(Route.Main)
            val wallpaperPage = wallpaperPageFor(
                navigator.backStack,
                wallpaperPageForMainIndex(selectedMainPage),
            )
            val context = LocalContext.current
            val resources = LocalResources.current
            val uriHandler = LocalUriHandler.current
            val systemDensity = LocalDensity.current
            val density = remember(systemDensity, uiState.pageScale) {
                Density(systemDensity.density * uiState.pageScale, systemDensity.fontScale)
            }

            CompositionLocalProvider(
                LocalUriHandler provides object : UriHandler {
                    override fun openUri(uri: String) {
                        try {
                            uriHandler.openUri(uri)
                        } catch (_: IllegalArgumentException) {
                            Toast.makeText(context, R.string.external_link_open_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                LocalNavigator provides navigator,
                LocalActivityViewModel provides viewModel,
                LocalPickResult provides { path -> pickResultSender?.invoke(path) },
                LocalDensity provides density,
                LocalColorMode provides appSettings.colorMode.value,
                LocalEnableBlur provides uiState.enableBlur,
                LocalEnableFloatingBottomBar provides uiState.enableFloatingBottomBar,
                LocalEnableFloatingBottomBarBlur provides uiState.enableFloatingBottomBarBlur,
                LocalEnableNavigationBadge provides uiState.enableNavigationBadge,
                LocalModuleDescriptionMaxLines provides uiState.moduleDescriptionMaxLines,
                LocalHomeLayoutStyle provides homeLayoutStyle,
                LocalWallpaperPage provides wallpaperPage,
                LocalUiMode provides uiMode,
            ) {
                KernelSUTheme(appSettings = appSettings, uiMode = uiMode) {
                    if (uiState.enableFileManager) {
                        com.vorthas.yusu.ui.component.AllFilesAccessGate()
                    }
                    val importTheme = rememberThemeImportRequest { result ->
                        val message = resources.getString(
                            if (result.isSuccess) R.string.wallpaper_import_success else R.string.wallpaper_import_failed
                        ) + (result.exceptionOrNull()?.message?.let { ": $it" } ?: "")
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                    val swipeDismiss = if (uiState.enableSwipeDismiss) {
                        if (LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl) {
                            NavSwipeDirection.RightToLeft
                        } else {
                            NavSwipeDirection.LeftToRight
                        }
                    } else {
                        NavSwipeDirection.None
                    }
                    val flashRoute = navigator.current() as? Route.Flash
                    var flashBackEnabled by remember(flashRoute) { mutableStateOf(false) }
                    val scriptRunRoute = navigator.current() as? Route.ScriptRun
                    var scriptRunBackEnabled by remember(scriptRunRoute) { mutableStateOf(true) }
                    // Read here, not inside the NavDisplay builder: NavDisplay only rebuilds its entries
                    // (and their swipeDismiss) when the builder lambda changes, so it must capture the value.
                    val scriptRunSwipeDismiss = if (scriptRunBackEnabled) swipeDismiss else NavSwipeDirection.None

                    val wallpaperActive = LocalFolkWallpaperTokens.current != null
                    val videoWallpaperActive = isVideoWallpaperActive()
                    val fallbackSurface = when (uiMode) {
                        UiMode.Material -> MaterialTheme.colorScheme.surfaceContainer
                        UiMode.Miuix -> MiuixTheme.colorScheme.surface
                    }
                    val mainEntryHost: @Composable (Route) -> Unit = { key ->
                        GlassSearchRoute(active = navigator.current() == key) {
                            val body = @Composable {
                                MainScreen(
                                    initialPage = selectedMainPage,
                                    moduleViewModel = moduleViewModel,
                                    pagerInterceptionMode = uiState.pagerInterceptionMode,
                                    onPageChanged = viewModel::setSelectedMainPage,
                                    enableFileManager = uiState.enableFileManager,
                                    enableTerminal = uiState.enableTerminal,
                                )
                            }
                            if (wallpaperActive && videoWallpaperActive) {
                                val isTop = navigator.current() == key
                                Box(Modifier.fillMaxSize().graphicsLayer { alpha = if (isTop) 1f else 0f }) {
                                    body()
                                }
                            } else {
                                body()
                            }
                        }
                    }
                    val secondaryEntryHost: @Composable (Route, @Composable () -> Unit) -> Unit = { key, body ->
                        NavEntryBackdrop(
                            route = key,
                            fallbackPage = wallpaperPage,
                            wallpaperActive = wallpaperActive,
                            videoWallpaperActive = videoWallpaperActive,
                            isTop = navigator.current() == key,
                            fallbackColor = fallbackSurface,
                            content = body,
                        )
                    }

                    val navDisplay = @Composable {
                        NavDisplay(
                            backStack = navigator.backStack,
                            effects = NavDisplayEffects(cornerClipRadius = rememberNavSystemCornerRadius()),
                            onBack = {
                                when (val top = navigator.current()) {
                                    is Route.TemplateEditor -> {
                                        if (!top.readOnly) {
                                            navigator.setResult("template_edit", true)
                                        } else {
                                            navigator.pop()
                                        }
                                    }

                                    else -> navigator.pop()
                                }
                            }) {
                            entry<Route.Main>(swipeDismiss = swipeDismiss) { mainEntryHost(it) }
                            entry<Route.About>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.About) { AboutScreen() } }
                            entry<Route.Sulog>(swipeDismiss = swipeDismiss) { key ->
                                GlassSearchRoute(active = navigator.current() == key) {
                                    secondaryEntryHost(key) { SulogScreen() }
                                }
                            }
                            entry<Route.Susfs>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.Susfs) { SusfsScreen() } }
                            entry<Route.ColorPalette>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.ColorPalette) { ColorPaletteScreen() } }
                            entry<Route.ThemeStore>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.ThemeStore) { ThemeStoreScreen() } }
                            entry<Route.MyThemes>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.MyThemes) { MyThemesScreen() } }
                            entry<Route.Wallpaper>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.Wallpaper) { WallpaperScreen() } }
                            entry<Route.WallpaperGallery>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.WallpaperGallery) { WallpaperGalleryScreen() } }
                            entry<Route.AppProfileTemplate>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.AppProfileTemplate) { AppProfileTemplateScreen() } }
                            entry<Route.TemplateEditor>(swipeDismiss = swipeDismiss) { key -> secondaryEntryHost(key) { TemplateEditorScreen(key.template, key.readOnly) } }
                            entry<Route.AppProfile>(swipeDismiss = swipeDismiss) { key -> secondaryEntryHost(key) { AppProfileScreen(key.uid) } }
                            entry<Route.ModuleRepo>(swipeDismiss = swipeDismiss) { key ->
                                GlassSearchRoute(active = navigator.current() == key) {
                                    secondaryEntryHost(key) { ModuleRepoScreen(moduleViewModel) }
                                }
                            }
                            entry<Route.ModuleRepoDetail>(swipeDismiss = swipeDismiss) { key ->
                                secondaryEntryHost(key) {
                                    ModuleRepoDetailScreen(
                                        key.module,
                                        moduleViewModel
                                    )
                                }
                            }
                            entry<Route.Install>(swipeDismiss = swipeDismiss) { secondaryEntryHost(Route.Install) { InstallScreen() } }
                            entry<Route.Flash>(swipeDismiss = if (flashBackEnabled) swipeDismiss else NavSwipeDirection.None) { key ->
                                secondaryEntryHost(key) {
                                    FlashScreen(
                                        key.flashIt,
                                        onBackEnabledChange = { enabled ->
                                            if (navigator.current() == key) flashBackEnabled = enabled
                                        },
                                        onModuleFlashFinished = {
                                            moduleViewModel.markNeedRefresh()
                                            moduleViewModel.fetchModuleList()
                                        },
                                    )
                                }
                            }
                            entry<Route.ExecuteModuleAction>(swipeDismiss = swipeDismiss) { key ->
                                secondaryEntryHost(key) {
                                    ExecuteModuleActionScreen(
                                        key.moduleId,
                                        key.fromShortcut
                                    )
                                }
                            }
                            entry<Route.ScriptRun>(swipeDismiss = scriptRunSwipeDismiss) { key ->
                                secondaryEntryHost(key) {
                                    ScriptRunScreen(
                                        key.arg,
                                        onBackEnabledChange = { enabled ->
                                            if (navigator.current() == key) scriptRunBackEnabled = enabled
                                        },
                                    )
                                }
                            }
                            entry<Route.FileManager>(swipeDismiss = swipeDismiss) { key ->
                                secondaryEntryHost(key) {
                                    if (uiState.enableFileManager) {
                                        FileManagerScreen(
                                            initialPath = key.initialPath,
                                            requestId = key.requestId,
                                            onRunScript = { command ->
                                                navigator.push(Route.Terminal(initialCommand = command))
                                            },
                                        )
                                    } else {
                                        DisabledFeaturePage()
                                    }
                                }
                            }
                            entry<Route.InstalledApps>(swipeDismiss = swipeDismiss) { key ->
                                secondaryEntryHost(key) {
                                    if (uiState.enableFileManager) {
                                        InstalledAppsScreen(key.targetDir)
                                    } else {
                                        DisabledFeaturePage()
                                    }
                                }
                            }
                            entry<Route.Terminal>(swipeDismiss = swipeDismiss) { key ->
                                secondaryEntryHost(key) {
                                    if (uiState.enableFileManager) {
                                        TerminalPage(startPath = key.path, initialCommand = key.initialCommand)
                                    } else {
                                        DisabledFeaturePage()
                                    }
                                }
                            }
                            entry<Route.TextEditor>(swipeDismiss = NavSwipeDirection.None) { key ->
                                secondaryEntryHost(key) {
                                    if (uiState.enableFileManager) {
                                        TextEditorPage(key.path, key.openAs, key.displayName)
                                    } else {
                                        DisabledFeaturePage()
                                    }
                                }
                            }
                            entry<Route.Home>(swipeDismiss = swipeDismiss) { mainEntryHost(it) }
                            entry<Route.SuperUser>(swipeDismiss = swipeDismiss) { mainEntryHost(it) }
                            entry<Route.Module>(swipeDismiss = swipeDismiss) { mainEntryHost(it) }
                            entry<Route.Settings>(swipeDismiss = swipeDismiss) { mainEntryHost(it) }
                        }
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        if (wallpaperActive && videoWallpaperActive) {
                            WallpaperBackgroundLayer()
                        }
                        when (uiMode) {
                            UiMode.Material -> androidx.compose.material3.Scaffold(
                                containerColor = if (wallpaperActive) {
                                    Color.Transparent
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainer
                                }
                            ) {
                                IntentDispatcher(intentChannel = intentChannel, onThemeFile = importTheme)
                                navDisplay()
                            }

                            UiMode.Miuix -> {
                                val pageBackdrop = rememberBlurBackdrop(uiState.enableBlur)
                                Scaffold(
                                    containerColor = if (wallpaperActive) {
                                        Color.Transparent
                                    } else {
                                        MiuixTheme.colorScheme.surface
                                    }
                                ) {
                                    CompositionLocalProvider(LocalPageBackdrop provides pageBackdrop) {
                                        GlassModalFocusHost(activeDestination = navigator.current()) {
                                            IntentDispatcher(intentChannel = intentChannel, onThemeFile = importTheme)
                                            GlassMenuHost {
                                                Box(Modifier.then(if (pageBackdrop != null) Modifier.layerBackdrop(pageBackdrop) else Modifier)) {
                                                    navDisplay()
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    SideEffect { contentReady = true }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intentChannel.trySend(intent)
    }
}

val LocalMainPagerState = staticCompositionLocalOf<MainPagerState> { error("LocalMainPagerState not provided") }

/** The activity-scoped ViewModel, shared across NavDisplay entries for external file opens. */
val LocalActivityViewModel = staticCompositionLocalOf<MainActivityViewModel> {
    error("LocalActivityViewModel not provided")
}

/** Hands a picked file path back to the app that launched the upload picker. */
val LocalPickResult = staticCompositionLocalOf<(String?) -> Unit> { {} }

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
fun MainScreen(
    initialPage: Int = 0,
    moduleViewModel: ModuleViewModel,
    pagerInterceptionMode: Int = PagerInterceptionMode.CrossAxis.ordinal,
    onPageChanged: (Int) -> Unit = {},
    enableFileManager: Boolean = true,
    enableTerminal: Boolean = true,
) {
    val navController = LocalNavigator.current
    val enableBlur = LocalEnableBlur.current
    val enableFloatingBottomBar = LocalEnableFloatingBottomBar.current
    val enableFloatingBottomBarBlur = LocalEnableFloatingBottomBarBlur.current
    val useNavigationRail = useNavigationRail(enableFloatingBottomBar)
    val uiMode = LocalUiMode.current
    val isFullFeatured = Natives.isFullFeatured()
    val glassRailState = if (useNavigationRail && uiMode == UiMode.Miuix && isFullFeatured) {
        rememberMiuixNavigationRailState()
    } else {
        null
    }
    val materialRailState = if (useNavigationRail && uiMode == UiMode.Material && isFullFeatured) {
        rememberMaterialNavigationRailState()
    } else {
        null
    }
    val railAnimating: (() -> Boolean)? = remember(glassRailState, materialRailState) {
        when {
            glassRailState != null -> ({ glassRailState.progress != if (glassRailState.expanded) 1f else 0f })
            materialRailState != null -> ({ materialRailState.isAnimating })
            else -> null
        }
    }
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { MainPagerConfig.PAGE_COUNT })
    val mainPagerState = rememberMainPagerState(
        pagerState = pagerState,
        animatePageChanges = { glassRailState?.let { !it.expanded } ?: !useNavigationRail },
    )
    // External "Open with": jump to the file-manager tab even if the main screen
    // was already composed on another tab. Key on the request seq so repeated
    // opens of the same file still switch tabs.
    val revealActivityVm = LocalActivityViewModel.current
    val revealSeq by revealActivityVm.revealRequestSeq.collectAsStateWithLifecycle()
    val pickMode by revealActivityVm.pickMode.collectAsStateWithLifecycle()
    val onPick = LocalPickResult.current
    LaunchedEffect(revealSeq, enableFileManager) {
        if (revealSeq > 0 && enableFileManager) {
            // Snap instead of spring-animating: on cold external opens the animated
            // transition gets cancelled by recomposition and leaves the pager on page 0.
            mainPagerState.snapToPage(MainActivityViewModel.FILE_MANAGER_PAGE)
        }
    }
    val pagerMode = PagerInterceptionMode.entries.getOrElse(pagerInterceptionMode) {
        PagerInterceptionMode.Native
    }
    val interceptPagerGestures = pagerMode == PagerInterceptionMode.CrossAxis
    var userScrollEnabled by remember(isFullFeatured) { mutableStateOf(isFullFeatured) }

    val enableNavigationBadge = LocalEnableNavigationBadge.current
    val badgeEnabled = enableNavigationBadge && isFullFeatured
    val moduleUiState by moduleViewModel.uiState.collectAsStateWithLifecycle()

    val superUserViewModel = viewModel<SuperUserViewModel>()
    val grantedUidCount by remember(superUserViewModel) {
        superUserViewModel.uiState
            .map { state -> state.groupedApps.count { it.anyAllowSu } }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(0)

    LifecycleResumeEffect(isFullFeatured, moduleViewModel) {
        if (isFullFeatured) {
            val state = moduleViewModel.uiState.value
            if (!state.hasLoaded && !state.isRefreshing) {
                moduleViewModel.fetchModuleList()
            }
        }
        onPauseOrDispose {}
    }

    LaunchedEffect(isFullFeatured, superUserViewModel) {
        if (isFullFeatured) {
            val state = superUserViewModel.uiState.value
            if (!state.hasLoaded && !state.isRefreshing) {
                superUserViewModel.initializePreferences()
                superUserViewModel.loadAppList()
            }
        }
    }

    // Loading the app list just for a badge is too expensive; read the kernel allowlist instead.
    var superuserCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(badgeEnabled, grantedUidCount) {
        superuserCount = if (badgeEnabled) withContext(Dispatchers.IO) { getSuperuserCount() } else 0
    }

    val navigationBadge = if (badgeEnabled) {
        NavigationBadgeState(
            superuserCount = superuserCount,
            moduleEnabledCount = moduleUiState.modules.count { it.enabled },
            moduleUpdatableCount = moduleUiState.updateInfo.count { it.value.downloadUrl.isNotBlank() },
        )
    } else {
        NavigationBadgeState()
    }
    val wallpaperActive = LocalFolkWallpaperTokens.current != null
    val videoWallpaperActive = isVideoWallpaperActive()
    val surfaceColor = when (uiMode) {
        UiMode.Material -> MaterialTheme.colorScheme.surface // Blur is not used in Material, this is just a placeholder
        UiMode.Miuix -> MiuixTheme.colorScheme.surface
    }
    val blurBackdrop = rememberBlurBackdrop(uiMode == UiMode.Miuix && enableBlur && !useNavigationRail && !enableFloatingBottomBar)

    val backdrop = rememberLayerBackdrop {
        if (!wallpaperActive) {
            drawRect(surfaceColor)
        }
        drawContent()
    }

    val settledPage = mainPagerState.pagerState.settledPage
    LaunchedEffect(settledPage) {
        onPageChanged(settledPage)
    }

    val currentPage = mainPagerState.pagerState.currentPage
    LaunchedEffect(currentPage) {
        mainPagerState.syncPage()
    }
    LaunchedEffect(Unit) {
        com.vorthas.yusu.ui.screen.terminal.TerminalCommandBus.executionClosed.collect {
            mainPagerState.animateToPage(
                MainActivityViewModel.FILE_MANAGER_PAGE,
            )
        }
    }
    MainScreenBackHandler(mainPagerState, navController)

    CompositionLocalProvider(
        LocalMainPagerState provides mainPagerState
    ) {
        val contentReady = rememberContentReady()
        val pagerFlingBehavior = flingBehavior(
            state = mainPagerState.pagerState,
            snapAnimationSpec = PagerNavigationSpringSpec,
        )
        val pagerContent = @Composable { bottomInnerPadding: Dp ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (blurBackdrop != null) Modifier.layerBackdrop(blurBackdrop) else Modifier)
                    .then(
                        if (!useNavigationRail && enableFloatingBottomBar && enableFloatingBottomBarBlur) {
                            Modifier.layerBackdrop(backdrop)
                        } else {
                            Modifier
                        },
                    ),
            ) {
                if (!useNavigationRail && wallpaperActive && !videoWallpaperActive) {
                    WallpaperBackgroundLayer()
                }
                HorizontalPager(
                    modifier = Modifier
                        .then(if (uiMode == UiMode.Miuix) Modifier.focusRestorer() else Modifier)
                        .pagerGestureOverride(
                            pagerState = mainPagerState.pagerState,
                            flingBehavior = pagerFlingBehavior,
                            mode = pagerMode,
                            enabled = userScrollEnabled,
                        ),
                    state = mainPagerState.pagerState,
                    beyondViewportPageCount = if (contentReady) 3 else 0,
                    overscrollEffect = null,
                    userScrollEnabled = userScrollEnabled && !interceptPagerGestures,
                    pageNestedScrollConnection = if (interceptPagerGestures) {
                        PagerGestureNestedScrollConnection
                    } else {
                        pageNestedScrollConnection(
                            state = mainPagerState.pagerState,
                            orientation = androidx.compose.foundation.gestures.Orientation.Horizontal,
                        )
                    },
                    flingBehavior = pagerFlingBehavior,
                ) { page ->
                    val isCurrentPage = page == settledPage
                    MainPagerPage(page, uiMode, railAnimating) {
                        when (page) {
                            0 -> if (contentReady || isCurrentPage) HomePager(navController, bottomInnerPadding, isCurrentPage)
                            1 -> if (contentReady || isCurrentPage) SuperUserPager(navController, bottomInnerPadding, isCurrentPage)
                            2 -> if (contentReady || isCurrentPage) ModulePager(bottomInnerPadding, isCurrentPage, moduleViewModel)
                            3 -> if (contentReady || isCurrentPage) {
                                if (enableFileManager) {
                                    FileManagerScreen(
                                        bottomPadding = bottomInnerPadding,
                                        usePendingReveal = true,
                                        pickMode = pickMode,
                                        onPick = onPick,
                                        onRunScript = { command ->
                                            navController.push(Route.Terminal(initialCommand = command))
                                        },
                                    )
                                } else {
                                    DisabledFeaturePage()
                                }
                            }
                            4 -> if (contentReady || isCurrentPage) SettingPager(navController, bottomInnerPadding, isCurrentPage)
                        }
                    }
                }
            }
        }

        val materialContainerColor = if (wallpaperActive) {
            Color.Transparent
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }
        val miuixContainerColor = if (wallpaperActive) {
            Color.Transparent
        } else {
            MiuixTheme.colorScheme.surface
        }

        if (useNavigationRail) {
            val startInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
                .only(WindowInsetsSides.Start)
            val navBarBottomPadding = WindowInsets.systemBars.asPaddingValues().calculateBottomPadding()
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (!videoWallpaperActive) Modifier.background(surfaceColor) else Modifier),
            ) {
                if (wallpaperActive && !videoWallpaperActive) {
                    WallpaperBackgroundLayer()
                }
                when (uiMode) {
                    UiMode.Material -> androidx.compose.material3.Scaffold(
                        containerColor = materialContainerColor
                    ) {
                        Row {
                            if (materialRailState != null) {
                                NavigationRailMaterial(
                                    navigationBadge = navigationBadge,
                                    state = materialRailState,
                                    enableFileManager = enableFileManager,
                                    enableTerminal = enableTerminal,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .consumeWindowInsets(startInsets)
                            ) {
                                pagerContent(navBarBottomPadding)
                            }
                        }
                    }

                    UiMode.Miuix -> Scaffold(
                        containerColor = miuixContainerColor,
                        popupHost = {},
                    ) { _ ->
                        if (glassRailState != null) {
                            NavigationRailMiuix(
                                navigationBadge = navigationBadge,
                                state = glassRailState,
                                enableFileManager = enableFileManager,
                                enableTerminal = enableTerminal,
                            ) {
                                pagerContent(navBarBottomPadding)
                            }
                        } else {
                            pagerContent(navBarBottomPadding)
                        }
                    }
                }
            }
        } else {
            val bottomBar = @Composable {
                Box(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    BottomBar(
                        blurBackdrop = blurBackdrop,
                        backdrop = backdrop,
                        navigationBadge = navigationBadge,
                        enableFileManager = enableFileManager,
                        enableTerminal = enableTerminal,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (!videoWallpaperActive) Modifier.background(surfaceColor) else Modifier),
            ) {
                when (uiMode) {
                    UiMode.Material -> androidx.compose.material3.Scaffold(
                        bottomBar = bottomBar,
                        containerColor = materialContainerColor
                    ) { innerPadding ->
                        pagerContent(innerPadding.calculateBottomPadding())
                    }

                    UiMode.Miuix -> Scaffold(
                        bottomBar = bottomBar,
                        containerColor = miuixContainerColor,
                        popupHost = {},
                    ) { innerPadding ->
                        pagerContent(innerPadding.calculateBottomPadding())
                    }
                }
            }
        }
    }
}

@Composable
private fun MainPagerPage(
    page: Int,
    uiMode: UiMode,
    railAnimating: (() -> Boolean)?,
    content: @Composable () -> Unit,
) {
    if (railAnimating == null) {
        content()
        return
    }

    val pagerState = LocalMainPagerState.current.pagerState
    val freeze = remember(pagerState, page, railAnimating) {
        derivedStateOf {
            kotlin.math.abs(page - pagerState.currentPage - pagerState.currentPageOffsetFraction) >= 1f && railAnimating()
        }
    }
    // Update preloaded pages at rest, before the next swipe can expose their old layout.
    val shouldFreeze = remember(freeze) { { freeze.value } }
    when (uiMode) {
        UiMode.Miuix -> WithMiuixPageRailInsets(shouldFreeze, content)
        UiMode.Material -> Box(remember(shouldFreeze) { Modifier.keepPageWidthWhileFrozen(shouldFreeze) }) { content() }
    }
}

private fun Modifier.keepPageWidthWhileFrozen(freeze: () -> Boolean): Modifier {
    var lastWidth: Constraints? = null
    return clipToBounds().layout { measurable, constraints ->
        val held = lastWidth
        val used = if (freeze() && held != null) {
            constraints.copy(minWidth = held.minWidth, maxWidth = held.maxWidth)
        } else {
            constraints.also { lastWidth = it }
        }
        val placeable = measurable.measure(used)
        layout(constraints.constrainWidth(placeable.width), placeable.height) {
            placeable.placeRelative(0, 0)
        }
    }
}

@Composable
private fun NavEntryBackdrop(
    route: Route,
    fallbackPage: Int,
    wallpaperActive: Boolean,
    videoWallpaperActive: Boolean,
    isTop: Boolean,
    fallbackColor: Color,
    content: @Composable () -> Unit,
) {
    if (!wallpaperActive) {
        content()
        return
    }
    if (videoWallpaperActive) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = if (isTop) 1f else 0f },
        ) {
            content()
        }
        return
    }
    val entryPage = wallpaperPageFor(listOf(route), fallbackPage)
    CompositionLocalProvider(LocalWallpaperPage provides entryPage) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(fallbackColor),
        ) {
            WallpaperBackgroundLayer()
            content()
        }
    }
}

@Composable
private fun DisabledFeaturePage() {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Text(stringResource(R.string.feature_disabled_hint))
    }
}

@Composable
private fun MainScreenBackHandler(
    mainState: MainPagerState,
    navController: Navigator,
) {
    val isPagerBackHandlerEnabled by remember {
        derivedStateOf {
            navController.current() is Route.Main && navController.backStackSize() == 1 && mainState.selectedPage != 0
        }
    }

    val navEventState = rememberNavigationEventState(NavigationEventInfo.None)

    NavigationBackHandler(
        state = navEventState,
        isBackEnabled = isPagerBackHandlerEnabled,
        onBackCompleted = {
            mainState.animateToPage(0)
        }
    )
}
