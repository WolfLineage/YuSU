package com.vorthas.yusu.data.repository

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.edit
import com.materialkolor.dynamiccolor.ColorSpec
import com.topjohnwu.superuser.ShellUtils
import com.vorthas.yusu.Natives
import com.vorthas.yusu.data.themestore.ThemeDownloader
import com.vorthas.yusu.data.themestore.ThemeStoreHttp
import com.vorthas.yusu.data.themestore.ThemeStoreMode
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.svc.BootCompletedReceiver
import com.vorthas.yusu.ui.UiMode
import com.vorthas.yusu.ui.screen.modulerepo.RepoSort
import com.vorthas.yusu.ui.theme.PaletteStyle
import com.vorthas.yusu.ui.util.execKsud
import com.vorthas.yusu.ui.util.getFeaturePersistValue
import com.vorthas.yusu.ui.util.getFeatureStatus
import com.vorthas.yusu.ui.util.getFeatureValue
import com.vorthas.yusu.ui.util.getRootShell
import java.security.SecureRandom

private const val SETTINGS_PREFS = "settings"
private const val KEY_USE_SOFT_REBOOT = "soft_reboot"
private const val KEY_ENABLE_FILE_MANAGER = "enable_file_manager"
private const val KEY_ENABLE_TERMINAL = "enable_terminal"
// Manifest name resolves against the application namespace, not applicationId.
private const val FILE_MANAGER_ALIAS_CLASS = "com.vorthas.yusu.ui.FileManagerEntry"

/** Prefer soft reboot: always in jailbreak mode, or when the setting is enabled. */
fun isSoftRebootPreferred(): Boolean =
    Natives.isLateLoadMode || ksuApp.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        .getBoolean(KEY_USE_SOFT_REBOOT, false)

/**
 * Applies the persisted USB debugging choice during boot — but only when the user has
 * explicitly toggled the switch. The old behaviour always wrote `adb_enabled 0` on a fresh
 * install (default false), which silently killed ADB on every app start and made the device
 * unreachable. Leaving an untouched preference alone preserves whatever the user configured.
 */
fun applyUsbDebuggingPreference() {
    val repo = SettingsRepositoryImpl()
    if (!repo.hasUsbDebuggingPreference()) return
    val value = if (repo.isUsbDebuggingEnabled()) 1 else 0
    runCatching { ShellUtils.fastCmdResult(getRootShell(), "settings put global adb_enabled $value") }
}

class SettingsRepositoryImpl : SettingsRepository {

    private companion object {
        private const val INTENT_TOKEN_KEY = "intent_token"
        private const val DEFAULT_HOME_LAYOUT_STYLE = "circle"
        private val secureRandom = SecureRandom()

        private fun normalizeHomeLayoutStyle(value: String?): String = when (value) {
            "kernelsu", "focus", "dashboard_ui", "stats", DEFAULT_HOME_LAYOUT_STYLE -> value
            else -> DEFAULT_HOME_LAYOUT_STYLE
        }
    }

    private val prefs by lazy {
        ksuApp.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    }

    override var uiMode: String
        get() = prefs.getString("ui_mode", UiMode.DEFAULT_VALUE) ?: UiMode.DEFAULT_VALUE
        set(value) = prefs.edit { putString("ui_mode", value) }

    override var checkUpdate: Boolean
        get() = prefs.getBoolean("check_update", true)
        set(value) = prefs.edit { putBoolean("check_update", value) }

    override var checkModuleUpdate: Boolean
        get() = prefs.getBoolean("module_check_update", true)
        set(value) = prefs.edit { putBoolean("module_check_update", value) }

    override var themeMode: Int
        get() = prefs.getInt("color_mode", 0)
        set(value) = prefs.edit { putInt("color_mode", value) }

    override var miuixMonet: Boolean
        get() = prefs.getBoolean("miuix_monet", false)
        set(value) = prefs.edit { putBoolean("miuix_monet", value) }

    override var keyColor: Int
        get() = prefs.getInt("key_color", 0)
        set(value) = prefs.edit { putInt("key_color", value) }

    override var colorStyle: String
        get() = prefs.getString("color_style", PaletteStyle.TonalSpot.name) ?: PaletteStyle.TonalSpot.name
        set(value) = prefs.edit { putString("color_style", value) }

    override var colorSpec: String
        get() = prefs.getString("color_spec", ColorSpec.SpecVersion.SPEC_2025.name) ?: ColorSpec.SpecVersion.SPEC_2025.name
        set(value) = prefs.edit { putString("color_spec", value) }

    override var useSystemDynamicColor: Boolean
        get() = prefs.getBoolean("use_system_dynamic_color", keyColor == 0)
        set(value) = prefs.edit { putBoolean("use_system_dynamic_color", value) }

    override var colorGenerationMode: String
        get() = prefs.getString("color_generation_mode", "custom") ?: "custom"
        set(value) = prefs.edit { putString("color_generation_mode", value) }

    override var colorContrast: String
        get() = prefs.getString("color_contrast", "STANDARD") ?: "STANDARD"
        set(value) = prefs.edit { putString("color_contrast", value) }

    override var statsTopLayout: String
        get() = prefs.getString("stats_top_layout", "list") ?: "list"
        set(value) = prefs.edit { putString("stats_top_layout", value) }

    override var listWorkingCardModeHidden: Boolean
        get() = prefs.getBoolean("list_working_card_mode_hidden", false)
        set(value) = prefs.edit { putBoolean("list_working_card_mode_hidden", value) }

    override var homeLayoutStyle: String
        get() = normalizeHomeLayoutStyle(prefs.getString("home_layout_style", DEFAULT_HOME_LAYOUT_STYLE))
        set(value) = prefs.edit { putString("home_layout_style", normalizeHomeLayoutStyle(value)) }

    override var themeStoreMode: String
        get() = prefs.getString("theme_store_mode", ThemeStoreMode.UNSET) ?: ThemeStoreMode.UNSET
        set(value) = prefs.edit { putString("theme_store_mode", value) }

    override var themeStoreUrl: String
        get() = prefs.getString("theme_store_url", ThemeStoreHttp.DEFAULT_THEMES_URL)
            ?.takeIf { it.isNotBlank() }
            ?: ThemeStoreHttp.DEFAULT_THEMES_URL
        set(value) = prefs.edit {
            val trimmed = value.trim()
            putString("theme_store_url", trimmed.ifEmpty { ThemeStoreHttp.DEFAULT_THEMES_URL })
        }

    override var themeGithubProxy: String
        get() = prefs.getString("theme_github_proxy", ThemeDownloader.DEFAULT_GITHUB_PROXY)
            ?: ThemeDownloader.DEFAULT_GITHUB_PROXY
        set(value) = prefs.edit {
            putString("theme_github_proxy", value.trim())
        }

    override var enablePredictiveBack: Boolean
        get() = prefs.getBoolean("enable_predictive_back", false)
        set(value) = prefs.edit { putBoolean("enable_predictive_back", value) }

    override var enableSwipeDismiss: Boolean
        get() = prefs.getBoolean("enable_swipe_dismiss", true)
        set(value) = prefs.edit { putBoolean("enable_swipe_dismiss", value) }

    override var pagerInterceptionMode: Int
        get() = prefs.getInt("pager_interception_mode", 1).let { if (it == 1) 1 else 0 }
        set(value) = prefs.edit { putInt("pager_interception_mode", if (value == 1) 1 else 0) }

    override var enableBlur: Boolean
        get() = prefs.getBoolean("enable_blur", true)
        set(value) = prefs.edit { putBoolean("enable_blur", value) }

    override var enableFloatingBottomBar: Boolean
        get() = prefs.getBoolean("enable_floating_bottom_bar", false)
        set(value) = prefs.edit { putBoolean("enable_floating_bottom_bar", value) }

    override var enableFloatingBottomBarBlur: Boolean
        get() = prefs.getBoolean("enable_floating_bottom_bar_blur", false)
        set(value) = prefs.edit { putBoolean("enable_floating_bottom_bar_blur", value) }

    override var enableNavigationBadge: Boolean
        get() = prefs.getBoolean("enable_navigation_badge", true)
        set(value) = prefs.edit { putBoolean("enable_navigation_badge", value) }

    override var enableFileManager: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_FILE_MANAGER, false)
        set(value) {
            prefs.edit { putBoolean(KEY_ENABLE_FILE_MANAGER, value) }
            setFileManagerEntryEnabled(value)
        }

    override var enableTerminal: Boolean
        get() = prefs.getBoolean(KEY_ENABLE_TERMINAL, false)
        set(value) = prefs.edit { putBoolean(KEY_ENABLE_TERMINAL, value) }

    /** Reconcile the persisted preference with the manifest entry at startup. */
    fun syncFeatureComponents() {
        setFileManagerEntryEnabled(enableFileManager)
    }

    private fun setFileManagerEntryEnabled(enabled: Boolean) {
        runCatching {
            ksuApp.packageManager.setComponentEnabledSetting(
                ComponentName(ksuApp.packageName, FILE_MANAGER_ALIAS_CLASS),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }.onFailure { Log.e("Settings", "failed to change file-manager entry state to $enabled", it) }
    }

    override var navigationRailExpanded: Boolean
        get() = prefs.getBoolean("nav_rail_expanded", false)
        set(value) = prefs.edit { putBoolean("nav_rail_expanded", value) }

    override var pageScale: Float
        get() = prefs.getFloat("page_scale", 1.0f)
        set(value) = prefs.edit { putFloat("page_scale", value) }

    override var moduleDescriptionMaxLines: Int
        get() = prefs.getInt("module_description_max_lines", 4)
        set(value) = prefs.edit { putInt("module_description_max_lines", value) }

    override var enableWebDebugging: Boolean
        get() = prefs.getBoolean("enable_web_debugging", false)
        set(value) = prefs.edit { putBoolean("enable_web_debugging", value) }

    override fun isUsbDebuggingEnabled(): Boolean =
        prefs.getBoolean("usb_debugging_enabled", false)

    override fun hasUsbDebuggingPreference(): Boolean = prefs.contains("usb_debugging_enabled")

    override fun setUsbDebuggingEnabled(enabled: Boolean): Boolean {
        val value = if (enabled) 1 else 0
        val ok = runCatching {
            ShellUtils.fastCmdResult(getRootShell(), "settings put global adb_enabled $value")
        }.getOrDefault(false)
        if (ok) prefs.edit { putBoolean("usb_debugging_enabled", enabled) }
        return ok
    }

    override var moduleSortEnabledFirst: Boolean
        get() = prefs.getBoolean("module_sort_enabled_first", false)
        set(value) = prefs.edit { putBoolean("module_sort_enabled_first", value) }

    override var moduleSortActionFirst: Boolean
        get() = prefs.getBoolean("module_sort_action_first", false)
        set(value) = prefs.edit { putBoolean("module_sort_action_first", value) }

    override var moduleRepoSortOrder: String
        get() = RepoSort.fromStored(
            name = prefs.getString("module_repo_sort", null),
            legacyOrdinal = if (prefs.contains("module_repo_sort_order")) prefs.getInt("module_repo_sort_order", 0) else null,
        ).name
        set(value) = prefs.edit {
            putString("module_repo_sort", value)
            remove("module_repo_sort_order")
        }

    override var superuserShowSystemApps: Boolean
        get() = prefs.getBoolean("show_system_apps", false)
        set(value) = prefs.edit { putBoolean("show_system_apps", value) }

    override var superuserShowOnlyPrimaryUserApps: Boolean
        get() = prefs.getBoolean("show_only_primary_user_apps", false)
        set(value) = prefs.edit { putBoolean("show_only_primary_user_apps", value) }

    override var superuserSortOption: Int
        get() = prefs.getInt("superuser_sort_option", 0)
        set(value) = prefs.edit { putInt("superuser_sort_option", value) }

    override var suLogFilters: Set<String>?
        get() = prefs.getStringSet("sulog_filters", null)?.toSet()
        set(filters) = prefs.edit { putStringSet("sulog_filters", filters) }

    override var autoJailbreak: Boolean
        get() = prefs.getBoolean("auto_jailbreak", false)
        set(value) {
            runCatching {
                ksuApp.packageManager.setComponentEnabledSetting(
                    ComponentName(ksuApp, BootCompletedReceiver::class.java),
                    if (value) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }.onFailure {
                Log.e("Settings", "failed to change boot receiver state to $value", it)
            }
            prefs.edit {
                putBoolean("auto_jailbreak", value)
            }
        }

    override var useSoftReboot: Boolean
        get() = prefs.getBoolean(KEY_USE_SOFT_REBOOT, false)
        set(value) = prefs.edit { putBoolean(KEY_USE_SOFT_REBOOT, value) }

    override val intentToken: String
        get() {
        val existing = prefs.getString(INTENT_TOKEN_KEY, null)
        if (!existing.isNullOrBlank()) return existing
        val token = ByteArray(32).also(secureRandom::nextBytes)
            .joinToString(separator = "") { "%02x".format(it) }
        prefs.edit { putString(INTENT_TOKEN_KEY, token) }
        return token
    }

    override suspend fun getSuCompatStatus(): String = getFeatureStatus("su_compat")

    override suspend fun getSuCompatPersistValue(): Long? = getFeaturePersistValue("su_compat")

    override fun isSuEnabled(): Boolean = Natives.isSuEnabled()

    override fun setSuEnabled(enabled: Boolean): Boolean = Natives.setSuEnabled(enabled)

    override fun setSuCompatModePref(mode: Int) = prefs.edit { putInt("su_compat_mode", mode) }

    override fun getSuCompatModePref(): Int = prefs.getInt("su_compat_mode", 0)

    override suspend fun getKernelUmountStatus(): String = getFeatureStatus("kernel_umount")

    override fun isKernelUmountEnabled(): Boolean = Natives.isKernelUmountEnabled()

    override fun setKernelUmountEnabled(enabled: Boolean): Boolean = Natives.setKernelUmountEnabled(enabled)

    override suspend fun getSelinuxHideStatus(): String = getFeatureStatus("selinux_hide")

    override fun isSelinuxHideEnabled(): Boolean = Natives.isSelinuxHideEnabled()

    override fun setSelinuxHideEnabled(enabled: Boolean): Int = Natives.setSelinuxHideEnabled(enabled)

    override suspend fun getAvcSpoofStatus(): String = getFeatureStatus("avc_spoof")

    override suspend fun getAvcSpoofPersistValue(): Long? = getFeaturePersistValue("avc_spoof")

    override suspend fun getAvcSpoofValue(): Long? = getFeatureValue("avc_spoof")

    override fun setAvcSpoofEnabled(enabled: Boolean): Boolean =
        execKsud("feature set avc_spoof ${if (enabled) 1 else 0}", true)

    override suspend fun getSulogStatus(): String = getFeatureStatus("sulog")

    override suspend fun getSulogPersistValue(): Long? = getFeaturePersistValue("sulog")

    override suspend fun getSulogValue(): Long? = getFeatureValue("sulog")

    override fun setSulogEnabled(enabled: Boolean): Boolean = execKsud("feature set sulog ${if (enabled) 1 else 0}", true)

    override suspend fun getAdbRootStatus(): String = getFeatureStatus("adb_root")

    override suspend fun getAdbRootPersistValue(): Long? = getFeaturePersistValue("adb_root")

    override suspend fun getAdbRootValue(): Long? = getFeatureValue("adb_root")

    override fun setAdbRootEnabled(enabled: Boolean): Boolean =
        if (execKsud("feature set adb_root ${if (enabled) 1 else 0}", true)) {
            ShellUtils.fastCmd(getRootShell(), "setprop ctl.restart adbd")
            true
        } else {
            false
        }

    override suspend fun getShellSuAdbOnlyStatus(): String = getFeatureStatus("shell_su_adb_only")

    override suspend fun getShellSuAdbOnlyPersistValue(): Long? = getFeaturePersistValue("shell_su_adb_only")

    override suspend fun getShellSuAdbOnlyValue(): Long? = getFeatureValue("shell_su_adb_only")

    override fun setShellSuAdbOnlyEnabled(enabled: Boolean): Boolean =
        execKsud("feature set shell_su_adb_only ${if (enabled) 1 else 0}", true)

    override fun isDefaultUmountModules(): Boolean = Natives.isDefaultUmountModules()

    override fun setDefaultUmountModules(enabled: Boolean): Boolean = Natives.setDefaultUmountModules(enabled)

    override fun isLkmMode(): Boolean = Natives.isLkmMode

    override fun execKsudFeatureSave() {
        execKsud("feature save", true)
    }
}
