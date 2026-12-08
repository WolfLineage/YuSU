package com.vorthas.yusu.ui.component.bottombar

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.vorthas.yusu.Natives
import com.vorthas.yusu.R
import com.vorthas.yusu.media.MediaFeedback
import com.vorthas.yusu.ui.LocalMainPagerState
import com.vorthas.yusu.ui.component.FloatingBottomBar
import com.vorthas.yusu.ui.component.FloatingBottomBarItem
import com.vorthas.yusu.ui.component.material.ChromeEdge
import com.vorthas.yusu.ui.component.material.WallpaperChromeZone
import com.vorthas.yusu.ui.theme.LocalEnableFloatingBottomBar
import com.vorthas.yusu.ui.theme.LocalEnableFloatingBottomBarBlur
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import top.yukonga.miuix.kmp.basic.Badge
import top.yukonga.miuix.kmp.basic.BadgedBox
import top.yukonga.miuix.kmp.basic.NavigationItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AppSettings
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.OuterScreenApps
import top.yukonga.miuix.kmp.icon.symbol.PrivacySecurity
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.LocalContentColor as MiuixLocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun BottomBarMiuix(
    blurBackdrop: LayerBackdrop?,
    backdrop: Backdrop,
    navigationBadge: NavigationBadgeState,
    enableFileManager: Boolean,
    enableTerminal: Boolean,
    modifier: Modifier,
) {
    val fullFeatured = Natives.isFullFeatured()
    if (!fullFeatured) return

    val mainState = LocalMainPagerState.current
    val enableFloatingBottomBar = LocalEnableFloatingBottomBar.current
    val enableFloatingBottomBarBlur = LocalEnableFloatingBottomBarBlur.current
    val wallpaperTokens = LocalFolkWallpaperTokens.current

    val visible = visibleDestinations(enableFileManager, enableTerminal)
    val items = visible.map { item ->
        NavigationItem(
            label = stringResource(item.destination.label),
            icon = item.destination.icon,
        )
    }
    val guardedModifier = modifier.pointerInput(Unit) {
        detectTapGestures { }
    }
    if (!enableFloatingBottomBar) {
        val hasAnyCustomIcon = visible.any { rememberCustomNavIconUri(it.destination) != null }
        if (hasAnyCustomIcon) {
            WallpaperChromeZone(edge = ChromeEdge.Bottom, material = wallpaperTokens?.chrome) {
                Row(
                    modifier = guardedModifier
                        .fillMaxWidth()
                        .background(if (wallpaperTokens != null) Color.Transparent else MiuixTheme.colorScheme.surface)
                        .windowInsetsPadding(WindowInsets.navigationBars),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    items.forEachIndexed { index, item ->
                        val visibleItem = visible[index]
                        val page = visibleItem.page
                        val destination = visibleItem.destination
                        val selected = mainState.selectedPage == page
                        val hasCustomIcon = rememberCustomNavIconUri(destination) != null
                        val badge = navigationBadgeFor(
                            index = page,
                            state = navigationBadge,
                            modifier = if (hasCustomIcon) Modifier.offset(x = 6.dp, y = (-2).dp) else Modifier,
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(64.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    if (!selected) {
                                        MediaFeedback.navigation()
                                        mainState.animateToPage(page)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            val iconContent: @Composable () -> Unit = {
                                NavBarIcon(
                                    destination = destination,
                                    isSelected = selected,
                                    tint = if (selected) {
                                        MiuixTheme.colorScheme.onBackground
                                    } else {
                                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                                    },
                                    fallbackVector = item.icon,
                                    customIconSize = 32.dp,
                                )
                            }
                            if (badge != null) {
                                BadgedBox(badge = { badge() }) { iconContent() }
                            } else {
                                iconContent()
                            }
                        }
                    }
                }
            }
        } else {
            val selectedVisibleIndex = visible.indexOfFirst { it.page == mainState.selectedPage }.coerceAtLeast(0)
            GlassNavigationBar(
                items = items.mapIndexed { index, item ->
                    val page = visible[index].page
                    GlassNavigationItem(
                        icon = item.icon,
                        label = item.label,
                        badge = rememberNavigationBadge(page, navigationBadge),
                    )
                },
                selectedIndex = selectedVisibleIndex,
                onSelect = { index ->
                    val targetPage = visible[index].page
                    if (mainState.selectedPage != targetPage) {
                        MediaFeedback.navigation()
                    }
                    mainState.animateToPage(targetPage)
                },
                backdrop = blurBackdrop.takeIf { isRuntimeShaderSupported() },
                modifier = guardedModifier.padding(horizontal = 24.dp).widthIn(max = 400.dp),
            )
        }
    } else {
        val bottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
            .let { inset -> if (inset != 0.dp) 8.dp + inset else 28.dp }
        FloatingBottomBar(
            modifier = guardedModifier
                .padding(start = 28.dp, end = 28.dp, bottom = bottomPadding),
            selectedIndex = visible.indexOfFirst { it.page == mainState.selectedPage }.coerceAtLeast(0),
            onSelected = { index ->
                val targetPage = visible[index].page
                if (mainState.selectedPage != targetPage) {
                    MediaFeedback.navigation()
                }
                mainState.animateToPage(targetPage)
            },
            backdrop = backdrop,
            tabsCount = items.size,
            isBlurEnabled = enableFloatingBottomBarBlur,
        ) { activateTab ->
            items.forEachIndexed { index, item ->
                val visibleItem = visible[index]
                val page = visibleItem.page
                val destination = visibleItem.destination
                val selected = mainState.selectedPage == page
                FloatingBottomBarItem(
                    selected = selected,
                    onClick = { activateTab(index) },
                    modifier = Modifier.defaultMinSize(minWidth = 72.dp)
                ) {
                    // Icon and label take LocalContentColor so the FloatingBottomBar backdrop copy
                    // can recolor them to the accent tone inside the indicator pill.
                    val hasCustomIcon = rememberCustomNavIconUri(destination) != null
                    val badge = navigationBadgeFor(
                        index = page,
                        state = navigationBadge,
                        floating = true,
                        modifier = if (hasCustomIcon) Modifier.offset(x = 8.dp, y = (-2).dp) else Modifier,
                    )
                    val icon: @Composable () -> Unit = {
                        NavBarIcon(
                            destination = destination,
                            isSelected = selected,
                            tint = MiuixLocalContentColor.current,
                            fallbackVector = item.icon,
                            customIconSize = 32.dp,
                        )
                    }
                    if (badge != null) {
                        BadgedBox(badge = { badge() }) { icon() }
                    } else {
                        icon()
                    }
                }
            }
        }
    }
}

enum class BottomBarDestination(
    @get:StringRes val label: Int,
    val icon: ImageVector,
    val selectedIcon: ImageVector = icon,
    val unselectedIcon: ImageVector = icon,
    /**
     * Canonical destination name used inside `.fpt` theme packages. Kept aligned with the
     * FolkPatch / FinaSU ecosystem so bottom-bar icons can round-trip between apps.
     */
    val themeKey: String,
) {
    Home(R.string.home, MiuixIcons.Symbol.HomeScreen.toImageVector(), Icons.Filled.Home, Icons.Outlined.Home, "Home"),
    SuperUser(R.string.superuser, MiuixIcons.Symbol.PrivacySecurity.toImageVector(), Icons.Filled.Shield, Icons.Outlined.Shield, "SuperUser"),
    Module(R.string.module, MiuixIcons.Symbol.OuterScreenApps.toImageVector(weight = SymbolWeights.Max), Icons.Filled.Extension, Icons.Outlined.Extension, "AModule"),
    FileManager(
        R.string.file_manager,
        Icons.Rounded.Folder,
        Icons.Filled.Folder,
        Icons.Outlined.Folder,
        "FileManager",
    ),
    Setting(R.string.settings, MiuixIcons.Symbol.AppSettings.toImageVector(), Icons.Filled.Settings, Icons.Outlined.Settings, "Settings")
}

@Composable
internal fun rememberNavigationBadge(index: Int, state: NavigationBadgeState): (@Composable () -> Unit)? {
    if (index != BottomBarDestination.SuperUser.ordinal && index != BottomBarDestination.Module.ordinal) return null
    val currentState by rememberUpdatedState(state)
    return remember(index) { { navigationBadgeFor(index, currentState)?.invoke() } }
}

internal fun navigationBadgeFor(
    index: Int,
    state: NavigationBadgeState,
    floating: Boolean = false,
    modifier: Modifier = Modifier,
): (@Composable () -> Unit)? {
    val badge = badgeFor(index, state) ?: return null
    return when (badge.tone) {
        BadgeTone.Alert -> {
            {
                Badge(modifier = modifier) {
                    Text(badge.count.toString())
                }
            }
        }

        BadgeTone.Accent -> {
            {
                Badge(
                    modifier = modifier,
                    containerColor = if (floating) MiuixTheme.colorScheme.primaryContainer else MiuixTheme.colorScheme.primary,
                    contentColor = if (floating) MiuixTheme.colorScheme.onPrimaryContainer else MiuixTheme.colorScheme.onPrimary,
                ) {
                    Text(badge.count.toString())
                }
            }
        }
    }
}
