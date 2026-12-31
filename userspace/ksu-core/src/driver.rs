#![allow(clippy::unreadable_literal)]

use std::cell::Cell;
use std::fs;
use std::io;
use std::os::fd::RawFd;
use std::sync::atomic::{AtomicI32, AtomicU8, Ordering};

use crate::uapi;

/// Generic anon-inode name shared with the kernel driver fd (`[eventpoll]`).
pub const DRIVER_ANON_TARGET: &str = "anon_inode:[eventpoll]";

const MODE_SCAN_ONLY: u8 = 0;
const MODE_SCAN_OR_REBOOT: u8 = 1;

#[cfg(feature = "ksud-calls")]
const DEFAULT_MODE: u8 = MODE_SCAN_OR_REBOOT;
#[cfg(not(feature = "ksud-calls"))]
const DEFAULT_MODE: u8 = MODE_SCAN_ONLY;

static DRIVER_MODE: AtomicU8 = AtomicU8::new(DEFAULT_MODE);
static DRIVER_FD: AtomicI32 = AtomicI32::new(-1);

/// Controls how the kernel driver file descriptor is discovered.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DriverFdMode {
    /// Manager mode: scans `/proc/self/fd` only, never invokes `SYS_reboot`.
    ScanOnly,
    /// Daemon mode: prefers a su-session driver FD, falls back to any
    /// verified driver FD, then installs via `SYS_reboot` with `SIGSYS`
    /// protection.
    ScanOrReboot,
}

/// Configures the global driver FD discovery mode.
pub fn set_mode(mode: DriverFdMode) {
    let raw = match mode {
        DriverFdMode::ScanOnly => MODE_SCAN_ONLY,
        DriverFdMode::ScanOrReboot => MODE_SCAN_OR_REBOOT,
    };
    DRIVER_MODE.store(raw, Ordering::Release);
}

/// Returns the current global driver FD discovery mode.
pub fn mode() -> DriverFdMode {
    match DRIVER_MODE.load(Ordering::Acquire) {
        MODE_SCAN_OR_REBOOT => DriverFdMode::ScanOrReboot,
        _ => DriverFdMode::ScanOnly,
    }
}

// SIGSYS handling for seccomp-restricted SYS_reboot probes.
std::thread_local! {
    #[allow(clippy::missing_const_for_thread_local)]
    static SVC_IN_FLIGHT: Cell<bool> = const { Cell::new(false) };
    #[allow(clippy::missing_const_for_thread_local)]
    static SIGSYS_OCCURRED: Cell<bool> = const { Cell::new(false) };
}

const SYS_SECCOMP: libc::c_int = 1;

#[cfg(any(target_os = "android", target_os = "linux"))]
fn with_svc_call<F, R>(call: F) -> R
where
    F: FnOnce() -> R,
{
    SVC_IN_FLIGHT.with(|in_flight| in_flight.set(true));
    let result = call();
    SVC_IN_FLIGHT.with(|in_flight| in_flight.set(false));
    result
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn take_sigsys_occurred() -> bool {
    SIGSYS_OCCURRED.with(|occurred| occurred.replace(false))
}

extern "C" fn sigsys_handler(
    _sig: libc::c_int,
    info: *mut libc::siginfo_t,
    ctx: *mut libc::c_void,
) {
    unsafe {
        if info.is_null() || ctx.is_null() || (*info).si_code != SYS_SECCOMP {
            return;
        }
        if SVC_IN_FLIGHT.with(Cell::get) {
            SIGSYS_OCCURRED.with(|occurred| occurred.set(true));
        }

        #[cfg(all(
            any(target_os = "android", target_os = "linux"),
            not(target_arch = "riscv64")
        ))]
        let ucontext = ctx.cast::<libc::ucontext_t>();
        #[cfg(all(
            any(target_os = "android", target_os = "linux"),
            target_arch = "aarch64"
        ))]
        {
            (*ucontext).uc_mcontext.regs[0] = (-libc::EPERM) as u64;
        }
        #[cfg(all(
            any(target_os = "android", target_os = "linux"),
            target_arch = "x86_64"
        ))]
        {
            let rax = libc::REG_RAX as usize;
            (*ucontext).uc_mcontext.gregs[rax] = i64::from(-libc::EPERM);
        }
        #[cfg(all(
            any(target_os = "android", target_os = "linux"),
            target_arch = "riscv64"
        ))]
        {
            let ucontext = ctx.cast::<uapi::ucontext_t>();
            (*ucontext).uc_mcontext.__gregs[uapi::REG_A0 as usize] =
                (-libc::EPERM) as libc::c_ulong;
        }
        #[cfg(not(any(target_os = "android", target_os = "linux")))]
        {
            let _ = ctx;
        }
    }
}

/// Installs a `SIGSYS` handler so seccomp-blocked `SYS_reboot` probes return
/// `-EPERM` instead of terminating the process.
pub fn setup_sigsys_handler() {
    unsafe {
        let mut sa: libc::sigaction = std::mem::zeroed();
        sa.sa_flags = libc::SA_SIGINFO;
        sa.sa_sigaction = sigsys_handler as *const () as usize;
        libc::sigemptyset(std::ptr::addr_of_mut!(sa.sa_mask));
        if libc::sigaction(libc::SIGSYS, std::ptr::addr_of!(sa), std::ptr::null_mut()) != 0 {
            let error = io::Error::last_os_error();
            log::warn!("Failed to set SIGSYS handler: {error}");
        }
    }
}

/// Read-only probe: identifies a `KernelSU` driver FD without consulting any
/// inode name. `KSU_IOCTL_GET_INFO` has no side effects; `KSU_IOCTL_GET_FD_INFO`
/// exposes the caller's own permission bits (including su-session).
fn probe_driver_fd(fd: RawFd) -> Option<u32> {
    let mut info = uapi::ksu_get_info_cmd {
        version: 0,
        flags: 0,
        features: 0,
        uapi_version: 0,
    };
    let ret = unsafe {
        libc::ioctl(
            fd as libc::c_int,
            uapi::KSU_IOCTL_GET_INFO as _,
            &raw mut info,
        )
    };
    if ret < 0 || info.version == 0 {
        return None;
    }
    let mut fd_info = uapi::ksu_get_fd_info_cmd {
        permissions: 0,
        reserved: 0,
    };
    let ret = unsafe {
        libc::ioctl(
            fd as libc::c_int,
            uapi::KSU_IOCTL_GET_FD_INFO as _,
            &raw mut fd_info,
        )
    };
    Some(if ret == 0 { fd_info.permissions } else { 0 })
}

/// Whether `fd` is a live `KernelSU` driver descriptor (read-only probe).
pub fn is_ksu_driver_fd(fd: RawFd) -> bool {
    probe_driver_fd(fd).is_some()
}

fn select_driver_fd(probed: impl IntoIterator<Item = (RawFd, u32)>) -> Option<RawFd> {
    let mut regular = None;
    let mut session = None;
    for (fd, permissions) in probed {
        if permissions & uapi::KSU_DRIVER_PERMISSION_SU_SESSION != 0 {
            if session.is_none() {
                session = Some(fd);
            }
        } else if regular.is_none() {
            regular = Some(fd);
        }
    }
    session.or(regular)
}

fn scan_driver_fd(_mode: DriverFdMode) -> io::Result<Option<RawFd>> {
    let entries = fs::read_dir("/proc/self/fd")?;
    let mut candidates = Vec::new();
    for entry in entries.flatten() {
        let Ok(fd_num) = entry.file_name().to_string_lossy().parse::<i32>() else {
            continue;
        };
        if fd_num < 0 {
            continue;
        }
        let link_path = format!("/proc/self/fd/{fd_num}");
        let Ok(target) = fs::read_link(&link_path) else {
            continue;
        };
        if target.to_string_lossy() == DRIVER_ANON_TARGET {
            candidates.push(fd_num);
        }
    }
    let probed = candidates
        .into_iter()
        .filter_map(|fd| probe_driver_fd(fd).map(|permissions| (fd, permissions)));
    Ok(select_driver_fd(probed))
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn install_driver_fd_via_reboot() -> Option<RawFd> {
    let mut fd: RawFd = -1;
    with_svc_call(|| unsafe {
        libc::syscall(
            libc::SYS_reboot,
            uapi::KSU_INSTALL_MAGIC1,
            uapi::KSU_INSTALL_MAGIC2,
            0,
            &raw mut fd,
        )
    });
    if take_sigsys_occurred() {
        eprintln!("KernelSU driver install syscall was blocked by seccomp");
        log::error!("KernelSU driver install syscall was blocked by seccomp");
    }
    (fd >= 0).then_some(fd)
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
fn install_driver_fd_via_reboot() -> Option<RawFd> {
    None
}

fn discover_driver_fd(mode: DriverFdMode) -> Option<RawFd> {
    let scanned = scan_driver_fd(mode).ok().flatten();
    if scanned.is_some() {
        return scanned;
    }
    match mode {
        DriverFdMode::ScanOnly => None,
        DriverFdMode::ScanOrReboot => install_driver_fd_via_reboot(),
    }
}

/// Scans `/proc/self/fd` and caches an inherited driver FD if none is cached yet.
pub fn claim_inherited_driver_fd() -> io::Result<()> {
    if DRIVER_FD.load(Ordering::Acquire) < 0
        && let Some(fd) = scan_driver_fd(DriverFdMode::ScanOrReboot)?
    {
        DRIVER_FD.store(fd, Ordering::Release);
    }
    Ok(())
}

/// Returns the cached driver FD, retrying discovery whenever the cached FD is `< 0`.
pub fn get_driver_fd() -> io::Result<RawFd> {
    let cached = DRIVER_FD.load(Ordering::Acquire);
    if cached >= 0 {
        return Ok(cached);
    }

    if let Some(fd) = discover_driver_fd(mode())
        && fd >= 0
    {
        DRIVER_FD.store(fd, Ordering::Release);
        return Ok(fd);
    }

    Err(io::Error::from_raw_os_error(libc::EBADF))
}

/// Executes a raw ioctl against the kernel driver FD, preserving the exact OS errno.
pub(crate) fn ksuctl<T>(request: u32, arg: *mut T) -> io::Result<i32> {
    let fd = get_driver_fd()?;
    let ret = unsafe { libc::ioctl(fd as libc::c_int, request as _, arg) };
    if ret < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(ret)
}

/// Legacy `prctl(0xDEADBEEF, 2, ...)` info query for pre-supercall kernels.
pub fn legacy_get_info() -> (i32, i32) {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        let mut version: i32 = -1;
        let mut flags: i32 = 0;
        let mut result: i32 = 0;
        unsafe {
            libc::prctl(
                0xDEAD_BEEF_u32 as libc::c_int,
                2,
                &raw mut version,
                &raw mut flags,
                &raw mut result,
            );
        }
        (version, flags)
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        (-1, 0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn select_driver_fd_prefers_su_session() {
        let session = uapi::KSU_DRIVER_PERMISSION_SU_SESSION;
        assert_eq!(session, 1);
        assert_eq!(select_driver_fd([(3, 0), (7, session)]), Some(7));
        assert_eq!(select_driver_fd([(3, 0), (4, 0)]), Some(3));
        assert_eq!(select_driver_fd([(5, session)]), Some(5));
        assert_eq!(select_driver_fd([]), None);
    }

    #[test]
    fn probe_rejects_invalid_fd() {
        assert!(probe_driver_fd(-1).is_none());
        assert!(!is_ksu_driver_fd(-1));
    }

    #[test]
    fn driver_mode_toggle() {
        let prev = mode();
        set_mode(DriverFdMode::ScanOnly);
        assert_eq!(mode(), DriverFdMode::ScanOnly);
        set_mode(DriverFdMode::ScanOrReboot);
        assert_eq!(mode(), DriverFdMode::ScanOrReboot);
        set_mode(prev);
    }
}
