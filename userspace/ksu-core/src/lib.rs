#![deny(clippy::all, clippy::pedantic)]
#![warn(clippy::nursery)]
#![allow(
    clippy::module_name_repetitions,
    clippy::cast_possible_truncation,
    clippy::cast_sign_loss,
    clippy::cast_possible_wrap,
    clippy::missing_errors_doc,
    clippy::missing_panics_doc,
    clippy::must_use_candidate
)]

#[cfg(feature = "archive")]
pub mod archive;
#[cfg(feature = "payload")]
pub mod boot_kmi;
pub mod driver;
pub mod hmac;
#[cfg(feature = "payload")]
pub mod payload;
pub mod profile;
#[cfg(feature = "sidecar")]
pub mod sidecar;
pub mod supercall;
pub mod uapi;
