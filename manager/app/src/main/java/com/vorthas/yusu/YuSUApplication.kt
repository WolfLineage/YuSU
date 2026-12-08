package com.vorthas.yusu

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.UserManager
import android.system.Os
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.data.susfs.SusfsRepository
import com.vorthas.yusu.media.MusicConfig
import com.vorthas.yusu.media.MusicManager
import com.vorthas.yusu.media.SoundEffectConfig
import com.vorthas.yusu.media.VibrationConfig
import com.vorthas.yusu.media.VisualMediaConfig
import com.vorthas.yusu.ui.component.material.SliderTrackConfig
import com.vorthas.yusu.ui.theme.FontConfig
import com.vorthas.yusu.ui.viewmodel.SuperUserViewModel
import com.vorthas.yusu.wallpaper.WallpaperConfig
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.File
import java.util.Locale

lateinit var ksuApp: YuSUApplication

class YuSUApplication : Application(), ViewModelStoreOwner {

    companion object {
        fun setEnableOnBackInvokedCallback(appInfo: ApplicationInfo, enable: Boolean) {
            runCatching {
                val applicationInfoClass = ApplicationInfo::class.java
                val method = applicationInfoClass.getDeclaredMethod("setEnableOnBackInvokedCallback", Boolean::class.javaPrimitiveType)
                method.isAccessible = true
                method.invoke(appInfo, enable)
            }
        }
    }

    lateinit var okhttpClient: OkHttpClient
    val updateHttpClient: OkHttpClient by lazy {
        okhttpClient.newBuilder().dispatcher(Dispatcher()).build()
    }
    private val appViewModelStore by lazy { ViewModelStore() }

    private fun isUserUnlocked(): Boolean =
        getSystemService(UserManager::class.java)?.isUserUnlocked == true

    override fun onCreate() {
        super.onCreate()
        ksuApp = this
        SettingsRepositoryImpl().syncFeatureComponents()

        if (!isUserUnlocked()) {
            return
        }

        // Load persisted wallpaper, surface, font, slider, and media configurations before UI composition.
        WallpaperConfig.load(this)
        FontConfig.load(this)
        VisualMediaConfig.load(this)
        MusicConfig.load(this)
        SoundEffectConfig.load(this)
        VibrationConfig.load(this)
        SliderTrackConfig.load(this)
        MusicManager.init(this)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val enable = SettingsRepositoryImpl().enablePredictiveBack
            HiddenApiBypass.addHiddenApiExemptions("Landroid/content/pm/ApplicationInfo;->setEnableOnBackInvokedCallback")
            setEnableOnBackInvokedCallback(applicationInfo, enable)
        }

        val superUserViewModel = ViewModelProvider(this)[SuperUserViewModel::class.java]
        superUserViewModel.loadAppList()

        val webroot = File(dataDir, "webroot")
        if (!webroot.exists()) {
            webroot.mkdir()
        }

        // Provide working env for rust's temp_dir()
        Os.setenv("TMPDIR", cacheDir.absolutePath, true)

        // Install the bundled SuSFS LKM engine and boot hooks outside the main thread.
        // The repository is idempotent and preserves user configuration on upgrades.
        Thread {
            if (SusfsRepository.isIntegrationEnabled()) {
                SusfsRepository.install()
                // On the first boot after an LKM patch the post-fs-data hook runs before
                // the engine is installed and skips loading. Load it here so SuSFS does
                // not stay "inactive" until a second reboot.
                SusfsRepository.ensureLoadedOnBoot()
            }
        }.apply { isDaemon = true; name = "susfs-install" }.start()

        okhttpClient =
            OkHttpClient.Builder().cache(Cache(File(cacheDir, "okhttp"), 10 * 1024 * 1024))
                .addInterceptor { block ->
                    block.proceed(
                        block.request().newBuilder()
                            .header("User-Agent", "YuSU/${BuildConfig.VERSION_CODE}")
                            .header("Accept-Language", Locale.getDefault().toLanguageTag()).build()
                    )
                }.build()
    }

    override val viewModelStore: ViewModelStore
        get() = appViewModelStore
}
