use anyhow::{Context, Error, Ok, Result, bail};
use rustix::fs::{Mode, OFlags, open};
use rustix::process::setpgid;
use rustix::stdio::{dup2_stderr, dup2_stdin, dup2_stdout};
use std::{
    ffi::{CStr, CString, c_char, c_void},
    fs::{File, OpenOptions, create_dir_all, remove_file, write},
    io::{
        ErrorKind::{AlreadyExists, NotFound},
        Write,
    },
    path::Path,
    process::Command,
};

use crate::defs::KSU_TEMP_BACKUP_DIR_NAME;
use crate::{assets, boot_patch, defs, ksucalls, module, restorecon};
#[allow(unused_imports)]
use std::fs::{Permissions, set_permissions};
use std::os::unix::prelude::PermissionsExt;

use std::path::PathBuf;

use crate::boot_patch::BootRestoreArgs;

use rustix::{
    process,
    thread::{LinkNameSpaceType, move_into_link_name_space},
};

type PropertyReadCallback = unsafe extern "C" fn(*mut c_void, *const c_char, *const c_char, u32);

unsafe extern "C" {
    fn __system_property_find(name: *const c_char) -> *const c_void;
    fn __system_property_read_callback(
        property_info: *const c_void,
        callback: PropertyReadCallback,
        cookie: *mut c_void,
    );
}

#[macro_export]
macro_rules! debug_select {
    ($debug:expr, $release:expr) => {{
        #[cfg(debug_assertions)]
        {
            $debug
        }
        #[cfg(not(debug_assertions))]
        {
            $release
        }
    }};
}

pub fn ensure_clean_dir(dir: impl AsRef<Path>) -> Result<()> {
    let path = dir.as_ref();
    log::debug!("ensure_clean_dir: {}", path.display());
    if path.exists() {
        log::debug!("ensure_clean_dir: {} exists, remove it", path.display());
        std::fs::remove_dir_all(path)?;
    }
    Ok(std::fs::create_dir_all(path)?)
}

pub fn ensure_file_exists<T: AsRef<Path>>(file: T) -> Result<()> {
    match File::options().write(true).create_new(true).open(&file) {
        std::result::Result::Ok(_) => Ok(()),
        Err(err) => {
            if err.kind() == AlreadyExists && file.as_ref().is_file() {
                Ok(())
            } else {
                Err(Error::from(err))
                    .with_context(|| format!("{} is not a regular file", file.as_ref().display()))
            }
        }
    }
}

pub fn ensure_dir_exists<T: AsRef<Path>>(dir: T) -> Result<()> {
    let result = create_dir_all(&dir);
    if dir.as_ref().is_dir() && result.is_ok() {
        Ok(())
    } else {
        bail!("{} is not a regular directory", dir.as_ref().display())
    }
}

/// Migrate a legacy `/data/adb/yusu` workspace back to the stock `/data/adb/ksu`.
///
/// Runs once at the very start of post-fs-data, before the kernel is told that
/// post-fs-data completed (and therefore before it re-reads the allowlist from
/// the new path). We rename the whole tree so root grants, module configs,
/// backups and profiles are preserved. If the new directory already exists we
/// leave everything untouched (fresh installs and already-migrated devices).
pub fn migrate_legacy_workspace() {
    let legacy = Path::new(defs::LEGACY_WORKING_DIR);
    let new = Path::new(defs::WORKING_DIR);

    if !legacy.is_dir() || new.exists() {
        return;
    }

    // Rename preserves the SELinux xattrs of every entry, so no restorecon is
    // needed for the moved tree itself.
    match std::fs::rename(legacy, new) {
        std::result::Result::Ok(()) => {
            let _ = restorecon::lsetfilecon(new, restorecon::KSU_CON);
            // The legacy YuSU tree used `.yusurc`; rename it to the stock
            // `.ksurc` after the move so KSURC_PATH keeps working.
            let old_rc = new.join(".yusurc");
            let new_rc = Path::new(defs::KSURC_PATH);
            if old_rc.exists() && !new_rc.exists() {
                let _ = std::fs::rename(&old_rc, new_rc);
            }
            log::info!(
                "migrated legacy workspace {} -> {}",
                legacy.display(),
                new.display()
            );
        }
        Err(e) => {
            // A cross-filesystem rename would fail; fall back to a recursive
            // copy so upgrades never lose their root grants.
            log::warn!("rename legacy workspace failed ({e}), falling back to copy");
            if copy_dir_recursive(legacy, new).is_ok() {
                let _ = std::fs::remove_dir_all(legacy);
                log::info!("copied legacy workspace to {}", new.display());
            } else {
                log::error!("failed to migrate legacy workspace; keeping old directory");
            }
        }
    }
}

fn copy_dir_recursive(src: &Path, dst: &Path) -> std::result::Result<(), std::io::Error> {
    std::fs::create_dir_all(dst)?;
    for entry in std::fs::read_dir(src)? {
        let entry = entry?;
        let from = entry.path();
        let to = dst.join(entry.file_name());
        let ft = entry.file_type()?;
        if ft.is_dir() {
            copy_dir_recursive(&from, &to)?;
        } else if ft.is_file() {
            std::fs::copy(&from, &to)?;
        } else if ft.is_symlink() {
            let target = std::fs::read_link(&from)?;
            std::os::unix::fs::symlink(target, &to)?;
        }
    }
    std::result::Result::Ok(())
}

pub fn ensure_binary<T: AsRef<Path>>(
    path: T,
    contents: &[u8],
    ignore_if_exist: bool,
) -> Result<()> {
    if ignore_if_exist && path.as_ref().exists() {
        return Ok(());
    }

    ensure_dir_exists(path.as_ref().parent().ok_or_else(|| {
        anyhow::anyhow!(
            "{} does not have parent directory",
            path.as_ref().to_string_lossy()
        )
    })?)?;

    if let Err(e) = remove_file(path.as_ref())
        && e.kind() != NotFound
    {
        return Err(Error::from(e))
            .with_context(|| format!("failed to unlink {}", path.as_ref().display()));
    }

    write(&path, contents)?;
    set_permissions(&path, Permissions::from_mode(0o755))?;
    Ok(())
}

unsafe extern "C" fn property_read_callback(
    cookie: *mut c_void,
    _name: *const c_char,
    value: *const c_char,
    _serial: u32,
) {
    if cookie.is_null() || value.is_null() {
        return;
    }

    let result = unsafe { &mut *cookie.cast::<Option<String>>() };
    let value = unsafe { CStr::from_ptr(value) };
    *result = Some(value.to_string_lossy().into_owned());
}

pub fn getprop(name: &str) -> Option<String> {
    let name = CString::new(name).ok()?;
    let property_info = unsafe { __system_property_find(name.as_ptr()) };
    if property_info.is_null() {
        return None;
    }

    let mut value = None;
    unsafe {
        __system_property_read_callback(
            property_info,
            property_read_callback,
            std::ptr::addr_of_mut!(value).cast(),
        );
    }
    value
}

pub fn is_safe_mode() -> bool {
    let safemode = getprop("persist.sys.safemode")
        .as_ref()
        .is_some_and(|prop| prop == "1")
        || getprop("ro.sys.safemode")
            .as_ref()
            .is_some_and(|prop| prop == "1");
    log::info!("safemode: {safemode}");
    if safemode {
        return true;
    }
    let safemode = ksucalls::check_kernel_safemode();
    log::info!("kernel_safemode: {safemode}");
    safemode
}

pub fn get_zip_uncompressed_size(zip_path: &str) -> Result<u64> {
    let mut zip = zip::ZipArchive::new(std::fs::File::open(zip_path)?)?;
    let mut total: u64 = 0;
    for i in 0..zip.len() {
        total += zip.by_index(i)?.size();
    }
    Ok(total)
}

pub fn switch_mnt_ns(pid: i32) -> Result<()> {
    use rustix::{
        fd::AsFd,
        fs::{Mode, OFlags, open},
    };
    let path = format!("/proc/{pid}/ns/mnt");
    let fd = open(path, OFlags::RDONLY, Mode::from_raw_mode(0))?;
    let current_dir = std::env::current_dir();
    move_into_link_name_space(fd.as_fd(), Some(LinkNameSpaceType::Mount))?;
    if let std::result::Result::Ok(current_dir) = current_dir {
        let _ = std::env::set_current_dir(current_dir);
    }
    Ok(())
}

fn switch_cgroup(grp: &str, pid: u32) {
    let path = Path::new(grp).join("cgroup.procs");
    if !path.exists() {
        return;
    }

    let fp = OpenOptions::new().append(true).open(path);
    if let std::result::Result::Ok(mut fp) = fp {
        let _ = write!(fp, "{pid}");
    }
}

pub fn switch_cgroups() {
    let pid = std::process::id();
    switch_cgroup("/acct", pid);
    switch_cgroup("/dev/cg2_bpf", pid);
    switch_cgroup("/sys/fs/cgroup", pid);

    if getprop("ro.config.per_app_memcg")
        .as_ref()
        .is_none_or(|prop| prop != "false")
    {
        switch_cgroup("/dev/memcg/apps", pid);
    }
}

pub fn umask(mask: u32) {
    process::umask(rustix::fs::Mode::from_raw_mode(mask));
}

pub fn has_magisk() -> bool {
    which::which("magisk").is_ok()
}

pub fn link_ksud_to_bin() -> Result<()> {
    link_ksud_at(
        Path::new(defs::DAEMON_PATH),
        Path::new(defs::DAEMON_LINK_PATH),
    )
}

fn link_ksud_at(ksu_bin: &Path, ksu_bin_link: &Path) -> Result<()> {
    if !ksu_bin.exists() {
        return Ok(());
    }

    match ksu_bin_link.symlink_metadata() {
        std::result::Result::Ok(meta) if meta.file_type().is_symlink() => {
            if std::fs::read_link(ksu_bin_link).is_ok_and(|target| target == ksu_bin) {
                return Ok(());
            }
            remove_file(ksu_bin_link).with_context(|| {
                format!("failed to remove stale symlink {}", ksu_bin_link.display())
            })?;
        }
        std::result::Result::Ok(_) => {
            bail!(
                "refusing to replace non-symlink path {} with symlink to {}",
                ksu_bin_link.display(),
                ksu_bin.display()
            );
        }
        std::result::Result::Err(err) if err.kind() == NotFound => {}
        std::result::Result::Err(err) => {
            return Err(Error::from(err))
                .with_context(|| format!("failed to inspect {}", ksu_bin_link.display()));
        }
    }

    std::os::unix::fs::symlink(ksu_bin, ksu_bin_link).with_context(|| {
        format!(
            "failed to create symlink {} -> {}",
            ksu_bin_link.display(),
            ksu_bin.display()
        )
    })?;
    Ok(())
}

pub fn install(adbh: Option<PathBuf>, data_path: Option<PathBuf>) -> Result<()> {
    ensure_dir_exists(defs::ADB_DIR)?;
    let _ = std::fs::remove_file(defs::DAEMON_PATH);
    std::fs::copy(
        // We should use /proc/self/exe, DO NOT resolve the real path
        // So that if someone execute /data/adb/yusud install, the daemon won't be removed unexpectedly
        "/proc/self/exe",
        defs::DAEMON_PATH,
    )?;
    restorecon::lsetfilecon(defs::DAEMON_PATH, restorecon::KSU_CON)?;
    // install binary assets
    assets::ensure_binaries(false).with_context(|| "Failed to extract assets")?;

    link_ksud_to_bin()?;

    // Remove the legacy yusud exec alias left by older builds. Nothing uses
    // it now (init.rc execs ksud directly), and removing it keeps a single
    // consistent daemon path.
    let _ = remove_file("/data/adb/yusud");

    if let Some(adbh) = adbh {
        ensure_dir_exists(defs::LIBRARY_DIR)?;
        let _ = std::fs::remove_file(defs::ADBH_PATH);
        let _ = std::fs::copy(adbh, defs::ADBH_PATH);
    }

    if let Some(data_path) = data_path {
        let backup_path = data_path.join(KSU_TEMP_BACKUP_DIR_NAME);
        if backup_path.is_dir() {
            for ent in backup_path.read_dir()? {
                let ent = ent?;
                if ent.file_type().is_ok_and(|v| v.is_file()) {
                    let name = ent.file_name().to_string_lossy().to_string();
                    let target = format!("{}{name}", defs::KSU_BACKUP_DIR);
                    if name.starts_with(defs::KSU_BACKUP_FILE_PREFIX)
                        && std::fs::rename(ent.path(), &target).is_err()
                    {
                        std::fs::copy(ent.path(), &target).with_context(|| {
                            format!("failed to move {} -> {target}", ent.path().display())
                        })?;
                        log::info!("move boot backup {name}");
                    }
                }
            }
            std::fs::remove_dir_all(&backup_path)?;
        }
    }

    Ok(())
}

pub fn uninstall(package_name: &str) -> Result<()> {
    if Path::new(defs::MODULE_DIR).exists() {
        println!("- Uninstall modules..");
        module::uninstall_all_modules()?;
        module::prune_modules()?;
    }
    println!("- Removing directories..");
    std::fs::remove_dir_all(defs::WORKING_DIR).ok();
    std::fs::remove_file(defs::DAEMON_PATH).ok();
    std::fs::remove_dir_all(defs::MODULE_DIR).ok();
    std::fs::remove_dir_all(defs::PREINIT_DIR_VOLD).ok();
    std::fs::remove_dir_all(defs::PREINIT_DIR_WATCHDOG).ok();
    std::fs::remove_dir_all(defs::PREINIT_DIR_DEFAULT).ok();
    for dir in defs::LEGACY_PREINIT_DIRS {
        if Path::new(dir).exists() {
            std::fs::remove_dir_all(dir).ok();
        }
    }
    println!("- Restore boot image..");
    boot_patch::restore(BootRestoreArgs {
        boot: None,
        flash: true,
        out: None,
        out_name: None,
    })?;
    println!("- Uninstall KernelSU manager..");
    Command::new("pm")
        .args(["uninstall", package_name])
        .spawn()?;
    println!("- Rebooting in 5 seconds..");
    std::thread::sleep(std::time::Duration::from_secs(5));
    Command::new("reboot").spawn()?;
    Ok(())
}

pub fn reset_std() -> Result<()> {
    let null_fd = open("/dev/null", OFlags::RDWR, Mode::empty())?;
    dup2_stdin(&null_fd)?;
    dup2_stdout(&null_fd)?;
    dup2_stderr(&null_fd)?;
    Ok(())
}

pub fn daemonize_with<F: FnOnce() -> Result<()>>(use_init_pgrp: bool, configure: F) -> Result<()> {
    if !create_daemon_impl(use_init_pgrp, configure)? {
        unsafe { libc::_exit(0) }
    }
    Ok(())
}

pub fn daemonize(use_init_pgrp: bool) -> Result<()> {
    daemonize_with(use_init_pgrp, || Ok(()))
}

pub fn create_daemon(use_init_pgrp: bool) -> Result<bool> {
    create_daemon_with(use_init_pgrp, || Ok(()))
}

pub fn create_daemon_with<F: FnOnce() -> Result<()>>(
    use_init_pgrp: bool,
    configure: F,
) -> Result<bool> {
    create_daemon_impl(use_init_pgrp, configure)
}

fn create_daemon_impl<F: FnOnce() -> Result<()>>(
    use_init_pgrp: bool,
    configure: F,
) -> Result<bool> {
    unsafe {
        let pid = libc::fork();
        if pid < 0 {
            bail!("fork error {}", std::io::Error::last_os_error());
        } else if pid > 0 {
            let mut status: i32 = -1;
            loop {
                if libc::waitpid(pid, &raw mut status, 0) < 0 {
                    if *libc::__errno() != libc::EINTR {
                        libc::_exit(1);
                    }
                } else {
                    break;
                }
            }
            if !libc::WIFEXITED(status) || libc::WEXITSTATUS(status) != 0 {
                bail!("child exited with unexpected status {status}")
            }
            return Ok(false);
        }
    }

    let do_configure = || -> Result<()> {
        detach_process_group(use_init_pgrp);
        switch_cgroups();
        configure()?;
        reset_std()?;

        unsafe {
            let pid = libc::fork();
            if pid < 0 {
                bail!("fork error {}", std::io::Error::last_os_error());
            } else if pid > 0 {
                libc::_exit(0);
            }
        }
        Ok(())
    };

    if let Err(e) = do_configure() {
        log::error!("failed to configure daemon: {e:?}");
        unsafe {
            libc::_exit(1);
        }
    }

    Ok(true)
}

pub fn detach_process_group(use_init_pgrp: bool) {
    if use_init_pgrp {
        if let Err(e) = ksucalls::set_init_pgrp() {
            log::error!("failed to switch to init group: {e:?}");
        } else {
            return;
        }
    }
    if let Err(e2) = setpgid(None, None) {
        log::error!("failed to set process group: {e2:?}");
    }
}

#[cfg(test)]
mod tests {
    use super::link_ksud_at;
    use anyhow::Result;
    use std::os::unix::fs::{MetadataExt, symlink};
    use tempfile::tempdir;

    #[test]
    fn link_ksud_creates_when_missing() -> Result<()> {
        let dir = tempdir()?;
        let daemon = dir.path().join("ksud");
        let link = dir.path().join("bin_ksud");
        std::fs::write(&daemon, b"new")?;

        link_ksud_at(&daemon, &link)?;

        assert!(link.symlink_metadata()?.file_type().is_symlink());
        assert_eq!(std::fs::read_link(&link)?, daemon);
        Ok(())
    }

    #[test]
    fn link_ksud_keeps_matching_symlink() -> Result<()> {
        let dir = tempdir()?;
        let daemon = dir.path().join("ksud");
        let link = dir.path().join("bin_ksud");
        std::fs::write(&daemon, b"new")?;
        symlink(&daemon, &link)?;
        let orig_ino = link.symlink_metadata()?.ino();

        link_ksud_at(&daemon, &link)?;

        assert_eq!(std::fs::read_link(&link)?, daemon);
        assert_eq!(link.symlink_metadata()?.ino(), orig_ino);
        Ok(())
    }

    #[test]
    fn link_ksud_replaces_stale_symlink() -> Result<()> {
        let dir = tempdir()?;
        let daemon = dir.path().join("ksud");
        let legacy = dir.path().join("xnsusd");
        let link = dir.path().join("bin_ksud");
        std::fs::write(&daemon, b"new")?;
        std::fs::write(&legacy, b"old")?;
        symlink(&legacy, &link)?;

        link_ksud_at(&daemon, &link)?;

        assert_eq!(std::fs::read_link(&link)?, daemon);
        assert_eq!(std::fs::read(&legacy)?, b"old");
        Ok(())
    }

    #[test]
    fn link_ksud_replaces_dangling_symlink() -> Result<()> {
        let dir = tempdir()?;
        let daemon = dir.path().join("ksud");
        let missing = dir.path().join("gone");
        let link = dir.path().join("bin_ksud");
        std::fs::write(&daemon, b"new")?;
        symlink(&missing, &link)?;

        link_ksud_at(&daemon, &link)?;

        assert_eq!(std::fs::read_link(&link)?, daemon);
        Ok(())
    }

    #[test]
    fn link_ksud_refuses_regular_file() -> Result<()> {
        let dir = tempdir()?;
        let daemon = dir.path().join("ksud");
        let link = dir.path().join("bin_ksud");
        std::fs::write(&daemon, b"new")?;
        std::fs::write(&link, b"keep-me")?;

        let res = link_ksud_at(&daemon, &link);

        assert!(res.is_err());
        assert!(link.symlink_metadata()?.file_type().is_file());
        assert_eq!(std::fs::read(&link)?, b"keep-me");
        Ok(())
    }
}
