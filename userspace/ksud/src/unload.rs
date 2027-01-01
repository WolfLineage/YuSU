use anyhow::Result;
use log::{info, warn};
use std::fs;
use std::process::Command;

use crate::utils;

/// Find PIDs of processes running in the KernelSU su domain (u:r:ksu:s0).
/// Returns a list of PIDs excluding our own.
fn find_su_domain_pids() -> Vec<i32> {
    let my_pid = std::process::id() as i32;
    let mut pids = Vec::new();

    let Ok(entries) = fs::read_dir("/proc") else {
        return pids;
    };

    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(pid) = name.to_str().and_then(|s| s.parse::<i32>().ok()) else {
            continue;
        };
        if pid == my_pid {
            continue;
        }

        let attr_path = format!("/proc/{pid}/attr/current");
        if let Ok(context) = fs::read_to_string(&attr_path) {
            let context = context.trim().trim_end_matches('\0');
            if context == "u:r:ksu:s0" {
                pids.push(pid);
            }
        }
    }

    pids
}

/// Generic anon-inode targets used by the kernel's KernelSU descriptors.
/// Driver FDs are additionally verified via the read-only ioctl probe.
const WRAPPER_ANON_TARGET: &str = "anon_inode:[timerfd]";
const UID_POLICY_ANON_TARGET: &str = "anon_inode:[eventfd]";

/// Find PIDs holding KernelSU driver, wrapper or UID policy file descriptors.
/// The kernel supercall walks every process's files_struct and matches file
/// operations directly, so no inode-name scanning is needed.
fn find_ksu_fd_holders() -> Vec<i32> {
    let my_pid = std::process::id() as i32;
    match crate::ksucalls::get_fd_holders() {
        Ok(pids) => pids.into_iter().filter(|pid| *pid != my_pid).collect(),
        Err(error) => {
            warn!("unload: get_fd_holders supercall failed: {error:#}");
            Vec::new()
        }
    }
}

fn kill_pids(pids: &[i32], signal: i32) {
    for &pid in pids {
        unsafe {
            libc::kill(pid, signal);
        }
    }
}

/// Close KernelSU driver, wrapper and UID policy fds held by the current process.
fn close_ksu_fds() {
    let Ok(entries) = fs::read_dir("/proc/self/fd") else {
        return;
    };

    for entry in entries.flatten() {
        let Ok(fd) = entry.file_name().to_string_lossy().parse::<i32>() else {
            continue;
        };
        if fd < 0 {
            continue;
        }
        let Ok(target) = fs::read_link(entry.path()) else {
            continue;
        };
        let target = target.to_string_lossy();
        let is_tracked = (target == ksu_core::driver::DRIVER_ANON_TARGET
            && ksu_core::driver::is_ksu_driver_fd(fd))
            || target == WRAPPER_ANON_TARGET
            || target == UID_POLICY_ANON_TARGET;
        if is_tracked {
            info!("unload: closing fd {fd}");
            unsafe {
                libc::close(fd);
            }
        }
    }
}

pub fn unload() -> Result<()> {
    info!("unload: starting KernelSU unload sequence");

    // 0. Switch cgroups so we don't get killed along with our parent shell
    utils::switch_cgroups();

    // 1. stop (Android init stop command - stops all services)
    info!("unload: stopping Android services...");
    let _ = Command::new("stop").status();

    // 2. Kill all su domain processes and processes holding ksu fds (except ourselves)
    info!("unload: killing su domain processes...");
    let su_pids = find_su_domain_pids();
    if !su_pids.is_empty() {
        info!(
            "unload: found {} su domain processes, sending SIGKILL",
            su_pids.len()
        );
        kill_pids(&su_pids, libc::SIGKILL);
    }

    info!("unload: killing processes holding ksu fds...");
    let fd_pids = find_ksu_fd_holders();
    if !fd_pids.is_empty() {
        info!(
            "unload: found {} processes holding ksu fds, sending SIGKILL",
            fd_pids.len()
        );
        kill_pids(&fd_pids, libc::SIGKILL);
    }

    // 3. Restore the module list entry (if hidden) before unloading, then
    // close all our own KernelSU fds.
    info!("unload: disabling module_list_hide...");
    if let Err(e) =
        crate::ksucalls::set_feature(crate::feature_id::FeatureId::ModuleListHide as u32, 0)
    {
        warn!("unload: failed to disable module_list_hide: {e:#}");
    }
    if let Err(e) = crate::ksucalls::restore_module_list() {
        warn!("unload: failed to restore module list: {e:#}");
    }
    info!("unload: closing all ksu fds...");
    close_ksu_fds();

    // 4. delete_module("kernelsu")
    info!("unload: removing kernelsu module...");
    if let Err(e) = rustix::system::delete_module(c"kernelsu", 0) {
        warn!("unload: delete_module kernelsu failed: {e}");
    }

    // 5. start (Android init start command - restarts all services)
    info!("unload: restarting Android services...");
    let _ = Command::new("start").status();

    // 6. Exit
    info!("unload: done, exiting ksud");
    std::process::exit(0);
}
