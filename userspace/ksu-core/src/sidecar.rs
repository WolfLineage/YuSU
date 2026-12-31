// SPDX-License-Identifier: GPL-2.0-only

//! Authenticated SA (Standalone) sidecar mailbox client.

use std::fmt::Write as _;
use std::fs;
use std::io;
use std::time::{Duration, Instant};

use crate::hmac::{hmac_sha256, verify_hmac_sha256};

pub const SIDECAR_SA_MAILBOX_MAGIC: u32 = 0x5341_4258;
pub const SIDECAR_SA_MAILBOX_VERSION: u32 = 1;
pub const SIDECAR_SA_MAILBOX_VA: usize = 0x60_0000_0000;
pub const SIDECAR_SA_MAILBOX_SIZE: usize = 4096;
pub const SIDECAR_SA_DATA_MAX: usize = 3960;

pub const SIDECAR_SA_STATE_IDLE: u32 = 0;
pub const SIDECAR_SA_STATE_REQUEST: u32 = 1;
pub const SIDECAR_SA_STATE_RESPONSE: u32 = 2;

pub const SIDECAR_OP_PING: u32 = 1;
pub const SIDECAR_OP_GET_INFO: u32 = 2;
pub const SIDECAR_OP_GET_TRACE: u32 = 3;
pub const SIDECAR_OP_GET_CHALLENGE: u32 = 0x10;
pub const SIDECAR_OP_ELEVATE_TASK: u32 = 0x20;

pub const SIDECAR_BOOT_TRACE_SIZE: usize = 4096;
pub const SIDECAR_BOOT_TRACE_MAGIC: u32 = 0x5342_5452;
pub const SIDECAR_HMAC_INPUT_SIZE: usize = 24;
pub const SIDECAR_CLIENT_COMM: &str = "yusu_sidecar";
pub const SIDECAR_KEY_PATH: &str = "/data/adb/ksu/sidecar.key";

#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct SidecarSaRequest {
    pub magic: u32,
    pub version: u32,
    pub state: u32,
    pub opcode: u32,
    pub flags: u32,
    pub pid: i32,
    pub uid: u32,
    pub reserved: u32,
    pub nonce: u64,
    pub hmac: [u8; 32],
    pub arg0: u64,
    pub arg1: u64,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, Default)]
pub struct SidecarSaResponse {
    pub status: i32,
    pub data_len: u32,
    pub nonce: u64,
    pub result: u64,
    pub flags: u32,
    pub reserved: u32,
}

#[repr(C)]
pub struct SidecarSaMailbox {
    pub magic: u32,
    pub version: u32,
    pub state: u32,
    pub seq: u32,
    pub req: SidecarSaRequest,
    pub resp: SidecarSaResponse,
    pub data: [u8; SIDECAR_SA_DATA_MAX],
}

impl Default for SidecarSaMailbox {
    fn default() -> Self {
        Self {
            magic: 0,
            version: 0,
            state: 0,
            seq: 0,
            req: SidecarSaRequest::default(),
            resp: SidecarSaResponse::default(),
            data: [0; SIDECAR_SA_DATA_MAX],
        }
    }
}

/// Builds the 24-byte canonical HMAC input:
/// nonce(8 LE) || opcode(4 LE) || pid(4 LE) || uid(4 LE) || flags(4 LE).
pub fn canonical_hmac_input(
    nonce: u64,
    opcode: u32,
    pid: i32,
    uid: u32,
    flags: u32,
) -> [u8; SIDECAR_HMAC_INPUT_SIZE] {
    let mut out = [0u8; SIDECAR_HMAC_INPUT_SIZE];
    out[0..8].copy_from_slice(&nonce.to_le_bytes());
    out[8..12].copy_from_slice(&opcode.to_le_bytes());
    out[12..16].copy_from_slice(&pid.to_le_bytes());
    out[16..20].copy_from_slice(&uid.to_le_bytes());
    out[20..24].copy_from_slice(&flags.to_le_bytes());
    out
}

/// Signs a mailbox request with the sidecar auth key.
pub fn sign_request(req: &mut SidecarSaRequest, key: &[u8]) {
    let input = canonical_hmac_input(req.nonce, req.opcode, req.pid, req.uid, req.flags);
    req.hmac = hmac_sha256(key, &input);
}

/// Verifies a mailbox request signature (used by tests and diagnostics).
pub fn verify_request(req: &SidecarSaRequest, key: &[u8]) -> bool {
    let input = canonical_hmac_input(req.nonce, req.opcode, req.pid, req.uid, req.flags);
    verify_hmac_sha256(key, &input, &req.hmac)
}

fn decode_hex_key(text: &str) -> Option<[u8; 32]> {
    let trimmed = text.trim();
    if trimmed.len() != 64 {
        return None;
    }
    let mut key = [0u8; 32];
    let bytes = trimmed.as_bytes();
    for index in 0..32 {
        let high = (bytes[index * 2] as char).to_digit(16)?;
        let low = (bytes[index * 2 + 1] as char).to_digit(16)?;
        key[index] = ((high << 4) | low) as u8;
    }
    Some(key)
}

/// Loads a 32-byte auth key from a 64-char hex string, a raw 32-byte file, or
/// a hex-encoded key file.
pub fn load_key(spec: &str) -> io::Result<[u8; 32]> {
    if let Some(key) = decode_hex_key(spec) {
        return Ok(key);
    }
    let data = fs::read(spec)?;
    if data.len() == 32 {
        let mut key = [0u8; 32];
        key.copy_from_slice(&data);
        return Ok(key);
    }
    if let Ok(text) = std::str::from_utf8(&data)
        && let Some(key) = decode_hex_key(text)
    {
        return Ok(key);
    }
    Err(io::Error::new(
        io::ErrorKind::InvalidData,
        "sidecar key must be 64 hex chars or 32 raw bytes",
    ))
}

/// Encodes a key as lowercase hex.
pub fn key_to_hex(key: &[u8; 32]) -> String {
    let mut out = String::with_capacity(64);
    for byte in key {
        let _ = write!(out, "{byte:02x}");
    }
    out
}

struct SaSession {
    mailbox: *mut SidecarSaMailbox,
}

impl SaSession {
    fn open() -> io::Result<Self> {
        #[cfg(any(target_os = "android", target_os = "linux"))]
        {
            use std::ffi::CString;
            const MAP_FIXED_NOREPLACE: i32 = 0x10_0000;
            let ptr = unsafe {
                libc::mmap(
                    SIDECAR_SA_MAILBOX_VA as *mut libc::c_void,
                    SIDECAR_SA_MAILBOX_SIZE,
                    libc::PROT_READ | libc::PROT_WRITE,
                    libc::MAP_PRIVATE | libc::MAP_ANONYMOUS | MAP_FIXED_NOREPLACE,
                    -1,
                    0,
                )
            };
            if ptr == libc::MAP_FAILED {
                return Err(io::Error::last_os_error());
            }
            let name = CString::new(SIDECAR_CLIENT_COMM)
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "bad comm"))?;
            unsafe {
                libc::prctl(libc::PR_SET_NAME, name.as_ptr() as libc::c_ulong, 0, 0, 0);
            }
            Ok(Self {
                mailbox: ptr.cast::<SidecarSaMailbox>(),
            })
        }
        #[cfg(not(any(target_os = "android", target_os = "linux")))]
        {
            Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "SA mailbox is only available on Android/Linux",
            ))
        }
    }

    fn wait_response(&self, timeout: Duration) -> io::Result<()> {
        let deadline = Instant::now() + timeout;
        loop {
            let state =
                unsafe { std::ptr::read_volatile(std::ptr::addr_of!((*self.mailbox).state)) };
            if state == SIDECAR_SA_STATE_RESPONSE {
                std::sync::atomic::fence(std::sync::atomic::Ordering::Acquire);
                return Ok(());
            }
            if Instant::now() >= deadline {
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "sidecar SA request timed out",
                ));
            }
            std::thread::sleep(Duration::from_millis(1));
        }
    }

    fn prepare_request(&self, opcode: u32, flags: u32, arg0: u64, arg1: u64, key: Option<&[u8]>) {
        let pid = std::process::id() as i32;
        let uid = unsafe { libc::getuid() };
        let mut mailbox = SidecarSaMailbox {
            magic: SIDECAR_SA_MAILBOX_MAGIC,
            version: SIDECAR_SA_MAILBOX_VERSION,
            state: SIDECAR_SA_STATE_IDLE,
            seq: 0,
            req: SidecarSaRequest {
                magic: SIDECAR_SA_MAILBOX_MAGIC,
                version: SIDECAR_SA_MAILBOX_VERSION,
                state: SIDECAR_SA_STATE_REQUEST,
                opcode,
                flags,
                pid,
                uid,
                reserved: 0,
                nonce: 0,
                hmac: [0; 32],
                arg0,
                arg1,
            },
            resp: SidecarSaResponse::default(),
            data: [0; SIDECAR_SA_DATA_MAX],
        };
        if let Some(key) = key
            && opcode != SIDECAR_OP_GET_CHALLENGE
        {
            mailbox.req.nonce =
                unsafe { std::ptr::read_volatile(std::ptr::addr_of!((*self.mailbox).resp.nonce)) };
            sign_request(&mut mailbox.req, key);
        }
        unsafe {
            std::ptr::copy_nonoverlapping(
                (&raw const mailbox).cast::<u8>(),
                self.mailbox.cast::<u8>(),
                std::mem::size_of::<SidecarSaMailbox>(),
            );
        }
        std::sync::atomic::fence(std::sync::atomic::Ordering::Release);
        unsafe {
            std::ptr::write_volatile(
                std::ptr::addr_of_mut!((*self.mailbox).state),
                SIDECAR_SA_STATE_REQUEST,
            );
        }
    }

    fn response(&self) -> SidecarSaResponse {
        unsafe {
            SidecarSaResponse {
                status: std::ptr::read_volatile(std::ptr::addr_of!((*self.mailbox).resp.status)),
                data_len: std::ptr::read_volatile(std::ptr::addr_of!(
                    (*self.mailbox).resp.data_len
                )),
                nonce: std::ptr::read_volatile(std::ptr::addr_of!((*self.mailbox).resp.nonce)),
                result: std::ptr::read_volatile(std::ptr::addr_of!((*self.mailbox).resp.result)),
                flags: std::ptr::read_volatile(std::ptr::addr_of!((*self.mailbox).resp.flags)),
                reserved: std::ptr::read_volatile(std::ptr::addr_of!(
                    (*self.mailbox).resp.reserved
                )),
            }
        }
    }

    fn response_data(&self) -> Vec<u8> {
        let response = self.response();
        let length = (response.data_len as usize).min(SIDECAR_SA_DATA_MAX);
        let mut out = vec![0u8; length];
        unsafe {
            std::ptr::copy_nonoverlapping(
                std::ptr::addr_of!((*self.mailbox).data).cast::<u8>(),
                out.as_mut_ptr(),
                length,
            );
        }
        out
    }

    fn challenge(&self) -> io::Result<u64> {
        self.prepare_request(SIDECAR_OP_GET_CHALLENGE, 0, 0, 0, None);
        self.wait_response(Duration::from_millis(1500))?;
        let response = self.response();
        if response.status != 0 {
            return Err(io::Error::other(format!(
                "sidecar challenge failed: {}",
                response.status
            )));
        }
        if response.nonce == 0 {
            return Err(io::Error::other("sidecar returned zero challenge"));
        }
        Ok(response.nonce)
    }

    fn request(
        &self,
        key: &[u8],
        opcode: u32,
        flags: u32,
        arg0: u64,
        arg1: u64,
    ) -> io::Result<SidecarSaResponse> {
        let nonce = self.challenge()?;
        unsafe {
            std::ptr::write_volatile(std::ptr::addr_of_mut!((*self.mailbox).resp.nonce), nonce);
        }
        self.prepare_request(opcode, flags, arg0, arg1, Some(key));
        self.wait_response(Duration::from_millis(1500))?;
        let response = self.response();
        if response.status != 0 {
            return Err(io::Error::other(format!(
                "sidecar request opcode={opcode} failed with status {}",
                response.status
            )));
        }
        Ok(response)
    }
}

impl Drop for SaSession {
    fn drop(&mut self) {
        #[cfg(any(target_os = "android", target_os = "linux"))]
        unsafe {
            libc::munmap(self.mailbox.cast::<libc::c_void>(), SIDECAR_SA_MAILBOX_SIZE);
        }
    }
}

/// Returns the caller's real uid (0 on platforms without libc).
pub fn current_uid() -> u32 {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    unsafe {
        libc::getuid()
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    0
}

/// Chowns a key file to an authorized uid (no-op where libc is unavailable).
///
/// # Safety
/// `path` must point to a valid NUL-terminated string.
pub unsafe fn chown_file(path: *const std::ffi::c_char, uid: u32) -> i32 {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    unsafe {
        libc::chown(path, uid, 0xffff_ffff)
    }
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        let _ = (path, uid);
        0
    }
}

/// Best-effort physical kernel base from /proc/iomem, 2 MiB aligned.
pub fn default_kernel_base() -> u64 {
    if let std::result::Result::Ok(text) = std::fs::read_to_string("/proc/iomem") {
        for line in text.lines() {
            if line.contains("Kernel code")
                && let Some(start) = line.split('-').next()
                && let std::result::Result::Ok(address) = u64::from_str_radix(start.trim(), 16)
            {
                return address & !((2 * 1024 * 1024) - 1);
            }
        }
    }
    0x8000_0000
}

/// Probes whether the sidecar SA channel is alive (unauthenticated challenge).
pub fn probe_running() -> bool {
    SaSession::open()
        .and_then(|session| session.challenge())
        .is_ok()
}

/// Sends an authenticated PING and returns the sidecar magic result.
pub fn ping(key: &[u8]) -> io::Result<u64> {
    let session = SaSession::open()?;
    let response = session.request(key, SIDECAR_OP_PING, 0, 0, 0)?;
    Ok(response.result)
}

/// Queries sidecar info bits.
pub fn get_info(key: &[u8]) -> io::Result<u64> {
    let session = SaSession::open()?;
    let response = session.request(key, SIDECAR_OP_GET_INFO, 0, 0, 0)?;
    Ok(response.result)
}

/// Fetches the 4 KiB `boot_trace` using chunked authenticated requests.
pub fn fetch_boot_trace(key: &[u8]) -> io::Result<Vec<u8>> {
    let session = SaSession::open()?;
    let mut trace = Vec::with_capacity(SIDECAR_BOOT_TRACE_SIZE);
    loop {
        let offset = trace.len() as u64;
        let remaining = (SIDECAR_BOOT_TRACE_SIZE - trace.len()) as u64;
        if remaining == 0 {
            break;
        }
        let chunk_len = remaining.min(SIDECAR_SA_DATA_MAX as u64);
        session.request(key, SIDECAR_OP_GET_TRACE, 0, offset, chunk_len)?;
        let chunk = session.response_data();
        if chunk.is_empty() {
            break;
        }
        trace.extend_from_slice(&chunk);
        if trace.len() >= SIDECAR_BOOT_TRACE_SIZE {
            break;
        }
    }
    Ok(trace)
}

/// Formats the `boot_trace` bytes into human-readable lines.
pub fn format_boot_trace(trace: &[u8]) -> String {
    if trace.len() < 40 {
        return String::new();
    }
    let magic = u32::from_le_bytes(trace[0..4].try_into().unwrap_or([0; 4]));
    if magic != SIDECAR_BOOT_TRACE_MAGIC {
        return String::new();
    }
    let head = u32::from_le_bytes(trace[8..12].try_into().unwrap_or([0; 4]));
    let failed_stage = u32::from_le_bytes(trace[12..16].try_into().unwrap_or([0; 4]));
    let last_status = i32::from_le_bytes(trace[16..20].try_into().unwrap_or([0; 4]));
    let mut out =
        format!("magic=ok head={head} failed_stage={failed_stage} last_status={last_status}\n");
    let entries = (head as usize).min(120);
    for index in 0..entries {
        let base = 40 + index * 32;
        let Some(entry) = trace.get(base..base + 32) else {
            break;
        };
        let stage = u32::from_le_bytes(entry[0..4].try_into().unwrap_or([0; 4]));
        let status = i32::from_le_bytes(entry[4..8].try_into().unwrap_or([0; 4]));
        let detail0 = u64::from_le_bytes(entry[8..16].try_into().unwrap_or([0; 8]));
        let detail1 = u64::from_le_bytes(entry[16..24].try_into().unwrap_or([0; 8]));
        let _ = writeln!(
            out,
            "stage={stage} status={status} detail0=0x{detail0:x} detail1=0x{detail1:x}"
        );
    }
    out
}

/// Elevates the current process to uid 0 via the sidecar SA channel.
pub fn elevate_current_process(key: &[u8]) -> io::Result<()> {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    unsafe {
        // Ensure the kernel allocates a private struct cred for this task.
        libc::prctl(libc::PR_SET_KEEPCAPS, 1, 0, 0, 0);
    }
    let session = SaSession::open()?;
    let pid = std::process::id() as i32;
    session.request(key, SIDECAR_OP_ELEVATE_TASK, 0, pid as u64, 0)?;
    let uid = unsafe { libc::getuid() };
    let euid = unsafe { libc::geteuid() };
    if uid != 0 || euid != 0 {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            format!("sidecar elevation did not yield root (uid={uid}, euid={euid})"),
        ));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::mem::size_of;

    #[test]
    fn abi_layout_matches_c() {
        assert_eq!(size_of::<SidecarSaRequest>(), 88);
        assert_eq!(size_of::<SidecarSaResponse>(), 32);
        assert_eq!(size_of::<SidecarSaMailbox>(), 4096);
        assert_eq!(std::mem::offset_of!(SidecarSaMailbox, data), 136);
        assert_eq!(SIDECAR_SA_DATA_MAX, 3960);
    }

    #[test]
    fn canonical_hmac_matches_c_test_vector() {
        let key = {
            let mut key = [0u8; 32];
            for (index, byte) in key.iter_mut().enumerate() {
                *byte = 0x10 + index as u8;
            }
            key
        };
        let mut req = SidecarSaRequest {
            magic: SIDECAR_SA_MAILBOX_MAGIC,
            version: SIDECAR_SA_MAILBOX_VERSION,
            state: SIDECAR_SA_STATE_REQUEST,
            opcode: SIDECAR_OP_PING,
            flags: 0,
            pid: 1234,
            uid: 0,
            reserved: 0,
            nonce: 1,
            hmac: [0; 32],
            arg0: 0,
            arg1: 0,
        };
        let input = canonical_hmac_input(req.nonce, req.opcode, req.pid, req.uid, req.flags);
        assert_eq!(
            input,
            [
                0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0xd2, 0x04,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
            ]
        );
        sign_request(&mut req, &key);
        assert_eq!(
            req.hmac,
            [
                0xb4, 0x5e, 0x48, 0x35, 0xe0, 0x50, 0xf1, 0xb8, 0x11, 0xdf, 0x86, 0xce, 0xef, 0x0e,
                0x69, 0x66, 0x37, 0xc1, 0x70, 0xcd, 0xe3, 0xdb, 0x6c, 0xcd, 0x42, 0xbc, 0x94, 0x9c,
                0xe6, 0x42, 0xa4, 0x21,
            ]
        );
        assert!(verify_request(&req, &key));
        req.flags = 1;
        assert!(!verify_request(&req, &key));
    }

    #[test]
    fn key_hex_roundtrip() {
        let key = [0xab_u8; 32];
        let hex = key_to_hex(&key);
        assert_eq!(decode_hex_key(&hex), Some(key));
        assert!(decode_hex_key("xyz").is_none());
    }

    #[test]
    fn formats_boot_trace() {
        let mut trace = vec![0u8; SIDECAR_BOOT_TRACE_SIZE];
        trace[0..4].copy_from_slice(&SIDECAR_BOOT_TRACE_MAGIC.to_le_bytes());
        trace[8..12].copy_from_slice(&1u32.to_le_bytes());
        trace[12..16].copy_from_slice(&9u32.to_le_bytes());
        trace[16..20].copy_from_slice(&(-5i32).to_le_bytes());
        trace[40..44].copy_from_slice(&9u32.to_le_bytes());
        trace[44..48].copy_from_slice(&(-5i32).to_le_bytes());
        let text = format_boot_trace(&trace);
        assert!(text.contains("failed_stage=9"));
        assert!(text.contains("stage=9 status=-5"));
    }
}
