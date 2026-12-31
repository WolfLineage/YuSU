#![deny(clippy::all, clippy::pedantic)]
#![warn(clippy::nursery)]
#![allow(
    clippy::cast_possible_truncation,
    clippy::cast_possible_wrap,
    clippy::cast_sign_loss,
    clippy::missing_errors_doc,
    clippy::missing_panics_doc,
    clippy::module_name_repetitions,
    clippy::must_use_candidate,
    clippy::needless_pass_by_value
)]

mod archive_jni;
mod natives;
mod payload_jni;
#[cfg(target_os = "android")]
mod pty;

use std::ffi::c_void;
use std::panic::{AssertUnwindSafe, catch_unwind};

use jni::JavaVM;
use jni::sys::{JNI_VERSION_1_6, jint};
use ksu_core::driver::{DriverFdMode, set_mode};

/// Initializes logging and configures `ksu-core` for Manager (`ScanOnly`) mode
/// when `libyscore.so` is loaded by the JVM.
#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(_vm: JavaVM, _reserved: *mut c_void) -> jint {
    #[cfg(target_os = "android")]
    android_logger::init_once(
        android_logger::Config::default()
            .with_tag("YuSUCore")
            .with_max_level(log::LevelFilter::Debug),
    );
    set_mode(DriverFdMode::ScanOnly);
    JNI_VERSION_1_6
}

/// Runs a fallible JNI entrypoint body, logging any error or unwind and
/// returning `default` so no panic can ever cross the FFI boundary.
pub(crate) fn jni_guard<T, F>(op: &str, default: T, f: F) -> T
where
    F: FnOnce() -> jni::errors::Result<T>,
{
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(Ok(val)) => val,
        Ok(Err(err)) => {
            log::error!("{op} failed: {err}");
            default
        }
        Err(_) => {
            log::error!("{op} panicked");
            default
        }
    }
}

/// Runs a fallible void JNI entrypoint body, logging any error or unwind so no
/// panic can ever cross the FFI boundary.
pub(crate) fn jni_guard_void<F>(op: &str, f: F)
where
    F: FnOnce() -> jni::errors::Result<()>,
{
    jni_guard(op, (), f);
}
