use anyhow::{Context, Ok, Result};
use clap::Parser;
use std::path::PathBuf;

use android_logger::Config;
use log::{LevelFilter, error, info};

use crate::boot_patch::{BootPatchArgs, BootRestoreArgs};
use crate::lkm_image::BootPatchV2Args;
use crate::module::regenerate_preinit;
use crate::{
    apk_sign, assets, debug, defs, init_event, ksu_uapi, ksucalls, module, module_config, sulog,
    utils,
};

/// KernelSU userspace cli
#[derive(Parser, Debug)]
#[command(author, version = defs::FULL_VERSION, about, long_about = None)]
struct Args {
    #[command(subcommand)]
    command: Commands,
}

#[derive(clap::Subcommand, Debug)]
enum Commands {
    /// Manage KernelSU modules
    Module {
        #[command(subcommand)]
        command: Module,
    },

    /// Trigger `post-fs-data` event
    PostFsData,

    /// Trigger `service` event
    Services,

    /// Run sulog reader daemon. Not for user. Use `ksud debug sulogd` to launch daemon.
    #[command(hide = true)]
    Sulogd,

    /// Trigger `boot-complete` event
    BootCompleted,

    /// Load kernelsu.ko and execute late-load stage scripts
    LateLoad {
        /// Use adb root to execute late-load in service mode
        #[arg(long, default_missing_value = "5555", num_args = 0..=1)]
        svc: Option<u16>,

        /// Pass allow_shell=1 when loading kernelsu.ko
        #[arg(long)]
        allow_shell: bool,

        /// Restore adb properties after svc late-load
        #[arg(long)]
        post_svc: bool,

        /// Specify kernel KMI version instead of auto-detection
        #[arg(long)]
        kmi: Option<String>,

        /// manager package name
        #[arg(long, default_value_t = String::from(defs::DEFAULT_PACKAGE_NAME))]
        package_name: String,
    },

    /// Emulate system reboot
    SoftReboot,

    /// Load a kernel module with kallsyms access
    Insmod {
        /// kernel module path
        module: PathBuf,
        /// module load parameters (e.g. key=val key2=val2)
        #[arg(trailing_var_arg = true, allow_hyphen_values = true, num_args = 0..)]
        params: Vec<String>,
    },

    /// Install KernelSU userspace component to system
    Install {
        #[arg(long, default_value = None)]
        adbh: Option<PathBuf>,

        #[arg(long, default_value = None)]
        data_path: Option<PathBuf>,
    },

    /// Unload KernelSU kernel module (LKM Only)
    Unload,

    /// Uninstall KernelSU modules and itself(LKM Only)
    Uninstall {
        #[arg(long, default_value_t = String::from(defs::DEFAULT_PACKAGE_NAME))]
        package_name: String,
    },

    /// SELinux policy Patch tool
    Sepolicy {
        #[command(subcommand)]
        command: Sepolicy,
    },

    /// Manage App Profiles
    Profile {
        #[command(subcommand)]
        command: Profile,
    },

    /// Manage kernel features
    Feature {
        #[command(subcommand)]
        command: Feature,
    },

    /// Patch boot or init_boot images to apply KernelSU
    BootPatch(BootPatchArgs),

    /// Restore boot or init_boot images patched by KernelSU
    BootRestore(BootRestoreArgs),

    /// Patch KernelSU into a boot image
    ///
    /// Always operates on a boot image; never selects init_boot or vendor_boot.
    BootPatchV2(BootPatchV2Args),

    /// Experimental EL1 sidecar tools (opt-in `sidecar` feature)
    #[cfg(feature = "sidecar")]
    Sidecar {
        #[command(subcommand)]
        command: SidecarCommand,
    },

    /// Show boot information
    BootInfo {
        #[command(subcommand)]
        command: BootInfo,
    },
    /// For developers
    Debug {
        #[command(subcommand)]
        command: Debug,
    },
    /// Kernel interface
    Kernel {
        #[command(subcommand)]
        command: Kernel,
    },

    /// Resetprop - Magisk-compatible system property tool
    #[command(disable_help_flag = true)]
    Resetprop {
        /// Arguments passed to resetprop
        #[arg(trailing_var_arg = true, allow_hyphen_values = true, num_args = 0..)]
        args: Vec<String>,
    },

    /// Manage initrc injection
    Initrc {
        #[command(subcommand)]
        command: Initrc,
    },

    /// Manage startup quarantine ledger
    Quarantine {
        #[command(subcommand)]
        command: QuarantineCommand,
    },
}

#[derive(clap::Subcommand, Debug)]
#[cfg(feature = "sidecar")]
enum SidecarCommand {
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
        #[arg(long, default_value_t = String::from(defs::DEFAULT_PACKAGE_NAME))]
        package_name: String,
        /// pass allow_shell=1 when loading kernelsu.ko
        #[arg(long, default_value_t = false)]
        allow_shell: bool,
        /// KMI override passed through to late-load
        #[arg(long)]
        kmi: Option<String>,
    },
}

#[derive(clap::Subcommand, Debug)]
enum QuarantineCommand {
    /// Show ledger stability and pending suspect status
    Status,

    /// List quarantined modules and features
    List,

    /// Clear a quarantine entry by module id or feature name
    Clear {
        /// module id or feature name
        id: String,
    },
}

#[derive(clap::Subcommand, Debug)]
enum BootInfo {
    /// show current kmi version
    CurrentKmi,

    /// show supported kmi versions
    SupportedKmis,

    /// check if device is A/B capable
    IsAbDevice,

    /// show auto-selected boot partition name
    DefaultPartition,

    /// list available partitions for current or OTA toggled slot
    AvailablePartitions,

    /// show slot suffix for current or OTA toggled slot
    SlotSuffix {
        /// toggle to another slot
        #[arg(short = 'u', long, default_value = "false")]
        ota: bool,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Debug {
    /// Set the manager app, kernel CONFIG_KSU_DEBUG should be enabled.
    SetManager {
        /// manager package name
        #[arg(default_value_t = String::from(defs::DEFAULT_PACKAGE_NAME))]
        apk: String,
    },

    /// Get apk size and hash
    GetSign {
        /// apk path
        apk: String,
    },

    /// Root Shell
    Su {
        /// switch to global mount namespace
        #[arg(short, long, default_value = "false")]
        global_mnt: bool,
        /// optional arguments passed to the spawned shell
        #[arg(trailing_var_arg = true, allow_hyphen_values = true, num_args = 0..)]
        args: Vec<String>,
    },

    /// Get kernel version
    Version,

    /// For testing
    Test,

    /// Extract an embedded binary to a specified path
    ExtractBinary {
        /// binary name (e.g. busybox, resetprop, bootctl)
        name: String,
        /// destination file path
        path: PathBuf,
    },

    /// Process mark management
    Mark {
        #[command(subcommand)]
        command: MarkCommand,
    },

    /// Launch sulogd daemon manually
    Sulogd,

    /// Get kernel info
    Info,

    /// Print default package name
    Package,
}

#[derive(clap::Subcommand, Debug)]
enum MarkCommand {
    /// Get mark status for a process (or all)
    Get {
        /// target pid (0 for total count)
        #[arg(default_value = "0")]
        pid: i32,
    },

    /// Mark a process
    Mark {
        /// target pid (0 for all processes)
        #[arg(default_value = "0")]
        pid: i32,
    },

    /// Unmark a process
    Unmark {
        /// target pid (0 for all processes)
        #[arg(default_value = "0")]
        pid: i32,
    },

    /// Refresh mark for all running processes
    Refresh,
}

#[derive(clap::Subcommand, Debug)]
enum Sepolicy {
    /// Patch sepolicy
    Patch {
        /// sepolicy statements
        sepolicy: String,
    },

    /// Apply sepolicy from file
    Apply {
        /// sepolicy file path
        file: String,
    },

    /// Check if sepolicy statement is supported/valid
    Check {
        /// sepolicy statements
        sepolicy: String,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Module {
    /// Install module <ZIP>
    Install {
        /// module zip file path
        zip: String,
    },

    /// Undo module uninstall mark <id>
    UndoUninstall {
        /// module id
        id: String,
    },

    /// Uninstall module <id>
    Uninstall {
        /// module id
        id: String,
    },

    /// enable module <id>
    Enable {
        /// module id
        id: String,
    },

    /// disable module <id>
    Disable {
        // module id
        id: String,
    },

    /// run action for module <id>
    Action {
        // module id
        id: String,
    },

    /// list all modules
    List,

    /// preinit actions run before SELinux policy is loaded
    Preinit {
        #[command(subcommand)]
        command: PreinitCmd,
    },

    /// manage module configuration
    Config {
        /// target internal module name (resolved as internal.<name>)
        #[arg(long)]
        internal: Option<String>,
        #[command(subcommand)]
        command: ModuleConfigCmd,
    },
}

#[derive(clap::Subcommand, Debug)]
enum PreinitCmd {
    /// show per-module preinit state for the next boot
    Status,
    /// re-enable preinit after it was disabled by repeated failed boots
    Reset,
}

#[derive(clap::Subcommand, Debug)]
enum ModuleConfigCmd {
    /// Get a config value
    Get {
        /// config key
        key: String,
    },

    /// Set a config value
    Set {
        /// config key
        key: String,
        /// config value (omit to read from stdin)
        value: Option<String>,
        /// read value from stdin (default if value not provided)
        #[arg(long)]
        stdin: bool,
        /// use temporary config (cleared on reboot)
        #[arg(short, long)]
        temp: bool,
    },

    /// List all config entries
    List,

    /// Delete a config entry
    Delete {
        /// config key
        key: String,
        /// delete from temporary config
        #[arg(short, long)]
        temp: bool,
    },

    /// Clear all config entries
    Clear {
        /// clear temporary config
        #[arg(short, long)]
        temp: bool,
    },
}

#[derive(clap::Subcommand, Debug)]
enum Profile {
    /// get root profile's selinux policy of <package-name>
    GetSepolicy {
        /// package name
        package: String,
    },

    /// set root profile's selinux policy of <package-name> to <profile>
    SetSepolicy {
        /// package name
        package: String,
        /// policy statements
        policy: String,
    },

    /// get template of <id>
    GetTemplate {
        /// template id
        id: String,
    },

    /// set template of <id> to <template string>
    SetTemplate {
        /// template id
        id: String,
        /// template string
        template: String,
    },

    /// delete template of <id>
    DeleteTemplate {
        /// template id
        id: String,
    },

    /// list all templates
    ListTemplates,
}

#[derive(clap::Subcommand, Debug)]
enum Feature {
    /// Get feature value and support status
    Get {
        /// Feature ID or name (su_compat, kernel_umount, sulog, adb_root, selinux_hide, shell_su_adb_only, avc_spoof)
        id: String,
        /// Read from config file
        #[arg(long, default_value_t = false)]
        config: bool,
    },

    /// Set feature value
    Set {
        /// Feature ID or name
        id: String,
        /// Feature value (0=disable, 1=enable)
        value: u64,
    },

    /// List all available features
    List,

    /// Check feature status (supported/unsupported/managed/forced)
    Check {
        /// Feature ID or name (su_compat, kernel_umount, sulog, adb_root, selinux_hide, shell_su_adb_only, avc_spoof)
        id: String,
    },

    /// Load configuration from file and apply to kernel
    Load,

    /// Save current kernel feature states to file
    Save,
}

#[derive(clap::Subcommand, Debug)]
enum Kernel {
    /// Nuke ext4 sysfs
    NukeExt4Sysfs {
        /// mount point
        mnt: String,
    },
    /// Manage umount list
    Umount {
        #[command(subcommand)]
        command: UmountOp,
    },
    /// Notify that module is mounted
    NotifyModuleMounted,
}

#[derive(clap::Subcommand, Debug)]
enum UmountOp {
    /// Add mount point to umount list
    Add {
        /// mount point path
        mnt: String,
        /// umount flags (default: 0, MNT_DETACH: 2)
        #[arg(short, long, default_value = "0")]
        flags: u32,
    },
    /// Delete mount point from umount list
    Del {
        /// mount point path
        mnt: String,
    },
    /// Wipe all entries from umount list
    Wipe,
}

#[derive(clap::Subcommand, Debug)]
enum Initrc {
    /// Regenerate preinit rc file and preinit dirs
    Refresh,
}

#[cfg(feature = "sidecar")]
fn detect_kernel_base() -> u64 {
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

#[cfg(feature = "sidecar")]
fn run_sidecar_command(command: SidecarCommand) -> Result<()> {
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
                None => detect_kernel_base(),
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
                    let _ = unsafe { libc::chown(path_c.as_ptr(), authorized_uid, !0u32) };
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
            if unsafe { libc::getuid() } != 0 {
                anyhow::bail!("sidecar elevation did not yield uid 0");
            }
            crate::late_load::run(&package_name, kmi, allow_shell)
        }
    }
}

pub fn run() -> Result<()> {
    android_logger::init_once(
        Config::default()
            .with_max_level(crate::debug_select!(LevelFilter::Trace, LevelFilter::Info))
            .with_tag("YuSU"),
    );

    ksucalls::setup_sigsys_handler();

    // the kernel executes su with argv[0] = "su" and replace it with us
    let arg0 = std::env::args().next().unwrap_or_default();
    if arg0 == "su" || arg0.ends_with("/su") {
        return crate::su::root_shell();
    }

    if arg0.ends_with("resetprop") {
        let all_args: Vec<String> = std::env::args().collect();
        crate::resetprop::resetprop_main(&all_args)
    }

    let cli = Args::parse();

    log::info!("command: {:?}", cli.command);

    let result = match cli.command {
        Commands::PostFsData => init_event::on_post_fs_data(),
        Commands::BootCompleted => {
            init_event::on_boot_completed();
            Ok(())
        }

        Commands::SoftReboot => crate::soft_reboot::soft_reboot(),

        Commands::Insmod { module, params } => debug::insmod(&module, &params),

        Commands::Module { command } => {
            utils::switch_mnt_ns(1)?;
            match command {
                Module::Install { zip } => module::install_module(&zip),
                Module::UndoUninstall { id } => module::undo_uninstall_module(&id),
                Module::Uninstall { id } => module::uninstall_module(&id),
                Module::Enable { id } => module::enable_module(&id),
                Module::Disable { id } => module::disable_module(&id),
                Module::Action { id } => module::run_action(&id),
                Module::List => module::list_modules(),
                Module::Preinit { command } => match command {
                    PreinitCmd::Status => {
                        crate::preinit::print_status();
                        Ok(())
                    }
                    PreinitCmd::Reset => crate::preinit::reset_bootcount(),
                },
                Module::Config { internal, command } => {
                    let module_id = match internal {
                        Some(internal_name) => format!("internal.{internal_name}"),
                        None => std::env::var("KSU_MODULE").map_err(|_| {
                            anyhow::anyhow!(
                                "This command must be run in the context of a module or passed --internal <name>"
                            )
                        })?,
                    };
                    crate::module::validate_module_id(&module_id)?;

                    match command {
                        ModuleConfigCmd::Get { key } => {
                            // Use merge_configs to respect priority (temp overrides persist)
                            let config = module_config::merge_configs(&module_id)?;
                            match config.get(&key) {
                                Some(value) => {
                                    println!("{value}");
                                    Ok(())
                                }
                                None => anyhow::bail!("Key '{key}' not found"),
                            }
                        }
                        ModuleConfigCmd::Set {
                            key,
                            value,
                            stdin,
                            temp,
                        } => {
                            // Validate key at CLI layer for better user experience
                            module_config::validate_config_key(&key)?;

                            // Read value from stdin or argument
                            let value_str = match value {
                                Some(v) if !stdin => v,
                                _ => {
                                    // Read from stdin
                                    use std::io::Read;
                                    let mut buffer = String::new();
                                    std::io::stdin()
                                        .read_to_string(&mut buffer)
                                        .context("Failed to read from stdin")?;
                                    buffer
                                }
                            };

                            // Validate value
                            module_config::validate_config_value(&value_str)?;

                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::set_config_value(
                                &module_id,
                                &key,
                                &value_str,
                                config_type,
                            )
                        }
                        ModuleConfigCmd::List => {
                            let config = module_config::merge_configs(&module_id)?;
                            if config.is_empty() {
                                println!("No config entries found");
                            } else {
                                for (key, value) in config {
                                    println!("{key}={value}");
                                }
                            }
                            Ok(())
                        }
                        ModuleConfigCmd::Delete { key, temp } => {
                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::delete_config_value(&module_id, &key, config_type)
                        }
                        ModuleConfigCmd::Clear { temp } => {
                            let config_type = if temp {
                                module_config::ConfigType::Temp
                            } else {
                                module_config::ConfigType::Persist
                            };
                            module_config::clear_config(&module_id, config_type)
                        }
                    }
                }
            }
        }
        Commands::Install { adbh, data_path } => utils::install(adbh, data_path),
        Commands::Unload => crate::unload::unload(),
        Commands::Uninstall { package_name } => utils::uninstall(&package_name),
        Commands::Sepolicy { command } => match command {
            Sepolicy::Patch { sepolicy } => crate::sepolicy::live_patch(&sepolicy),
            Sepolicy::Apply { file } => crate::sepolicy::apply_file(file),
            Sepolicy::Check { sepolicy } => crate::sepolicy::check_rule(&sepolicy),
        },
        Commands::LateLoad {
            svc,
            allow_shell,
            post_svc,
            kmi,
            package_name,
        } => {
            if let Some(port) = svc {
                return crate::magica::run(port, &package_name, allow_shell).map_err(|e| {
                    error!("Error running service mode: {e}");
                    e
                });
            }
            let result = crate::late_load::run(&package_name, kmi, allow_shell);
            if post_svc {
                info!("Restoring adb properties (post-svc cleanup)...");
                if let Err(e) = crate::magica::disable_adb_root() {
                    error!("disable adb root failed: {e}");
                }
            }
            result
        }
        Commands::Services => {
            if ksucalls::get_version() <= 0 {
                info!("KernelSU not available, exiting services");
                std::process::exit(0);
            }
            init_event::on_services();
            Ok(())
        }
        Commands::Sulogd => sulog::run_sulogd(),
        Commands::Profile { command } => match command {
            Profile::GetSepolicy { package } => crate::profile::get_sepolicy(&package),
            Profile::SetSepolicy { package, policy } => {
                crate::profile::set_sepolicy(&package, policy)
            }
            Profile::GetTemplate { id } => crate::profile::get_template(&id),
            Profile::SetTemplate { id, template } => crate::profile::set_template(&id, template),
            Profile::DeleteTemplate { id } => crate::profile::delete_template(&id),
            Profile::ListTemplates => crate::profile::list_templates(),
        },

        Commands::Feature { command } => match command {
            Feature::Get { id, config } => {
                if config {
                    crate::feature::get_feature_config(&id)
                } else {
                    crate::feature::get_feature(&id)
                }
            }
            Feature::Set { id, value } => crate::feature::set_feature(&id, value),
            Feature::List => {
                crate::feature::list_features();
                Ok(())
            }
            Feature::Check { id } => crate::feature::check_feature(&id),
            Feature::Load => crate::feature::load_config_and_apply(),
            Feature::Save => crate::feature::save_config(),
        },

        Commands::Debug { command } => match command {
            Debug::SetManager { apk } => debug::set_manager(&apk),
            Debug::GetSign { apk } => {
                let sign = apk_sign::get_apk_signature(&apk)?;
                println!("size: {:#x}, hash: {}", sign.0, sign.1);
                Ok(())
            }
            Debug::Version => {
                println!("Kernel Version: {}", ksucalls::get_version());
                Ok(())
            }
            Debug::Su { global_mnt, args } => crate::su::grant_root(global_mnt, &args),
            Debug::Test => assets::ensure_binaries(false),
            Debug::ExtractBinary { name, path } => {
                let data = assets::get_asset_data(&name)?;
                utils::ensure_binary(&path, &data, false)
            }
            Debug::Mark { command } => match command {
                MarkCommand::Get { pid } => debug::mark_get(pid),
                MarkCommand::Mark { pid } => debug::mark_set(pid),
                MarkCommand::Unmark { pid } => debug::mark_unset(pid),
                MarkCommand::Refresh => debug::mark_refresh(),
            },
            Debug::Sulogd => sulog::ensure_sulogd_running(),
            Debug::Info => {
                let info = ksucalls::get_info();
                println!("version: {}", info.version);
                println!("flags: 0x{:x}", info.flags);
                println!("uapi_version: {}", info.uapi_version);
                println!("features: 0x{:x}", info.features);
                println!("lkm: {}", ksucalls::is_lkm());
                println!(
                    "bundled: {}",
                    (info.flags & ksu_uapi::KSU_GET_INFO_FLAG_BUNDLED) != 0
                );
                println!("late_load: {}", ksucalls::is_late_load());
                println!("runtime_mode: {}", ksucalls::runtime_mode());
                println!(
                    "pr_build: {}",
                    (info.flags & ksu_uapi::KSU_GET_INFO_FLAG_PR_BUILD) != 0
                );
                Ok(())
            }
            Debug::Package => {
                println!("{}", defs::DEFAULT_PACKAGE_NAME);
                Ok(())
            }
        },

        Commands::BootPatch(boot_patch) => crate::boot_patch::patch(boot_patch),

        Commands::BootInfo { command } => match command {
            BootInfo::CurrentKmi => {
                let kmi = crate::boot_patch::get_current_kmi()?;
                println!("{kmi}");
                // return here to avoid printing the error message
                return Ok(());
            }
            BootInfo::SupportedKmis => {
                let kmi = crate::assets::list_supported_kmi();
                for kmi in &kmi {
                    println!("{kmi}");
                }
                return Ok(());
            }
            BootInfo::IsAbDevice => {
                let val = crate::utils::getprop("ro.build.ab_update")
                    .unwrap_or_else(|| String::from("false"));
                let is_ab = val.trim().to_lowercase() == "true";
                println!("{}", if is_ab { "true" } else { "false" });
                return Ok(());
            }
            BootInfo::DefaultPartition => {
                let kmi = crate::boot_patch::get_current_kmi().unwrap_or_else(|_| String::new());
                let name = crate::boot_patch::choose_boot_partition(&kmi, false, &None);
                println!("{name}");
                return Ok(());
            }
            BootInfo::SlotSuffix { ota } => {
                let suffix = crate::boot_patch::get_slot_suffix(ota);
                println!("{suffix}");
                return Ok(());
            }
            BootInfo::AvailablePartitions => {
                let parts = crate::boot_patch::list_available_partitions();
                for p in &parts {
                    println!("{p}");
                }
                return Ok(());
            }
        },
        Commands::BootRestore(boot_restore) => crate::boot_patch::restore(boot_restore),
        Commands::BootPatchV2(patch) => crate::lkm_image::patch_boot(&patch),
        #[cfg(feature = "sidecar")]
        Commands::Sidecar { command } => run_sidecar_command(command),
        Commands::Resetprop { args } => {
            let mut full_args = vec!["resetprop".to_string()];
            full_args.extend(args);
            crate::resetprop::resetprop_main(&full_args)
        }

        Commands::Kernel { command } => match command {
            Kernel::NukeExt4Sysfs { mnt } => ksucalls::nuke_ext4_sysfs(&mnt),
            Kernel::Umount { command } => match command {
                UmountOp::Add { mnt, flags } => ksucalls::umount_list_add(&mnt, flags),
                UmountOp::Del { mnt } => ksucalls::umount_list_del(&mnt),
                UmountOp::Wipe => ksucalls::umount_list_wipe(),
            },
            Kernel::NotifyModuleMounted => {
                ksucalls::report_module_mounted();
                Ok(())
            }
        },
        Commands::Initrc { command } => match command {
            Initrc::Refresh => regenerate_preinit(),
        },
        Commands::Quarantine { command } => match command {
            QuarantineCommand::Status => {
                let ledger = crate::quarantine::load_system_ledger();
                println!("generation: {}", ledger.generation);
                println!("boot_stable: {}", ledger.boot_stable);
                println!("pending_failures: {}", ledger.pending_failures);
                match &ledger.pending_suspect {
                    Some(suspect) => println!("pending_suspect: {:?}/{}", suspect.kind, suspect.id),
                    None => println!("pending_suspect: none"),
                }
                println!("quarantined: {}", ledger.quarantined.len());
                Ok(())
            }
            QuarantineCommand::List => {
                let ledger = crate::quarantine::load_system_ledger();
                if ledger.quarantined.is_empty() {
                    println!("No quarantined entries");
                } else {
                    for entry in &ledger.quarantined {
                        println!("{:?}\t{}\t{}", entry.kind, entry.id, entry.reason);
                    }
                }
                Ok(())
            }
            QuarantineCommand::Clear { id } => {
                let removed = crate::quarantine::clear_entry(&id)?;
                if removed == 0 {
                    println!("No quarantine entry for {id}");
                } else {
                    println!("Cleared {removed} entry/entries for {id}");
                }
                Ok(())
            }
        },
    };

    if let Err(e) = &result {
        log::error!("Error: {e:?}");
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn debug_su_parses_optional_shell_args() {
        let bare = Args::try_parse_from(["ksud", "debug", "su"]).unwrap();
        assert!(matches!(
            bare.command,
            Commands::Debug {
                command: Debug::Su {
                    global_mnt: false,
                    ref args
                }
            } if args.is_empty()
        ));

        let global = Args::try_parse_from(["ksud", "debug", "su", "-g"]).unwrap();
        assert!(matches!(
            global.command,
            Commands::Debug {
                command: Debug::Su {
                    global_mnt: true,
                    ref args
                }
            } if args.is_empty()
        ));

        let with_cmd =
            Args::try_parse_from(["ksud", "debug", "su", "--", "-c", "echo hi"]).unwrap();
        assert!(matches!(
            with_cmd.command,
            Commands::Debug {
                command: Debug::Su {
                    global_mnt: false,
                    ref args
                }
            } if args == &["-c", "echo hi"]
        ));
    }
}
