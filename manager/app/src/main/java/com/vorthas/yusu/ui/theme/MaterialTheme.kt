/*
 * Includes wallpaper theme adaptation and font wiring ported from LyraVoid/FinaSU (GPL-3.0).
 */
package com.vorthas.yusu.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat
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

// Default dark ripple alpha (~10% pressed) is nearly invisible on near-black surfaces, so boost
// it for a clear press feedback at night. Light mode keeps Compose's default.
private val DarkRippleAlpha = RippleAlpha(
    draggedAlpha = 0.32f,
    focusedAlpha = 0.24f,
    hoveredAlpha = 0.16f,
    pressedAlpha = 0.24f,
)

@Composable
fun MaterialKernelSUTheme(
    appSettings: AppSettings,
    preview: ThemePreviewSnapshot? = LocalThemePreview.current,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val systemDarkTheme = isSystemInDarkTheme()
    val darkTheme = appSettings.colorMode.isDark || (appSettings.colorMode.isSystem && systemDarkTheme)
    val amoledMode = appSettings.colorMode.isAmoled
    val generationMode = preview?.colorGenerationMode ?: appSettings.colorGenerationMode
    val contrastLevel = preview?.contrastLevel ?: appSettings.contrastLevel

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
    val wallpaperSeed = if (
        preview == null && WallpaperConfig.isActive && WallpaperConfig.useWallpaperColor &&
        pageSeed != 0
    ) {
        Color(pageSeed)
    } else {
        Color.Unspecified
    }
    val baseSeed = when {
        wallpaperSeed != Color.Unspecified -> wallpaperSeed
        preview?.useSystemDynamicColor == true -> Color.Unspecified
        appSettings.keyColor != 0 -> Color(appSettings.keyColor)
        // MONET modes follow the system wallpaper color, same source as the
        // Miuix theme's MONET handling.
        appSettings.colorMode.isMonet -> Color.Unspecified
        // No custom key color: adopt the manager's (Miuix) default brand color
        // #3482FF instead of the Material3 default purple, so both UI modes
        // share one accent.
        else -> Color(0xFF3482FF)
    }

    val colorScheme = rememberKernelSUColorScheme(
        seedColor = baseSeed,
        isDark = darkTheme,
        isAmoled = amoledMode,
        paletteStyle = appSettings.paletteStyle,
        colorSpec = appSettings.colorSpec,
        contrastLevel = contrastLevel,
        generationMode = generationMode,
    )

    val wallpaperDim = previewWallpaper?.dim ?: WallpaperConfig.effectiveDim(darkTheme)
    val previewLuminance = remember(previewWallpaper?.file) {
        previewWallpaper?.file?.let { WallpaperManager.computeLuminance(it) } ?: -1f
    }
    val darkNeutral = useDarkNeutral(
        darkTheme = darkTheme,
        luminance = if (preview != null) previewLuminance else WallpaperConfig.pageLuminance(wallpaperPage),
    )
    val adaptedColorScheme = if (wallpaperActive) {
        val chosenNeutral = if (darkNeutral != darkTheme) {
            rememberKernelSUColorScheme(
                seedColor = baseSeed,
                isDark = darkNeutral,
                isAmoled = false,
                paletteStyle = PaletteStyle.Neutral,
                colorSpec = appSettings.colorSpec,
                contrastLevel = contrastLevel,
                generationMode = generationMode,
            )
        } else {
            colorScheme
        }
        adaptColorScheme(
            base = colorScheme,
            neutral = chosenNeutral,
            active = true,
        )
    } else {
        colorScheme
    }

    val animatedColorScheme = adaptedColorScheme.animateAsState()
    val wallpaperTokens = if (wallpaperActive) {
        resolveFolkWallpaperTokens(animatedColorScheme, previewWallpaper?.opacity ?: WallpaperConfig.opacity)
    } else {
        null
    }
    val renderDim = if (wallpaperActive && darkNeutral && !darkTheme) {
        guardedDim(wallpaperDim, adaptedColorScheme) ?: wallpaperDim
    } else {
        wallpaperDim
    }.takeIf { wallpaperActive }

    val systemBarDark = darkTheme || (wallpaperActive && darkNeutral)
    LaunchedEffect(systemBarDark) {
        val window = (context as? Activity)?.window ?: return@LaunchedEffect
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !systemBarDark
            isAppearanceLightNavigationBars = !systemBarDark
        }
    }

    val configuredFontFamily = remember(FontConfig.fontMode, FontConfig.customFontFilename) {
        FontConfig.getFontFamily(context)
    }
    val fontFamily = preview?.fontFamily ?: configuredFontFamily
    val resolvedTypography = remember(fontFamily) { materialTypographyFor(fontFamily) }

    MaterialExpressiveTheme(
        colorScheme = animatedColorScheme,
        motionScheme = MotionScheme.expressive(),
        typography = resolvedTypography,
        content = {
            @Suppress("DEPRECATION")
            val rippleConfiguration = if (darkTheme) {
                RippleConfiguration(rippleAlpha = DarkRippleAlpha)
            } else {
                LocalRippleConfiguration.current
            }
            CompositionLocalProvider(
                LocalRippleConfiguration provides rippleConfiguration,
                LocalWallpaperDim provides renderDim,
                LocalFolkWallpaperTokens provides wallpaperTokens,
            ) {
                if (preview == null) MonetColorsProvider.UpdateCss(colorScheme)
                content()
            }
        }
    )
}

internal fun materialTypographyFor(fontFamily: FontFamily): Typography {
    if (fontFamily == FontFamily.Default) return Typography

    fun heading(style: TextStyle) = style.copy(fontFamily = fontFamily).wrapAware(LineBreak.Heading)
    fun paragraph(style: TextStyle) = style.copy(fontFamily = fontFamily).wrapAware()

    fun emphasize(style: TextStyle, isHeading: Boolean): TextStyle {
        val base = if (isHeading) heading(style) else paragraph(style)
        val tracking = (style.letterSpacing.value - if (isHeading) 0.2f else 0.1f).sp
        return if (isHeading) {
            base.copy(fontWeight = FontWeight.W700, letterSpacing = tracking)
        } else {
            base.copy(fontWeight = FontWeight.W600, letterSpacing = tracking)
        }
    }

    return Typography(
        displayLarge = heading(Typography.displayLarge),
        displayMedium = heading(Typography.displayMedium),
        displaySmall = heading(Typography.displaySmall),
        headlineLarge = heading(Typography.headlineLarge),
        headlineMedium = heading(Typography.headlineMedium),
        headlineSmall = heading(Typography.headlineSmall),
        titleLarge = heading(Typography.titleLarge),
        titleMedium = heading(Typography.titleMedium),
        titleSmall = paragraph(Typography.titleSmall),
        bodyLarge = paragraph(Typography.bodyLarge),
        bodyMedium = paragraph(Typography.bodyMedium),
        bodySmall = paragraph(Typography.bodySmall),
        labelLarge = paragraph(Typography.labelLarge),
        labelMedium = paragraph(Typography.labelMedium),
        labelSmall = paragraph(Typography.labelSmall),
        displayLargeEmphasized = emphasize(Typography.displayLargeEmphasized, true),
        displayMediumEmphasized = emphasize(Typography.displayMediumEmphasized, true),
        displaySmallEmphasized = emphasize(Typography.displaySmallEmphasized, true),
        headlineLargeEmphasized = emphasize(Typography.headlineLargeEmphasized, true),
        headlineMediumEmphasized = emphasize(Typography.headlineMediumEmphasized, true),
        headlineSmallEmphasized = emphasize(Typography.headlineSmallEmphasized, true),
        titleLargeEmphasized = emphasize(Typography.titleLargeEmphasized, true),
        titleMediumEmphasized = emphasize(Typography.titleMediumEmphasized, true),
        titleSmallEmphasized = emphasize(Typography.titleSmallEmphasized, true),
        bodyLargeEmphasized = emphasize(Typography.bodyLargeEmphasized, false),
        bodyMediumEmphasized = emphasize(Typography.bodyMediumEmphasized, false),
        bodySmallEmphasized = emphasize(Typography.bodySmallEmphasized, false),
        labelLargeEmphasized = emphasize(Typography.labelLargeEmphasized, false),
        labelMediumEmphasized = emphasize(Typography.labelMediumEmphasized, false),
        labelSmallEmphasized = emphasize(Typography.labelSmallEmphasized, false),
    )
}
