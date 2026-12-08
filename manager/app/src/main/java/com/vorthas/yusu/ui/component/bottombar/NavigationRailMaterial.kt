package com.vorthas.yusu.ui.component.bottombar

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuOpen
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.WideNavigationRail
import androidx.compose.material3.WideNavigationRailDefaults
import androidx.compose.material3.WideNavigationRailItem
import androidx.compose.material3.WideNavigationRailState
import androidx.compose.material3.WideNavigationRailValue
import androidx.compose.material3.rememberWideNavigationRailState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.vorthas.yusu.R
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.media.MediaFeedback
import com.vorthas.yusu.ui.LocalMainPagerState
import com.vorthas.yusu.ui.component.material.ChromeEdge
import com.vorthas.yusu.ui.component.material.WallpaperChromeZone
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import kotlinx.coroutines.launch

@Composable
internal fun rememberMaterialNavigationRailState(): WideNavigationRailState {
    val settingsRepo = remember { SettingsRepositoryImpl() }
    val state = rememberWideNavigationRailState(
        initialValue = if (settingsRepo.navigationRailExpanded) {
            WideNavigationRailValue.Expanded
        } else {
            WideNavigationRailValue.Collapsed
        },
    )
    LaunchedEffect(state.targetValue) {
        settingsRepo.navigationRailExpanded = state.targetValue == WideNavigationRailValue.Expanded
    }
    return state
}

@Composable
internal fun NavigationRailMaterial(
    navigationBadge: NavigationBadgeState,
    state: WideNavigationRailState,
    enableFileManager: Boolean = true,
    enableTerminal: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val mainPagerState = LocalMainPagerState.current
    val items = visibleDestinations(enableFileManager, enableTerminal)
    val wallpaperTokens = LocalFolkWallpaperTokens.current

    val scope = rememberCoroutineScope()
    val expanded = state.targetValue == WideNavigationRailValue.Expanded

    WallpaperChromeZone(
        edge = ChromeEdge.Start,
        modifier = modifier,
        material = wallpaperTokens?.chrome,
    ) {
        WideNavigationRail(
            modifier = Modifier.fillMaxHeight(),
            state = state,
            colors = WideNavigationRailDefaults.colors().copy(
                containerColor = if (wallpaperTokens != null) {
                    Color.Transparent
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                },
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
            windowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(
                WindowInsetsSides.Start + WindowInsetsSides.Vertical
            ),
            contentPadding = PaddingValues(vertical = 20.dp),
            header = {
                IconButton(
                    modifier = Modifier.padding(start = 24.dp),
                    onClick = {
                        scope.launch {
                            if (expanded) state.collapse() else state.expand()
                        }
                    },
                ) {
                    Icon(
                        if (expanded) Icons.AutoMirrored.Filled.MenuOpen else Icons.Filled.Menu,
                        contentDescription = stringResource(
                            if (expanded) R.string.nav_rail_collapse else R.string.nav_rail_expand
                        )
                    )
                }
            },
        ) {
            items.forEach { item ->
                val page = item.page
                val destination = item.destination
                val selected = mainPagerState.selectedPage == page
                WideNavigationRailItem(
                    railExpanded = expanded,
                    selected = selected,
                    onClick = {
                        if (!selected) {
                            MediaFeedback.navigation()
                            mainPagerState.animateToPage(page)
                        }
                    },
                    icon = {
                        NavigationIconWithBadge(
                            destination = destination,
                            selected = selected,
                            badge = badgeFor(page, navigationBadge),
                        )
                    },
                    label = { Text(stringResource(destination.label)) }
                )
            }
        }
    }
}
