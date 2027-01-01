use std::os::fd::RawFd;

use anyhow::Result;

use crate::ksu_uapi;

pub use ksu_core::supercall::{
    FeatureState, check_kernel_fastbootd, check_kernel_safemode, claim_inherited_driver_fd,
    ensure_uapi_version_matched, get_info, get_version, is_late_load, is_lkm, is_preinit_supported,
    report_boot_complete, report_module_mounted, report_post_fs_data, runtime_mode, uapi_version,
};

pub fn setup_sigsys_handler() {
    ksu_core::driver::set_mode(ksu_core::driver::DriverFdMode::ScanOrReboot);
    ksu_core::driver::setup_sigsys_handler();
}

pub fn grant_root() -> Result<()> {
    ksu_core::supercall::grant_root().map_err(Into::into)
}

pub fn report_services() -> Result<bool> {
    ksu_core::supercall::report_services().map_err(Into::into)
}

pub fn set_sepolicy(payload: *const u8, payload_len: u64) -> Result<i32> {
    ksu_core::supercall::set_sepolicy(payload, payload_len).map_err(Into::into)
}

/// Get feature value and support status from kernel
pub fn get_feature(feature_id: u32) -> Result<FeatureState> {
    ksu_core::supercall::get_feature(feature_id).map_err(Into::into)
}

/// Set feature value in kernel
pub fn set_feature(feature_id: u32, value: u64) -> Result<()> {
    ksu_core::supercall::set_feature(feature_id, value).map_err(Into::into)
}

pub fn get_wrapped_fd(fd: RawFd) -> Result<RawFd> {
    ksu_core::supercall::get_wrapped_fd(fd).map_err(Into::into)
}

pub fn get_sulog_fd() -> Result<RawFd> {
    ksu_core::supercall::get_sulog_fd().map_err(Into::into)
}

#[allow(dead_code)]
pub fn get_uid_policy_snapshot(
    cmd: &mut ksu_uapi::ksu_get_uid_policy_snapshot_cmd,
    entries: &mut [ksu_uapi::ksu_uid_policy],
) -> Result<()> {
    ksu_core::supercall::get_uid_policy_snapshot(cmd, entries).map_err(Into::into)
}

#[allow(dead_code)]
pub fn get_uid_policy_event_fd(generation: u64) -> Result<RawFd> {
    ksu_core::supercall::get_uid_policy_event_fd(generation).map_err(Into::into)
}

/// Get mark status for a process (pid=0 returns total marked count)
pub fn mark_get(pid: i32) -> Result<u32> {
    ksu_core::supercall::mark_get(pid).map_err(Into::into)
}

/// Mark a process (pid=0 marks all processes)
pub fn mark_set(pid: i32) -> Result<()> {
    ksu_core::supercall::mark_set(pid).map_err(Into::into)
}

/// Unmark a process (pid=0 unmarks all processes)
pub fn mark_unset(pid: i32) -> Result<()> {
    ksu_core::supercall::mark_unset(pid).map_err(Into::into)
}

/// Refresh mark for all running processes
pub fn mark_refresh() -> Result<()> {
    ksu_core::supercall::mark_refresh().map_err(Into::into)
}

pub fn nuke_ext4_sysfs(mnt: &str) -> Result<()> {
    ksu_core::supercall::nuke_ext4_sysfs(mnt).map_err(Into::into)
}

/// Wipe all entries from umount list
pub fn umount_list_wipe() -> Result<()> {
    ksu_core::supercall::umount_list_wipe().map_err(Into::into)
}

/// Add mount point to umount list
pub fn umount_list_add(path: &str, flags: u32) -> Result<()> {
    ksu_core::supercall::umount_list_add(path, flags).map_err(Into::into)
}

/// Delete mount point from umount list
pub fn umount_list_del(path: &str) -> Result<()> {
    ksu_core::supercall::umount_list_del(path).map_err(Into::into)
}

/// Set current process's process group to init_group (pgid = 0)
pub fn set_init_pgrp() -> Result<()> {
    ksu_core::supercall::set_init_pgrp().map_err(Into::into)
}

/// Look up the addresses of kernel symbols, exported or not.
///
/// Returns one entry per name, `None` when the running kernel has no such
/// symbol.
pub fn lookup_symbols(names: &[&str]) -> Result<Vec<Option<u64>>> {
    ksu_core::supercall::lookup_symbols(names).map_err(Into::into)
}

pub fn set_ksu_no_new_privs() -> Result<()> {
    ksu_core::supercall::set_ksu_no_new_privs().map_err(Into::into)
}

/// Lists PIDs holding KernelSU driver, wrapper or UID-policy file descriptors.
pub fn get_fd_holders() -> Result<Vec<i32>> {
    ksu_core::supercall::get_fd_holders().map_err(Into::into)
}

/// Ensures the kernel module is present in the modules list before unload.
pub fn restore_module_list() -> Result<()> {
    ksu_core::supercall::restore_module_list().map_err(Into::into)
}
