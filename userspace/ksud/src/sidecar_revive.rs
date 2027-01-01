// SPDX-License-Identifier: GPL-2.0-only

//! Sidecar revive: SA elevation then late-load kernelsu.ko.

use anyhow::Result;

#[cfg(target_os = "android")]
pub fn run(package_name: &str, kmi: Option<String>, allow_shell: bool) -> Result<()> {
    crate::late_load::run(&package_name.to_owned(), kmi, allow_shell)
}

#[cfg(not(target_os = "android"))]
pub fn run(_package_name: &str, _kmi: Option<String>, _allow_shell: bool) -> Result<()> {
    anyhow::bail!("sidecar revive requires the Android build of ksud")
}
