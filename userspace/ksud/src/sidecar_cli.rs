// SPDX-License-Identifier: GPL-2.0-only

//! Sidecar CLI shared by Android and host `ksud` builds.

use std::path::PathBuf;

use anyhow::{Context, Result};
use clap::Subcommand;

#[derive(Subcommand, Debug)]
pub enum SidecarCommand {
    /// Patch a boot.img v3/v4 for temporary `fastboot boot` sidecar testing.
    Patch {
        /// input boot.img path
        #[arg(long)]
        boot: PathBuf,
        /// output patched boot.img path (never flashed automatically)
        #[arg(long)]
        output: PathBuf,
        /// DTB source (defaults to /sys/firmware/fdt)
        #[arg(long)]
        dtb: Option<PathBuf>,
        /// destination path for the generated 32-byte auth key
        #[arg(long)]
        key_out: Option<PathBuf>,
        /// authorized manager UID in addition to uid 0
        #[arg(long, default_value_t = 0)]
        authorized_uid: u32,
        /// physical kernel base address (hex), auto-detected when omitted
        #[arg(long)]
        kernel_base: Option<String>,
    },
    /// Probe sidecar SA channel status
    Status {
        /// auth key as 64-char hex or file path
        #[arg(long)]
        key: Option<String>,
    },
    /// Read and print the sidecar boot_trace
    Trace {
        /// auth key as 64-char hex or file path
        #[arg(long)]
        key: String,
    },
    /// Elevate via sidecar and re-load kernelsu.ko without rebooting
    Revive {
        /// auth key as 64-char hex or file path
        #[arg(long)]
        key: String,
        /// manager package name
        #[arg(long, default_value = "com.vorthas")]
        package_name: String,
        /// pass allow_shell=1 when loading kernelsu.ko
        #[arg(long, default_value_t = false)]
        allow_shell: bool,
        /// KMI override passed through to late-load
        #[arg(long)]
        kmi: Option<String>,
    },
}

#[cfg(feature = "sidecar")]
pub fn run_sidecar_command(command: SidecarCommand) -> Result<()> {
    use std::os::unix::fs::PermissionsExt;

    match command {
        SidecarCommand::Patch {
            boot,
            output,
            dtb,
            key_out,
            authorized_uid,
            kernel_base,
        } => {
            let boot_data = std::fs::read(&boot)
                .with_context(|| format!("failed to read boot image {}", boot.display()))?;
            let kernel = crate::sidecar_patch::extract_kernel_from_boot_image(&boot_data)?;
            let (profile, anchors) =
                crate::lkm_image::extract_sidecar_profile_and_anchors(&kernel)?;
            let required_image_size =
                crate::sidecar_patch::required_kernel_image_size(kernel.len())?;
            let anchors = anchors.with_image_size(anchors.image_size.max(required_image_size))?;
            let dtb_path = dtb.unwrap_or_else(|| PathBuf::from("/sys/firmware/fdt"));
            let dtb_data = std::fs::read(&dtb_path)
                .with_context(|| format!("failed to read DTB {}", dtb_path.display()))?;
            let fdt = crate::sidecar_fdt::parse_fdt(&dtb_data)?;
            let base = match kernel_base {
                Some(value) => u64::from_str_radix(value.trim_start_matches("0x"), 16)?,
                None => ksu_core::sidecar::default_kernel_base(),
            };
            let plan = crate::sidecar_fdt::plan_layout(
                &fdt,
                base,
                anchors.image_size,
                None,
                4 * 1024 * 1024,
            )?;
            let key = crate::sidecar_patch::random_auth_key()?;
            let params = crate::sidecar_patch::PatchParams {
                boot_image: &boot_data,
                profile: &profile,
                anchors: &anchors,
                auth_key: &key,
                plan: &plan,
                dtb: &dtb_data,
                authorized_uid,
                failover: true,
            };
            let report = crate::sidecar_patch::patch_boot_image(&params)?;
            std::fs::write(&output, &report.patched)
                .with_context(|| format!("failed to write {}", output.display()))?;
            let key_path =
                key_out.unwrap_or_else(|| PathBuf::from(ksu_core::sidecar::SIDECAR_KEY_PATH));
            if let Some(parent) = key_path.parent()
                && !parent.as_os_str().is_empty()
            {
                std::fs::create_dir_all(parent)?;
            }
            std::fs::write(&key_path, format!("{}\n", report.key_hex))?;
            let _ = std::fs::set_permissions(&key_path, std::fs::Permissions::from_mode(0o600));
            if authorized_uid != 0 {
                use std::os::unix::ffi::OsStrExt;
                if let std::result::Result::Ok(path_c) =
                    std::ffi::CString::new(key_path.as_os_str().as_bytes())
                {
                    // Keep the key private to root and the authorized Manager UID.
                    let _ =
                        unsafe { ksu_core::sidecar::chown_file(path_c.as_ptr(), authorized_uid) };
                }
            }
            println!(
                "version: {} entry_offset: {} reserved: 0x{:x}..0x{:x}",
                report.version,
                report.entry_offset,
                plan.reserved_base,
                plan.reserved_base + plan.reserved_size
            );
            println!("auth key written to {}", key_path.display());
            println!(
                "{}",
                crate::sidecar_patch::describe_flash_safety(&output.display().to_string())
            );
            Ok(())
        }
        SidecarCommand::Status { key } => {
            if let Some(spec) = key {
                let key = ksu_core::sidecar::load_key(&spec)?;
                match ksu_core::sidecar::ping(&key) {
                    std::result::Result::Ok(value) => {
                        println!("sidecar: running (ping=0x{value:x})");
                    }
                    std::result::Result::Err(error) => {
                        println!("sidecar: not running ({error})");
                    }
                }
            } else if ksu_core::sidecar::probe_running() {
                println!("sidecar: running");
            } else {
                println!("sidecar: not running");
            }
            Ok(())
        }
        SidecarCommand::Trace { key } => {
            let key = ksu_core::sidecar::load_key(&key)?;
            let trace = ksu_core::sidecar::fetch_boot_trace(&key)?;
            let text = ksu_core::sidecar::format_boot_trace(&trace);
            if text.is_empty() {
                println!("sidecar: no boot_trace available");
            } else {
                print!("{text}");
            }
            Ok(())
        }
        SidecarCommand::Revive {
            key,
            package_name,
            allow_shell,
            kmi,
        } => {
            let key = ksu_core::sidecar::load_key(&key)?;
            ksu_core::sidecar::elevate_current_process(&key)?;
            if ksu_core::sidecar::current_uid() != 0 {
                anyhow::bail!("sidecar elevation did not yield uid 0");
            }
            crate::sidecar_revive::run(&package_name, kmi, allow_shell)
        }
    }
}
