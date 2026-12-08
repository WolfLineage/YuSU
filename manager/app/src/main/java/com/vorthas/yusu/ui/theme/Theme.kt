package com.vorthas.yusu.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import com.materialkolor.dynamiccolor.ColorSpec
import com.vorthas.yusu.data.repository.SettingsRepository
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode

enum class ColorMode(val value: Int) {
    SYSTEM(0),
    LIGHT(1),
    DARK(2),
    MONET_SYSTEM(3),
    MONET_LIGHT(4),
    MONET_DARK(5),
    DARK_AMOLED(6);

    companion object {
        fun fromValue(value: Int) = entries.find { it.value == value } ?: SYSTEM
    }

    val isSystem: Boolean get() = value == 0 || value == 3
    val isDark: Boolean get() = value == 2 || value == 5 || value == 6
    val isAmoled: Boolean get() = value == 6
    val isMonet: Boolean get() = value >= 3

    fun toNonMonetMode(): Int = when (this) {
        MONET_SYSTEM -> 0
        MONET_LIGHT -> 1
        MONET_DARK, DARK_AMOLED -> 2
        else -> value
    }

    fun toMonetMode(): Int = when (this) {
        SYSTEM -> 3
        LIGHT -> 4
        DARK -> 5
        else -> value
    }
}

enum class PaletteStyle {
    TonalSpot,
    Neutral,
    Vibrant,
    Expressive,
    Rainbow,
    FruitSalad,
    Monochrome,
    Fidelity,
    Content,
    Cmf,
}

data class AppSettings(
    val colorMode: ColorMode,
    val keyColor: Int,
    val paletteStyle: PaletteStyle,
    val colorSpec: ColorSpec.SpecVersion,
    val useSystemDynamicColor: Boolean = false,
    val colorGenerationMode: String = "custom",
    val contrastLevel: Double = 0.0,
)

val PaletteStyle.supportsSpec2025: Boolean
    get() = this == PaletteStyle.TonalSpot ||
            this == PaletteStyle.Neutral ||
            this == PaletteStyle.Vibrant ||
            this == PaletteStyle.Expressive

fun ColorSpec.SpecVersion.effectiveFor(style: PaletteStyle): ColorSpec.SpecVersion =
    when {
        style == PaletteStyle.Cmf -> ColorSpec.SpecVersion.SPEC_2026
        this == ColorSpec.SpecVersion.SPEC_2026 -> ColorSpec.SpecVersion.SPEC_2021
        this == ColorSpec.SpecVersion.SPEC_2025 && !style.supportsSpec2025 -> ColorSpec.SpecVersion.SPEC_2021
        else -> this
    }

object ThemeController {
    fun getAppSettings(repo: SettingsRepository = SettingsRepositoryImpl()): AppSettings {
        val uiMode = repo.uiMode
        var colorModeValue = repo.themeMode

        if (uiMode == "miuix") {
            val miuixMonet = repo.miuixMonet
            val colorMode = ColorMode.fromValue(colorModeValue)
            colorModeValue = if (!miuixMonet && colorMode.isMonet) {
                colorMode.toNonMonetMode()
            } else if (miuixMonet && !colorMode.isMonet) {
                colorMode.toMonetMode()
            } else {
                colorModeValue
            }
        }

        val colorMode = ColorMode.fromValue(colorModeValue)
        val keyColor = repo.keyColor
        val paletteStyleStr = repo.colorStyle
        val paletteStyle = try {
            PaletteStyle.valueOf(paletteStyleStr)
        } catch (_: Exception) {
            PaletteStyle.TonalSpot
        }
        val colorSpecStr = repo.colorSpec
        val colorSpec = try {
            ColorSpec.SpecVersion.valueOf(colorSpecStr)
        } catch (_: Exception) {
            ColorSpec.SpecVersion.SPEC_2025
        }
        val contrastLevel = when (repo.colorContrast) {
            "MEDIUM" -> 0.5
            "HIGH" -> 1.0
            else -> 0.0
        }

        return AppSettings(
            colorMode = colorMode,
            keyColor = keyColor,
            paletteStyle = paletteStyle,
            colorSpec = colorSpec,
            useSystemDynamicColor = repo.useSystemDynamicColor,
            colorGenerationMode = repo.colorGenerationMode,
            contrastLevel = contrastLevel,
        )
    }
}

@Composable
fun KernelSUTheme(
    appSettings: AppSettings = ThemeController.getAppSettings(),
    uiMode: UiMode = LocalUiMode.current,
    preview: ThemePreviewSnapshot? = LocalThemePreview.current,
    content: @Composable () -> Unit
) {
    val effectiveSettings = preview?.appSettings ?: appSettings
    when (uiMode) {
        UiMode.Miuix -> MiuixKernelSUTheme(
            appSettings = effectiveSettings,
            preview = preview,
            content = content
        )

        UiMode.Material -> MaterialKernelSUTheme(
            appSettings = effectiveSettings,
            preview = preview,
            content = content
        )
    }
}

@Composable
@ReadOnlyComposable
fun isInDarkTheme(): Boolean {
    return when (LocalColorMode.current) {
        1, 4 -> false  // Force light mode
        2, 5, 6 -> true   // Force dark mode
        else -> isSystemInDarkTheme()  // Follow system (0 or default)
    }
}

val LocalColorMode = staticCompositionLocalOf { 0 }

val LocalEnableBlur = staticCompositionLocalOf { false }

/**
 * True while the tablet navigation rail is animating open/closed. The rail's width
 * change forces the whole sibling page to re-measure every frame; combined with the
 * page-wide blur backdrop this drops frames on large screens. Blur consumers read
 * this flag and skip the expensive shader for the brief animation window, while the
 * rail keeps its full expand/collapse behaviour.
 */
val LocalRailAnimating = staticCompositionLocalOf<androidx.compose.runtime.MutableState<Boolean>> {
    androidx.compose.runtime.mutableStateOf(false)
}

val LocalEnableFloatingBottomBar = staticCompositionLocalOf { false }

val LocalEnableFloatingBottomBarBlur = staticCompositionLocalOf { false }

val LocalEnableNavigationBadge = staticCompositionLocalOf { true }

val LocalModuleDescriptionMaxLines = staticCompositionLocalOf { 4 }
