/*
 * Includes wallpaper theme adaptation and font wiring adapted from LyraVoid/FinaSU (GPL-3.0).
 */
package com.vorthas.yusu.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.core.view.WindowInsetsControllerCompat
import com.materialkolor.dynamiccolor.ColorSpec
import com.vorthas.yusu.media.VisualMediaConfig
import com.vorthas.yusu.ui.webui.MonetColorsProvider
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import com.vorthas.yusu.wallpaper.LocalWallpaperDim
import com.vorthas.yusu.wallpaper.LocalWallpaperPage
import com.vorthas.yusu.wallpaper.WallpaperConfig
import com.vorthas.yusu.wallpaper.WallpaperManager
import com.vorthas.yusu.wallpaper.adaptColorScheme
import com.vorthas.yusu.wallpaper.guardedDim
import com.vorthas.yusu.wallpaper.resolveFolkWallpaperTokens
import com.vorthas.yusu.wallpaper.useDarkNeutral
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.TextStyles
import top.yukonga.miuix.kmp.theme.ThemeColorSpec
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
import top.yukonga.miuix.kmp.theme.defaultTextStyles

@Composable
fun MiuixKernelSUTheme(
    appSettings: AppSettings,
    preview: ThemePreviewSnapshot? = LocalThemePreview.current,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val systemDarkTheme = isSystemInDarkTheme()
    val darkTheme = appSettings.colorMode.isDark || (appSettings.colorMode.isSystem && systemDarkTheme)
    val colorStyle = appSettings.paletteStyle
    val colorSpec = appSettings.colorSpec

    val wallpaperPage = LocalWallpaperPage.current
    val previewWallpaper = preview?.wallpapers?.getOrNull(wallpaperPage)
    val previewVideo = preview?.videoBackground
    val previewBackground = previewVideo != null || previewWallpaper != null
    val videoActive = preview == null && WallpaperConfig.enabled &&
        VisualMediaConfig.videoEnabled && VisualMediaConfig.file(context, true) != null
    val wallpaperActive = if (preview != null) {
        previewBackground
    } else {
        WallpaperConfig.isPageActive(wallpaperPage, videoActive)
    }

    val seedPage = if (WallpaperConfig.multiBackgroundEnabled) WallpaperConfig.PAGE_HOME else wallpaperPage
    val pageSeed = if (previewWallpaper != null) 0 else WallpaperConfig.pageSeed(seedPage)
    val wallpaperSeed: Color? = if (
        preview == null && WallpaperConfig.isActive && WallpaperConfig.useWallpaperColor &&
        pageSeed != 0
    ) {
        Color(pageSeed)
    } else {
        null
    }

    val miuixPaletteStyle = try {
        ThemePaletteStyle.valueOf(colorStyle.name)
    } catch (_: Exception) {
        ThemePaletteStyle.TonalSpot
    }

    val miuixColorSpec = if (colorSpec.effectiveFor(colorStyle) == ColorSpec.SpecVersion.SPEC_2025) {
        ThemeColorSpec.Spec2025
    } else {
        ThemeColorSpec.Spec2021
    }

    val resolvedKeyColor: Color? = when {
        wallpaperSeed != null -> wallpaperSeed
        appSettings.keyColor != 0 -> Color(appSettings.keyColor)
        appSettings.colorMode.isMonet || preview?.useSystemDynamicColor == true ->
            if (darkTheme) dynamicDarkColorScheme(context).primary
            else dynamicLightColorScheme(context).primary

        else -> null
    }

    val controller = remember(appSettings.colorMode, resolvedKeyColor, darkTheme, miuixPaletteStyle, miuixColorSpec) {
        ThemeController(
            colorSchemeMode = when (appSettings.colorMode) {
                ColorMode.SYSTEM -> ColorSchemeMode.System
                ColorMode.LIGHT -> ColorSchemeMode.Light
                ColorMode.DARK -> ColorSchemeMode.Dark
                ColorMode.MONET_SYSTEM -> ColorSchemeMode.MonetSystem
                ColorMode.MONET_LIGHT -> ColorSchemeMode.MonetLight
                ColorMode.MONET_DARK, ColorMode.DARK_AMOLED -> ColorSchemeMode.MonetDark
            },
            keyColor = resolvedKeyColor,
            isDark = darkTheme,
            paletteStyle = miuixPaletteStyle,
            colorSpec = miuixColorSpec,
        )
    }

    val configuredFontFamily = remember(FontConfig.fontMode, FontConfig.customFontFilename) {
        FontConfig.getFontFamily(context)
    }
    val fontFamily = preview?.fontFamily ?: configuredFontFamily
    val miuixTextStyles = remember(fontFamily) { miuixTextStylesFor(fontFamily) }
    val m3Typography = remember(fontFamily) { materialTypographyFor(fontFamily) }

    val wallpaperDim = previewWallpaper?.dim ?: WallpaperConfig.effectiveDim(darkTheme)
    val previewLuminance = remember(previewWallpaper?.file) {
        previewWallpaper?.file?.let { WallpaperManager.computeLuminance(it) } ?: -1f
    }
    val darkNeutral = useDarkNeutral(
        darkTheme = darkTheme,
        luminance = if (preview != null) previewLuminance else WallpaperConfig.pageLuminance(wallpaperPage),
    )

    MiuixTheme(
        controller = controller,
        textStyles = miuixTextStyles,
        content = {
            val systemBarDark = darkTheme || (wallpaperActive && darkNeutral)
            LaunchedEffect(systemBarDark) {
                val window = (context as? Activity)?.window ?: return@LaunchedEffect
                WindowInsetsControllerCompat(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !systemBarDark
                    isAppearanceLightNavigationBars = !systemBarDark
                }
            }
            if (preview == null) {
                MonetColorsProvider.UpdateCss()
            }

            // The file manager and shared dialogs render Material3 components inside Miuix mode.
            // Derive the M3 palette from the Miuix one so every component shares the manager's
            // accent, and also feed wallpaper token resolution when wallpaper mode is active.
            val miuixColors = MiuixTheme.colorScheme
            val baseM3Scheme = if (darkTheme) {
                darkColorScheme(
                    primary = miuixColors.primary,
                    onPrimary = miuixColors.onPrimary,
                    secondary = miuixColors.secondary,
                    secondaryContainer = miuixColors.secondaryContainer,
                    onSecondaryContainer = miuixColors.onSecondaryContainer,
                    surface = miuixColors.surface,
                    onSurface = miuixColors.onSurface,
                    surfaceVariant = miuixColors.surfaceVariant,
                    onSurfaceVariant = miuixColors.onSurfaceVariantSummary,
                    surfaceContainer = miuixColors.surfaceContainer,
                    surfaceContainerHigh = miuixColors.surfaceContainerHigh,
                    surfaceBright = miuixColors.surfaceContainer,
                    background = miuixColors.background,
                    onBackground = miuixColors.onBackground,
                    error = miuixColors.error,
                )
            } else {
                lightColorScheme(
                    primary = miuixColors.primary,
                    onPrimary = miuixColors.onPrimary,
                    secondary = miuixColors.secondary,
                    secondaryContainer = miuixColors.secondaryContainer,
                    onSecondaryContainer = miuixColors.onSecondaryContainer,
                    surface = miuixColors.surface,
                    onSurface = miuixColors.onSurface,
                    surfaceVariant = miuixColors.surfaceVariant,
                    onSurfaceVariant = miuixColors.onSurfaceVariantSummary,
                    surfaceContainer = miuixColors.surfaceContainer,
                    surfaceContainerHigh = miuixColors.surfaceContainerHigh,
                    surfaceBright = miuixColors.surfaceContainer,
                    background = miuixColors.background,
                    onBackground = miuixColors.onBackground,
                    error = miuixColors.error,
                )
            }

            val adaptedM3Scheme = if (wallpaperActive) {
                val chosenNeutral = if (darkNeutral != darkTheme) {
                    rememberKernelSUColorScheme(
                        seedColor = resolvedKeyColor ?: Color(0xFF3482FF),
                        isDark = darkNeutral,
                        isAmoled = false,
                        paletteStyle = PaletteStyle.Neutral,
                        colorSpec = colorSpec,
                        contrastLevel = preview?.contrastLevel ?: appSettings.contrastLevel,
                        generationMode = preview?.colorGenerationMode ?: appSettings.colorGenerationMode,
                    )
                } else {
                    baseM3Scheme
                }
                adaptColorScheme(
                    base = baseM3Scheme,
                    neutral = chosenNeutral,
                    active = true,
                )
            } else {
                baseM3Scheme
            }

            val wallpaperTokens = if (wallpaperActive) {
                resolveFolkWallpaperTokens(adaptedM3Scheme, previewWallpaper?.opacity ?: WallpaperConfig.opacity)
            } else {
                null
            }
            val renderDim = if (wallpaperActive && darkNeutral && !darkTheme) {
                guardedDim(wallpaperDim, adaptedM3Scheme) ?: wallpaperDim
            } else {
                wallpaperDim
            }.takeIf { wallpaperActive }

            CompositionLocalProvider(
                LocalContentColor provides if (wallpaperActive) adaptedM3Scheme.onBackground else miuixColors.onBackground,
                LocalWallpaperDim provides renderDim,
                LocalFolkWallpaperTokens provides wallpaperTokens,
            ) {
                androidx.compose.material3.MaterialTheme(
                    colorScheme = adaptedM3Scheme,
                    typography = m3Typography,
                ) {
                    content()
                }
            }
        }
    )
}

private fun miuixTextStylesFor(fontFamily: FontFamily): TextStyles {
    val base = defaultTextStyles()
    if (fontFamily == FontFamily.Default) return base
    return base.copy(
        main = base.main.copy(fontFamily = fontFamily),
        paragraph = base.paragraph.copy(fontFamily = fontFamily),
        body1 = base.body1.copy(fontFamily = fontFamily),
        body2 = base.body2.copy(fontFamily = fontFamily),
        button = base.button.copy(fontFamily = fontFamily),
        footnote1 = base.footnote1.copy(fontFamily = fontFamily),
        footnote2 = base.footnote2.copy(fontFamily = fontFamily),
        headline1 = base.headline1.copy(fontFamily = fontFamily),
        headline2 = base.headline2.copy(fontFamily = fontFamily),
        subtitle = base.subtitle.copy(fontFamily = fontFamily),
        title1 = base.title1.copy(fontFamily = fontFamily),
        title2 = base.title2.copy(fontFamily = fontFamily),
        title3 = base.title3.copy(fontFamily = fontFamily),
        title4 = base.title4.copy(fontFamily = fontFamily),
    )
}

@Composable
internal fun rememberMiuixThemeController(appSettings: AppSettings, darkTheme: Boolean): ThemeController {
    val context = LocalContext.current
    val seed = when {
        appSettings.keyColor != 0 -> Color(appSettings.keyColor)
        appSettings.colorMode.isMonet ->
            (if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)).primary
        else -> null
    }
    val miuixPaletteStyle = try {
        ThemePaletteStyle.valueOf(appSettings.paletteStyle.name)
    } catch (_: Exception) {
        ThemePaletteStyle.TonalSpot
    }
    return remember(appSettings, darkTheme, seed) {
        ThemeController(
            colorSchemeMode = when (appSettings.colorMode) {
                ColorMode.SYSTEM -> ColorSchemeMode.System
                ColorMode.LIGHT -> ColorSchemeMode.Light
                ColorMode.DARK -> ColorSchemeMode.Dark
                ColorMode.MONET_SYSTEM -> ColorSchemeMode.MonetSystem
                ColorMode.MONET_LIGHT -> ColorSchemeMode.MonetLight
                ColorMode.MONET_DARK, ColorMode.DARK_AMOLED -> ColorSchemeMode.MonetDark
            },
            keyColor = seed,
            isDark = darkTheme,
            paletteStyle = miuixPaletteStyle,
            colorSpec = if (appSettings.colorSpec.effectiveFor(appSettings.paletteStyle) == ColorSpec.SpecVersion.SPEC_2025) {
                ThemeColorSpec.Spec2025
            } else {
                ThemeColorSpec.Spec2021
            },
        )
    }
}
