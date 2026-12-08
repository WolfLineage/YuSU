package com.vorthas.yusu.ui.viewmodel

import android.os.Build
import android.os.SystemClock
import android.system.Os
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vorthas.yusu.BuildConfig
import com.vorthas.yusu.Natives
import com.vorthas.yusu.data.repository.SettingsRepository
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.getKernelVersion
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.ui.screen.home.HomeUiState
import com.vorthas.yusu.ui.screen.home.SystemInfo
import com.vorthas.yusu.ui.screen.home.getManagerVersion
import com.vorthas.yusu.ui.util.checkNewVersion
import com.vorthas.yusu.ui.util.getModuleCount
import com.vorthas.yusu.ui.util.getSELinuxStatusRaw
import com.vorthas.yusu.ui.util.getSuperuserCount
import com.vorthas.yusu.ui.util.module.LatestVersionInfo
import com.vorthas.yusu.ui.util.resolveDeviceName
import com.vorthas.yusu.ui.util.rootAvailable

class HomeViewModel(
    private val settingsRepo: SettingsRepository = SettingsRepositoryImpl()
) : ViewModel() {

    private companion object {
        const val UPDATE_CHECK_INTERVAL_MILLIS = 60 * 60 * 1_000L
        const val UPDATE_RETRY_INTERVAL_MILLIS = 5 * 60 * 1_000L
    }

    private val _uiState = MutableStateFlow(buildState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var updateCheckInProgress = false
    private var nextUpdateCheckAt = 0L

    fun refresh() {
        viewModelScope.launch {
            val baseState = withContext(Dispatchers.IO) {
                val base = buildState()
                if (Natives.isFullFeatured() && base.isRootAvailable) {
                    base.copy(
                        superuserCount = getSuperuserCount(),
                        moduleCount = getModuleCount(),
                    )
                } else {
                    base
                }
            }
            _uiState.update { baseState.copy(latestVersionInfo = it.latestVersionInfo) }
            if (!baseState.checkUpdateEnabled || updateCheckInProgress ||
                SystemClock.elapsedRealtime() < nextUpdateCheckAt
            ) return@launch

            updateCheckInProgress = true
            try {
                val latestVersionInfo = checkNewVersion()
                val interval = if (latestVersionInfo.versionCode > 0) {
                    _uiState.update { it.copy(latestVersionInfo = latestVersionInfo) }
                    UPDATE_CHECK_INTERVAL_MILLIS
                } else {
                    UPDATE_RETRY_INTERVAL_MILLIS
                }
                nextUpdateCheckAt = SystemClock.elapsedRealtime() + interval
            } finally {
                updateCheckInProgress = false
            }
        }
    }

    private fun buildState(): HomeUiState {
        val kernelVersion = getKernelVersion()
        val isManager = Natives.isManager
        val ksuVersion = if (isManager) Natives.version else null
        val kernelUAPIVersion = if (isManager) Natives.kernelUAPIVersion else null
        val managerUAPIVersion = Natives.managerUAPIVersion
        val lkmMode = ksuVersion?.let { if (kernelVersion.isGKI()) Natives.isLkmMode else null }
        val isRootAvailable = rootAvailable()
        val managerVersion = getManagerVersion(ksuApp)

        return HomeUiState(
            kernelVersion = kernelVersion,
            ksuVersion = ksuVersion,
            lkmMode = lkmMode,
            isLkmBundled = lkmMode == true && Natives.isLkmBundled,
            isManager = isManager,
            isManagerPrBuild = BuildConfig.IS_PR_BUILD,
            isKernelPrBuild = Natives.isPrBuild,
            requiresNewKernel = isManager && Natives.managerUAPIVersion > Natives.kernelUAPIVersion,
            requiresNewManager = isManager && Natives.managerUAPIVersion < Natives.kernelUAPIVersion,
            kernelUAPIVersion = kernelUAPIVersion,
            managerUAPIVersion = managerUAPIVersion,
            isRootAvailable = isRootAvailable,
            isSafeMode = Natives.isSafeMode,
            isLateLoadMode = Natives.isLateLoadMode,
            checkUpdateEnabled = settingsRepo.checkUpdate,
            latestVersionInfo = LatestVersionInfo(),
            currentManagerVersionCode = managerVersion.versionCode,
            systemInfo = SystemInfo(
                kernelVersion = Os.uname().release,
                managerVersion = "${managerVersion.versionName} (${managerVersion.versionCode}-${managerUAPIVersion})",
                deviceModel = resolveDeviceName(),
                fingerprint = Build.FINGERPRINT,
                selinuxStatus = getSELinuxStatusRaw(),
                seccompStatus = runCatching {
                    Os.prctl(21 /* PR_GET_SECCOMP */, 0, 0, 0, 0)
                }.getOrDefault(-1),
            ),
        )
    }
}
