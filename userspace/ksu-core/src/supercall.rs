use std::io;
use std::sync::OnceLock;

use crate::{driver, profile, uapi};

static INFO_CACHE: OnceLock<uapi::ksu_get_info_cmd> = OnceLock::new();

/// Kernel feature state returned by `KSU_IOCTL_GET_FEATURE`.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct FeatureState {
    pub value: u64,
    pub supported: bool,
    /// Forced by boot config (`ksu_config`), the kernel refuses to change it.
    pub forced: bool,
}

/// Queries kernel info via `KSU_IOCTL_GET_INFO` (falling back to legacy ioctl).
/// Only caches the result once `version != 0` so early initialization failures
/// do not permanently poison the cache.
pub fn get_info() -> uapi::ksu_get_info_cmd {
    if let Some(&cached) = INFO_CACHE.get() {
        return cached;
    }

    let mut cmd = uapi::ksu_get_info_cmd {
        version: 0,
        flags: 0,
        features: 0,
        uapi_version: 0,
    };
    if driver::ksuctl(uapi::KSU_IOCTL_GET_INFO, &raw mut cmd).is_err() {
        let _ = driver::ksuctl(uapi::KSU_IOCTL_GET_INFO_LEGACY, &raw mut cmd);
        cmd.uapi_version = 0;
    }
    if cmd.version != 0 {
        let _ = INFO_CACHE.set(cmd);
    }
    cmd
}

pub fn get_version() -> i32 {
    get_info().version as i32
}

pub fn get_kernel_uapi_version() -> u32 {
    get_info().uapi_version
}

pub const fn get_manager_uapi_version() -> u32 {
    uapi::KERNEL_SU_UAPI_VERSION
}

pub fn get_allow_list_count() -> u32 {
    let mut cmd = uapi::ksu_new_get_allow_list_cmd {
        count: 0,
        total_count: 0,
        uids: uapi::__IncompleteArrayField::new(),
    };
    if driver::ksuctl(uapi::KSU_IOCTL_NEW_GET_ALLOW_LIST, &raw mut cmd).is_ok() {
        u32::from(cmd.total_count)
    } else {
        0
    }
}

pub fn is_safe_mode() -> bool {
    let mut cmd = uapi::ksu_check_safemode_cmd { in_safe_mode: 0 };
    let _ = driver::ksuctl(uapi::KSU_IOCTL_CHECK_SAFEMODE, &raw mut cmd);
    cmd.in_safe_mode != 0
}

pub fn is_lkm_mode() -> bool {
    let info = get_info();
    if info.version > 0 {
        return (info.flags & uapi::KSU_GET_INFO_FLAG_LKM) != 0;
    }
    (driver::legacy_get_info().1 as u32 & uapi::KSU_GET_INFO_FLAG_LKM) != 0
}

pub fn is_lkm_bundled() -> bool {
    let info = get_info();
    (info.flags & uapi::KSU_GET_INFO_FLAG_LKM) != 0
        && (info.flags & uapi::KSU_GET_INFO_FLAG_BUNDLED) != 0
}

pub fn is_late_load_mode() -> bool {
    let info = get_info();
    info.version > 0 && (info.flags & uapi::KSU_GET_INFO_FLAG_LATE_LOAD) != 0
}

pub fn is_manager() -> bool {
    let info = get_info();
    if info.version > 0 {
        return (info.flags & uapi::KSU_GET_INFO_FLAG_MANAGER) != 0;
    }
    driver::legacy_get_info().0 > 0
}

pub fn is_pr_build() -> bool {
    let info = get_info();
    info.version > 0 && (info.flags & uapi::KSU_GET_INFO_FLAG_PR_BUILD) != 0
}

pub fn uid_should_umount(uid: u32) -> bool {
    let mut cmd = uapi::ksu_uid_should_umount_cmd {
        uid,
        should_umount: 0,
    };
    let _ = driver::ksuctl(uapi::KSU_IOCTL_UID_SHOULD_UMOUNT, &raw mut cmd);
    cmd.should_umount != 0
}

pub fn get_app_profile(key: &str, uid: i32) -> io::Result<uapi::app_profile> {
    let mut cmd: uapi::ksu_get_app_profile_cmd = unsafe { std::mem::zeroed() };
    cmd.profile.version = uapi::KSU_APP_PROFILE_VER;
    cmd.profile.curr_uid = uid;
    profile::copy_cstr_checked("key", key, &mut cmd.profile.key)
        .map_err(|err| io::Error::new(io::ErrorKind::InvalidInput, err))?;

    driver::ksuctl(uapi::KSU_IOCTL_GET_APP_PROFILE, &raw mut cmd)?;
    Ok(cmd.profile)
}

pub fn set_app_profile(profile: &uapi::app_profile) -> io::Result<()> {
    let mut cmd = uapi::ksu_set_app_profile_cmd { profile: *profile };
    driver::ksuctl(uapi::KSU_IOCTL_SET_APP_PROFILE, &raw mut cmd)?;
    Ok(())
}

/// Gets feature value and support flags from kernel, preserving OS errno on failure.
pub fn get_feature(feature_id: u32) -> io::Result<FeatureState> {
    let mut cmd = uapi::ksu_get_feature_cmd {
        feature_id,
        value: 0,
        supported: 0,
    };
    driver::ksuctl(uapi::KSU_IOCTL_GET_FEATURE, &raw mut cmd)?;
    let flags = u32::from(cmd.supported);
    Ok(FeatureState {
        value: cmd.value,
        supported: flags & uapi::KSU_FEATURE_FLAG_SUPPORTED != 0,
        forced: flags & uapi::KSU_FEATURE_FLAG_FORCED != 0,
    })
}

/// Sets feature value in kernel, preserving exact `raw_os_error()` on failure.
pub fn set_feature(feature_id: u32, value: u64) -> io::Result<()> {
    let mut cmd = uapi::ksu_set_feature_cmd { feature_id, value };
    driver::ksuctl(uapi::KSU_IOCTL_SET_FEATURE, &raw mut cmd)?;
    Ok(())
}

fn is_feature_enabled(feature_id: u32) -> bool {
    get_feature(feature_id).is_ok_and(|state| state.supported && state.value != 0)
}

pub fn is_su_enabled() -> bool {
    is_feature_enabled(uapi::ksu_feature_id_KSU_FEATURE_SU_COMPAT)
}

pub fn set_su_enabled(enabled: bool) -> bool {
    set_feature(
        uapi::ksu_feature_id_KSU_FEATURE_SU_COMPAT,
        u64::from(enabled),
    )
    .is_ok()
}

pub fn is_kernel_umount_enabled() -> bool {
    is_feature_enabled(uapi::ksu_feature_id_KSU_FEATURE_KERNEL_UMOUNT)
}

pub fn set_kernel_umount_enabled(enabled: bool) -> bool {
    set_feature(
        uapi::ksu_feature_id_KSU_FEATURE_KERNEL_UMOUNT,
        u64::from(enabled),
    )
    .is_ok()
}

pub fn is_selinux_hide_enabled() -> bool {
    is_feature_enabled(uapi::ksu_feature_id_KSU_FEATURE_SELINUX_HIDE)
}

pub fn set_selinux_hide_enabled(enabled: bool) -> i32 {
    match set_feature(
        uapi::ksu_feature_id_KSU_FEATURE_SELINUX_HIDE,
        u64::from(enabled),
    ) {
        Ok(()) => 0,
        Err(err) => -err.raw_os_error().unwrap_or(libc::EIO),
    }
}

pub fn is_module_list_hide_enabled() -> bool {
    is_feature_enabled(uapi::ksu_feature_id_KSU_FEATURE_MODULE_LIST_HIDE)
}

pub fn set_module_list_hide_enabled(enabled: bool) -> bool {
    set_feature(
        uapi::ksu_feature_id_KSU_FEATURE_MODULE_LIST_HIDE,
        u64::from(enabled),
    )
    .is_ok()
}

#[cfg(feature = "ksud-calls")]
mod ksud_calls {
    use std::ffi::CString;
    use std::io;
    use std::os::fd::RawFd;

    use anyhow::bail;

    use super::{get_info, is_safe_mode};
    use crate::{driver, uapi};

    pub use crate::driver::{claim_inherited_driver_fd, setup_sigsys_handler};

    pub const fn uapi_version() -> u32 {
        uapi::KERNEL_SU_UAPI_VERSION
    }

    pub fn is_lkm() -> bool {
        get_info().flags & uapi::KSU_GET_INFO_FLAG_LKM != 0
    }

    pub fn is_late_load() -> bool {
        get_info().flags & uapi::KSU_GET_INFO_FLAG_LATE_LOAD != 0
    }

    /// Whether the kernel runs module preinit actions on boot.
    pub fn is_preinit_supported() -> bool {
        get_info().flags & uapi::KSU_GET_INFO_FLAG_PREINIT != 0
    }

    pub fn runtime_mode() -> &'static str {
        if is_late_load() {
            "late-load"
        } else if is_lkm() {
            "lkm"
        } else {
            "built-in"
        }
    }

    pub fn ensure_uapi_version_matched() -> anyhow::Result<()> {
        let kernel_uapi = get_info().uapi_version;
        let userspace_uapi = uapi_version();
        if kernel_uapi != userspace_uapi {
            bail!(
                "UAPI version mismatch: kernel={kernel_uapi}, ksud={userspace_uapi}. Please update KernelSU!"
            );
        }
        Ok(())
    }

    pub fn check_kernel_safemode() -> bool {
        is_safe_mode()
    }

    /// Checks whether the kernel requested a fastbootd rescue reboot.
    pub fn check_kernel_fastbootd() -> bool {
        let mut cmd = uapi::ksu_check_fastbootd_cmd { requested: 0 };
        let _ = driver::ksuctl(uapi::KSU_IOCTL_CHECK_FASTBOOTD, &raw mut cmd);
        cmd.requested != 0
    }

    pub fn grant_root() -> io::Result<()> {
        driver::ksuctl(uapi::KSU_IOCTL_GRANT_ROOT, std::ptr::null_mut::<u8>())?;
        Ok(())
    }

    fn report_event(event: u32) {
        let mut cmd = uapi::ksu_report_event_cmd { event };
        let _ = driver::ksuctl(uapi::KSU_IOCTL_REPORT_EVENT, &raw mut cmd);
    }

    pub fn report_post_fs_data() {
        report_event(uapi::EVENT_POST_FS_DATA);
    }

    pub fn report_services() -> io::Result<bool> {
        let mut cmd = uapi::ksu_report_event_cmd {
            event: uapi::EVENT_SERVICES,
        };
        Ok(driver::ksuctl(uapi::KSU_IOCTL_REPORT_EVENT, &raw mut cmd)? == 1)
    }

    pub fn report_boot_complete() {
        report_event(uapi::EVENT_BOOT_COMPLETED);
    }

    pub fn report_module_mounted() {
        report_event(uapi::EVENT_MODULE_MOUNTED);
    }

    pub fn set_sepolicy(payload: *const u8, payload_len: u64) -> io::Result<i32> {
        let mut ioctl_cmd = uapi::ksu_set_sepolicy_cmd {
            data_len: payload_len,
            data: payload as u64,
        };
        driver::ksuctl(uapi::KSU_IOCTL_SET_SEPOLICY, &raw mut ioctl_cmd)
    }

    pub fn get_wrapped_fd(fd: RawFd) -> io::Result<RawFd> {
        let mut cmd = uapi::ksu_get_wrapper_fd_cmd {
            fd: fd as u32,
            flags: 0,
        };
        driver::ksuctl(uapi::KSU_IOCTL_GET_WRAPPER_FD, &raw mut cmd)
    }

    pub fn get_sulog_fd() -> io::Result<RawFd> {
        let mut cmd = uapi::ksu_get_sulog_fd_cmd { flags: 0 };
        driver::ksuctl(uapi::KSU_IOCTL_GET_SULOG_FD, &raw mut cmd)
    }

    /// Captures a UID policy snapshot into the caller-provided entry buffer.
    pub fn get_uid_policy_snapshot(
        cmd: &mut uapi::ksu_get_uid_policy_snapshot_cmd,
        entries: &mut [uapi::ksu_uid_policy],
    ) -> io::Result<()> {
        cmd.entries = entries.as_mut_ptr() as u64;
        cmd.capacity = u32::try_from(entries.len()).map_err(|_| {
            io::Error::new(io::ErrorKind::InvalidInput, "too many UID policy entries")
        })?;
        cmd.reserved = [0; 3];
        driver::ksuctl(uapi::KSU_IOCTL_GET_UID_POLICY_SNAPSHOT, cmd)?;
        Ok(())
    }

    /// Returns a CLOEXEC fd that becomes readable when the UID policy generation changes.
    pub fn get_uid_policy_event_fd(generation: u64) -> io::Result<RawFd> {
        let mut cmd = uapi::ksu_get_uid_policy_event_fd_cmd {
            generation,
            flags: 0,
            reserved: 0,
        };
        driver::ksuctl(uapi::KSU_IOCTL_GET_UID_POLICY_EVENT_FD, &raw mut cmd)
    }

    /// Gets mark status for a process (`pid=0` returns total marked count).
    pub fn mark_get(pid: i32) -> io::Result<u32> {
        let mut cmd = uapi::ksu_manage_mark_cmd {
            operation: uapi::KSU_MARK_GET,
            pid,
            result: 0,
        };
        driver::ksuctl(uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
        Ok(cmd.result)
    }

    /// Marks a process (`pid=0` marks all processes).
    pub fn mark_set(pid: i32) -> io::Result<()> {
        let mut cmd = uapi::ksu_manage_mark_cmd {
            operation: uapi::KSU_MARK_MARK,
            pid,
            result: 0,
        };
        driver::ksuctl(uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
        Ok(())
    }

    /// Unmarks a process (`pid=0` unmarks all processes).
    pub fn mark_unset(pid: i32) -> io::Result<()> {
        let mut cmd = uapi::ksu_manage_mark_cmd {
            operation: uapi::KSU_MARK_UNMARK,
            pid,
            result: 0,
        };
        driver::ksuctl(uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
        Ok(())
    }

    /// Refreshes marks for all running processes.
    pub fn mark_refresh() -> io::Result<()> {
        let mut cmd = uapi::ksu_manage_mark_cmd {
            operation: uapi::KSU_MARK_REFRESH,
            pid: 0,
            result: 0,
        };
        driver::ksuctl(uapi::KSU_IOCTL_MANAGE_MARK, &raw mut cmd)?;
        Ok(())
    }

    pub fn nuke_ext4_sysfs(mnt: &str) -> io::Result<()> {
        let c_mnt =
            CString::new(mnt).map_err(|err| io::Error::new(io::ErrorKind::InvalidInput, err))?;
        let mut ioctl_cmd = uapi::ksu_nuke_ext4_sysfs_cmd {
            arg: c_mnt.as_ptr() as u64,
        };
        driver::ksuctl(uapi::KSU_IOCTL_NUKE_EXT4_SYSFS, &raw mut ioctl_cmd)?;
        Ok(())
    }

    /// Wipes all entries from the try-umount list.
    pub fn umount_list_wipe() -> io::Result<()> {
        let mut cmd = uapi::ksu_add_try_umount_cmd {
            arg: 0,
            flags: 0,
            mode: uapi::KSU_UMOUNT_WIPE,
        };
        driver::ksuctl(uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
        Ok(())
    }

    /// Adds a mount point to the try-umount list.
    pub fn umount_list_add(path: &str, flags: u32) -> io::Result<()> {
        let c_path =
            CString::new(path).map_err(|err| io::Error::new(io::ErrorKind::InvalidInput, err))?;
        let mut cmd = uapi::ksu_add_try_umount_cmd {
            arg: c_path.as_ptr() as u64,
            flags,
            mode: uapi::KSU_UMOUNT_ADD,
        };
        driver::ksuctl(uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
        Ok(())
    }

    /// Deletes a mount point from the try-umount list.
    pub fn umount_list_del(path: &str) -> io::Result<()> {
        let c_path =
            CString::new(path).map_err(|err| io::Error::new(io::ErrorKind::InvalidInput, err))?;
        let mut cmd = uapi::ksu_add_try_umount_cmd {
            arg: c_path.as_ptr() as u64,
            flags: 0,
            mode: uapi::KSU_UMOUNT_DEL,
        };
        driver::ksuctl(uapi::KSU_IOCTL_ADD_TRY_UMOUNT, &raw mut cmd)?;
        Ok(())
    }

    /// Sets current process's process group to `init_group` (`pgid = 0`).
    pub fn set_init_pgrp() -> io::Result<()> {
        driver::ksuctl(uapi::KSU_IOCTL_SET_INIT_PGRP, std::ptr::null_mut::<u8>())?;
        Ok(())
    }

    /// Looks up the addresses of kernel symbols, exported or not.
    pub fn lookup_symbols(names: &[&str]) -> io::Result<Vec<Option<u64>>> {
        let mut result = Vec::with_capacity(names.len());
        for chunk in names.chunks(uapi::KSU_LOOKUP_SYMBOLS_MAX as usize) {
            let c_names = chunk
                .iter()
                .map(|name| {
                    CString::new(*name)
                        .map_err(|err| io::Error::new(io::ErrorKind::InvalidInput, err))
                })
                .collect::<io::Result<Vec<_>>>()?;
            let ptrs: Vec<u64> = c_names.iter().map(|name| name.as_ptr() as u64).collect();
            let mut addrs = vec![0u64; chunk.len()];
            let mut cmd = uapi::ksu_lookup_symbols_cmd {
                names: ptrs.as_ptr() as u64,
                addrs: addrs.as_mut_ptr() as u64,
                count: chunk.len() as u32,
                flags: 0,
            };
            driver::ksuctl(uapi::KSU_IOCTL_LOOKUP_SYMBOLS, &raw mut cmd)?;
            result.extend(addrs.into_iter().map(|addr| (addr != 0).then_some(addr)));
        }
        Ok(result)
    }

    pub fn set_ksu_no_new_privs() -> io::Result<()> {
        let result = driver::ksuctl(
            uapi::KSU_IOCTL_DISABLE_ESCAPE_TO_ROOT,
            std::ptr::null_mut::<u8>(),
        )?;
        if result != 0 {
            return Err(io::Error::other(format!("unexpected result: {result}")));
        }
        Ok(())
    }

    /// Reinserts the kernel module into the kernel's modules list if hidden.
    pub fn restore_module_list() -> io::Result<()> {
        driver::ksuctl(
            uapi::KSU_IOCTL_RESTORE_MODULE_LIST,
            std::ptr::null_mut::<u8>(),
        )?;
        Ok(())
    }

    /// Lists PIDs holding `KernelSU` driver, wrapper or UID-policy fds (root only).
    /// Retries with a larger buffer when the returned count exceeds capacity.
    pub fn get_fd_holders() -> io::Result<Vec<i32>> {
        let mut capacity: u32 = 256;
        loop {
            let mut pids = vec![0i32; capacity as usize];
            let mut cmd = uapi::ksu_get_fd_holders_cmd {
                pids: pids.as_mut_ptr() as u64,
                capacity,
                count: 0,
            };
            driver::ksuctl(uapi::KSU_IOCTL_GET_FD_HOLDERS, &raw mut cmd)?;
            if cmd.count <= capacity {
                pids.truncate(cmd.count as usize);
                return Ok(pids);
            }
            capacity = cmd.count;
        }
    }
}

#[cfg(feature = "ksud-calls")]
pub use ksud_calls::*;
