use anyhow::{Context, Result, bail};
use goblin::elf::{Elf, section_header, sym::Sym};
use scroll::{Pwrite, ctx::SizeWith};
use std::collections::{HashMap, HashSet};
use std::ffi::CStr;
use std::fs::{self, File, OpenOptions};
use std::io::{BufRead, BufReader, ErrorKind, Read, Seek, SeekFrom};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};

#[path = "../../ksu-core/src/vermagic_elf.rs"]
mod vermagic_elf;

struct Kptr {
    value: String,
}

impl Kptr {
    pub fn new() -> Result<Self> {
        let value = fs::read_to_string("/proc/sys/kernel/kptr_restrict")?;
        fs::write("/proc/sys/kernel/kptr_restrict", "1")?;
        Ok(Kptr { value })
    }
}

impl Drop for Kptr {
    fn drop(&mut self) {
        let _ = fs::write("/proc/sys/kernel/kptr_restrict", self.value.as_bytes());
    }
}

pub struct KptrOwnedIter<I> {
    _kptr: Kptr,
    iter: I,
}

impl<I: Iterator> Iterator for KptrOwnedIter<I> {
    type Item = I::Item;

    fn next(&mut self) -> Option<Self::Item> {
        self.iter.next()
    }
}

pub fn kernel_symbols_iter() -> Result<impl Iterator<Item = (String, u64)>> {
    let kptr = Kptr::new()?;

    let iter = BufReader::new(File::open("/proc/kallsyms")?)
        .lines()
        // https://github.com/torvalds/linux/blob/7f87a5ea75f011d2c9bc8ac0167e5e2d1adb1594/kernel/kallsyms.c#L727
        // We can stop read as soon as we read all kernel symbols
        .map_while(|line| {
            line.ok().and_then(|line| {
                let mut splits = line.split_whitespace();
                splits
                    .next()
                    .and_then(|addr| u64::from_str_radix(addr, 16).ok())
                    .and_then(|addr| {
                        splits
                            .nth(1)
                            .take_if(|_| splits.next().is_none()) // stop at module symbols
                            .map(|symbol| {
                                (
                                    symbol
                                        .find("$")
                                        .or_else(|| symbol.find(".llvm."))
                                        .map(|pos| &symbol[0..pos])
                                        .unwrap_or(symbol)
                                        .to_owned(),
                                    addr,
                                )
                            })
                    })
            })
        });

    Ok(KptrOwnedIter { _kptr: kptr, iter })
}

pub fn for_each_kernel_symbols<F: FnMut(&(String, u64)) -> Result<bool>>(mut f: F) -> Result<()> {
    for item in kernel_symbols_iter()? {
        if !f(&item)? {
            break;
        }
    }
    Ok(())
}

const O_NONBLOCK: i32 = 0x800;

#[cfg(target_os = "android")]
fn raw_init_module(buffer: &[u8], params: &CStr) -> std::io::Result<()> {
    rustix::system::init_module(buffer, params).map_err(std::io::Error::from)
}

#[cfg(not(target_os = "android"))]
fn raw_init_module(_buffer: &[u8], _params: &CStr) -> std::io::Result<()> {
    Err(std::io::Error::new(
        ErrorKind::Unsupported,
        "init_module is only available on Android/Linux",
    ))
}

fn open_kmsg_at_end() -> Result<File> {
    let mut last_error = None;

    for path in ["/dev/kmsg", "/kmsg"] {
        match OpenOptions::new()
            .read(true)
            .custom_flags(O_NONBLOCK)
            .open(path)
        {
            Ok(mut file) => {
                file.seek(SeekFrom::End(0))
                    .with_context(|| format!("Cannot seek {path} to end"))?;

                log::info!("Reading kernel log from {path}");
                return Ok(file);
            }
            Err(error) => {
                last_error = Some((path, error));
            }
        }
    }

    match last_error {
        Some((path, error)) => {
            Err(error).with_context(|| format!("Cannot open kernel log device, last tried {path}"))
        }
        None => bail!("No kernel log device candidate"),
    }
}

fn read_new_kmsg(file: &mut File) -> Result<String> {
    let mut output = Vec::new();
    let mut record = [0u8; 8192];

    loop {
        match file.read(&mut record) {
            Ok(0) => break,
            Ok(length) => {
                output.extend_from_slice(&record[..length]);
                output.push(b'\n');
            }
            Err(error) if error.kind() == ErrorKind::WouldBlock => break,
            Err(error) => return Err(error).context("Cannot read /dev/kmsg"),
        }
    }

    Ok(String::from_utf8_lossy(&output).into_owned())
}

fn extract_required_vermagic(kmsg: &str) -> Option<String> {
    const PREFIX: &str = "version magic '";
    const SEPARATOR: &str = "' should be '";

    for record in kmsg.lines().rev() {
        let message = record
            .split_once(';')
            .map(|(_, message)| message)
            .unwrap_or(record);

        let Some(prefix_position) = message.find(PREFIX) else {
            continue;
        };
        let after_prefix = &message[prefix_position + PREFIX.len()..];

        let Some(separator_position) = after_prefix.find(SEPARATOR) else {
            continue;
        };
        let required = &after_prefix[separator_position + SEPARATOR.len()..];

        let Some(end_quote) = required.find('\'') else {
            continue;
        };
        let required = &required[..end_quote];

        if !required.is_empty() {
            return Some(required.to_owned());
        }
    }

    None
}

fn replace_module_vermagic(buffer: &mut Vec<u8>, required_vermagic: &str) -> Result<()> {
    vermagic_elf::replace_module_vermagic(buffer, required_vermagic)
        .context("Cannot relocate and rewrite .modinfo")?;
    log::info!(
        "Replaced module vermagic with kernel-required value: {:?}",
        required_vermagic
    );
    Ok(())
}

fn read_running_release() -> Option<String> {
    let release = fs::read_to_string("/proc/sys/kernel/osrelease").ok()?;
    let release = release.trim();
    (!release.is_empty()).then(|| release.to_owned())
}

fn probe_vermagic_in_dirs(dirs: &[PathBuf], running_release: Option<&str>) -> Option<String> {
    for dir in dirs {
        let Ok(entries) = fs::read_dir(dir) else {
            continue;
        };
        let mut candidates = entries
            .flatten()
            .map(|entry| entry.path())
            .filter(|path| path.extension().is_some_and(|ext| ext == "ko"))
            .collect::<Vec<_>>();
        candidates.sort();
        for candidate in candidates {
            let Ok(data) = fs::read(&candidate) else {
                continue;
            };
            let Ok(Some(vermagic)) = vermagic_elf::read_module_vermagic(&data) else {
                continue;
            };
            if let Some(release) = running_release {
                let module_release = vermagic.split_whitespace().next().unwrap_or("");
                if module_release != release {
                    continue;
                }
            }
            return Some(vermagic);
        }
    }
    None
}

fn probe_running_vermagic() -> Option<String> {
    let release = read_running_release();
    let mut dirs = vec![
        PathBuf::from("/vendor/lib/modules"),
        PathBuf::from("/vendor_dlkm/lib/modules"),
        PathBuf::from("/odm/lib/modules"),
        PathBuf::from("/system/lib/modules"),
        PathBuf::from("/lib/modules"),
    ];
    if let Some(release) = &release {
        dirs.insert(0, Path::new("/lib/modules").join(release));
    }
    probe_vermagic_in_dirs(&dirs, release.as_deref())
}

/// Rewrites the module vermagic before the first init_module when the running
/// kernel's vermagic is known, avoiding a failed load and dmesg warning.
fn align_vermagic_for_load(buffer: &mut Vec<u8>, required_vermagic: Option<&str>) -> Result<bool> {
    let Some(required_vermagic) = required_vermagic else {
        return Ok(false);
    };
    let Some(current) = vermagic_elf::read_module_vermagic(buffer)? else {
        return Ok(false);
    };
    if current == required_vermagic {
        return Ok(false);
    }
    replace_module_vermagic(buffer, required_vermagic)?;
    Ok(true)
}

fn module_versions_entries(buffer: &[u8]) -> Result<Vec<(usize, String)>> {
    let Some(section) = vermagic_elf::find_module_section(buffer, "__versions")? else {
        return Ok(Vec::new());
    };
    if section.size == 0 {
        return Ok(Vec::new());
    }
    let entry_size = if section.entry_size == 0 {
        64usize
    } else {
        section.entry_size
    };
    if entry_size < 16 || section.size % entry_size != 0 {
        bail!("Malformed __versions section");
    }
    let mut entries = Vec::new();
    for index in 0..section.size / entry_size {
        let entry_offset = section.offset + index * entry_size;
        let name_start = entry_offset + 8;
        let name_end = section.offset + (index + 1) * entry_size;
        let name_bytes = buffer
            .get(name_start..name_end)
            .context("__versions entry outside module buffer")?;
        let length = name_bytes
            .iter()
            .position(|byte| *byte == 0)
            .unwrap_or(name_bytes.len());
        if length == 0 {
            continue;
        }
        let name = std::str::from_utf8(&name_bytes[..length])
            .context("__versions symbol name is not UTF-8")?;
        entries.push((entry_offset, name.to_owned()));
    }
    Ok(entries)
}

fn apply_version_crcs(buffer: &mut [u8], crcs: &HashMap<String, u64>) -> Result<usize> {
    let Some(section) = vermagic_elf::find_module_section(buffer, "__versions")? else {
        return Ok(0);
    };
    if section.size == 0 {
        return Ok(0);
    }
    let entries = module_versions_entries(buffer)?;
    let mut patched = 0;
    for (entry_offset, name) in entries {
        let Some(&crc) = crcs.get(&name) else {
            continue;
        };
        let bytes = if section.little_endian {
            crc.to_le_bytes()
        } else {
            crc.to_be_bytes()
        };
        let destination = buffer
            .get_mut(entry_offset..entry_offset + 8)
            .context("__versions entry outside module buffer")?;
        if destination != bytes {
            destination.copy_from_slice(&bytes);
            patched += 1;
        }
    }
    Ok(patched)
}

fn resolve_kernel_crcs(names: &[String]) -> Result<HashMap<String, u64>> {
    let mut wanted = names
        .iter()
        .map(|name| format!("__crc_{name}"))
        .collect::<HashSet<_>>();
    let mut found = HashMap::new();
    if wanted.is_empty() {
        return Ok(found);
    }
    for_each_kernel_symbols(|(symbol, addr)| {
        if let Some(name) = symbol.strip_prefix("__crc_")
            && wanted.remove(name)
        {
            found.insert(name.to_owned(), *addr);
        }
        Ok(!wanted.is_empty())
    })
    .context("Cannot read /proc/kallsyms for __crc_* symbols")?;
    Ok(found)
}

/// Once every undefined symbol has been bound to SHN_ABS, the kernel's
/// CONFIG_MODVERSIONS check still validates `__versions` CRCs (in particular
/// module_layout). Rewrite those CRCs in place to the running kernel's values
/// while preserving the section layout and the symbol table.
fn patch_versions_after_full_binding(buffer: &mut [u8]) -> Result<usize> {
    let entries = module_versions_entries(buffer)?;
    if entries.is_empty() {
        return Ok(0);
    }
    let names = entries
        .into_iter()
        .map(|(_, name)| name)
        .collect::<Vec<_>>();
    let crcs = resolve_kernel_crcs(&names)?;
    if crcs.is_empty() {
        log::warn!(
            "Module has {} __versions entries but no __crc_* symbols were resolved",
            names.len()
        );
        return Ok(0);
    }
    let patched = apply_version_crcs(buffer, &crcs)?;
    if patched != 0 {
        log::info!("Adjusted {patched} __versions CRC entries after full symbol binding");
    }
    Ok(patched)
}

type UndefinedSymbols = HashMap<String, (Sym, usize)>;

/// Collect the undefined symbols of an ELF kernel module, keyed by name, with
/// the file offset of each symbol table entry.
fn undefined_symbols(buffer: &[u8]) -> Result<(UndefinedSymbols, goblin::container::Ctx)> {
    let elf = Elf::parse(buffer)?;
    let ctx = *elf.syms.ctx();

    let mut unresolved_symbols = HashMap::new();
    for (index, sym) in elf.syms.iter().enumerate() {
        if index == 0 {
            continue;
        }

        if sym.st_shndx != section_header::SHN_UNDEF as usize {
            continue;
        }

        let Some(name) = elf.strtab.get_at(sym.st_name) else {
            continue;
        };

        let offset = elf.syms.offset() + index * Sym::size_with(elf.syms.ctx());
        unresolved_symbols.insert(name.to_owned(), (sym, offset));
    }

    Ok((unresolved_symbols, ctx))
}

fn bind_symbol(
    buffer: &mut [u8],
    (mut sym, offset): (Sym, usize),
    addr: u64,
    ctx: goblin::container::Ctx,
) -> Result<()> {
    sym.st_shndx = section_header::SHN_ABS as usize;
    sym.st_value = addr;
    buffer.pwrite_with(sym, offset, ctx)?;
    Ok(())
}

/// Resolve `names` against /proc/kallsyms, one address per name. The first
/// match in kallsyms order wins.
pub fn resolve_kallsyms(names: &[&str]) -> Result<Vec<Option<u64>>> {
    let mut addrs = vec![None; names.len()];
    let mut pending: HashMap<&str, usize> = names
        .iter()
        .enumerate()
        .map(|(i, name)| (*name, i))
        .collect();

    if !pending.is_empty() {
        for_each_kernel_symbols(|(symbol, addr)| {
            if let Some(i) = pending.remove(symbol.as_str()) {
                addrs[i] = Some(*addr);
            }

            Ok(!pending.is_empty())
        })
        .context("Cannot parse kallsyms")?;
    }

    Ok(addrs)
}

/// Relocate undefined symbols in an ELF kernel module buffer using /proc/kallsyms,
/// then load it via init_module syscall.
pub fn load_module(data: &[u8], params: &CStr) -> Result<()> {
    load_module_with_resolver(data, params, resolve_kallsyms)
}

/// Relocate undefined symbols in an ELF kernel module buffer with `resolve`,
/// then load it via init_module syscall. `resolve` gets all undefined symbol
/// names at once and returns one address per name; symbols it does not know
/// are left undefined for the kernel to bind against its exports.
pub fn load_module_with_resolver<F>(data: &[u8], params: &CStr, resolve: F) -> Result<()>
where
    F: FnOnce(&[&str]) -> Result<Vec<Option<u64>>>,
{
    let mut buffer = data.to_vec();
    let (unresolved_symbols, ctx) = undefined_symbols(&buffer)?;
    let mut all_bound = true;

    if !unresolved_symbols.is_empty() {
        let names: Vec<&str> = unresolved_symbols.keys().map(String::as_str).collect();
        let addrs = resolve(&names).context("Cannot resolve symbols")?;
        if addrs.len() != names.len() {
            bail!(
                "Resolver returned {} addresses for {} symbols",
                addrs.len(),
                names.len()
            );
        }

        for (name, addr) in names.iter().zip(addrs) {
            match addr {
                Some(addr) => bind_symbol(&mut buffer, unresolved_symbols[*name], addr, ctx)?,
                None => {
                    all_bound = false;
                    log::warn!("Cannot find symbol: {}", name);
                }
            }
        }
    }

    if all_bound {
        patch_versions_after_full_binding(&mut buffer)
            .context("Cannot adjust module __versions CRCs")?;
    }

    init_module_buffer(buffer, params)
}

/// Load a symbol-bound module image, retrying once with the kernel's vermagic
/// when the first attempt is rejected over a vermagic mismatch.
fn init_module_buffer(mut buffer: Vec<u8>, params: &CStr) -> Result<()> {
    let required_vermagic = probe_running_vermagic();
    match align_vermagic_for_load(&mut buffer, required_vermagic.as_deref()) {
        Ok(true) => log::info!("Pre-adjusted module vermagic before init_module"),
        Ok(false) => {}
        Err(error) => log::warn!("Cannot pre-adjust module vermagic: {error:#}"),
    }

    let mut kmsg = match open_kmsg_at_end() {
        Ok(file) => Some(file),
        Err(error) => {
            log::warn!("Cannot prepare kmsg fallback: {error:#}");
            None
        }
    };

    match raw_init_module(&buffer, params) {
        Ok(()) => Ok(()),
        Err(first_error) => {
            let logs = match kmsg.as_mut() {
                Some(file) => read_new_kmsg(file).unwrap_or_default(),
                None => String::new(),
            };

            let Some(required_vermagic) = extract_required_vermagic(&logs) else {
                log::error!("Kernel module loading log:\n{}", logs);
                return Err(first_error).context("init_module failed without vermagic mismatch");
            };

            log::warn!(
                "Kernel requires vermagic {:?}; replacing and retrying",
                required_vermagic
            );

            replace_module_vermagic(&mut buffer, &required_vermagic)
                .context("Cannot replace module vermagic")?;

            raw_init_module(&buffer, params)
                .context("init_module failed after replacing vermagic")?;
            Ok(())
        }
    }
}

fn has_kernelsu_legacy() -> bool {
    use syscalls::{Sysno, syscall};
    let mut version = 0;
    const CMD_GET_VERSION: i32 = 2;
    unsafe {
        let _ = syscall!(
            Sysno::prctl,
            0xDEADBEEF,
            CMD_GET_VERSION,
            std::ptr::addr_of_mut!(version)
        );
    }

    log::info!("KernelSU version: {}", version);

    version != 0
}

fn has_kernelsu_v2() -> bool {
    use syscalls::{Sysno, syscall};
    const KSU_INSTALL_MAGIC1: u32 = 0xDEADBEEF;
    const KSU_INSTALL_MAGIC2: u32 = 0xCAFEBABE;
    const KSU_IOCTL_GET_INFO: u32 = 0x80104b02; // _IOR('K', 2, struct ksu_get_info_cmd)
    const KSU_IOCTL_GET_INFO_LEGACY: u32 = 0x80004b02; // _IOC(_IOC_READ, 'K', 2, 0)

    #[repr(C)]
    #[derive(Default)]
    struct GetInfoCmd {
        version: u32,
        flags: u32,
        features: u32,
        uapi_version: u32,
    }

    #[repr(C)]
    #[derive(Default)]
    struct GetInfoLegacyCmd {
        version: u32,
        flags: u32,
        features: u32,
    }

    // Try new method: get driver fd using reboot syscall with magic numbers
    let mut fd: i32 = -1;
    unsafe {
        let _ = syscall!(
            Sysno::reboot,
            KSU_INSTALL_MAGIC1,
            KSU_INSTALL_MAGIC2,
            0,
            std::ptr::addr_of_mut!(fd)
        );
    }

    let version = if fd >= 0 {
        // New method: try to get version info via ioctl
        let mut cmd = GetInfoCmd::default();
        let version = unsafe {
            let ret = syscall!(Sysno::ioctl, fd, KSU_IOCTL_GET_INFO, &mut cmd as *mut _);

            match ret {
                Ok(_) => cmd.version,
                Err(_) => {
                    let mut cmd = GetInfoLegacyCmd::default();
                    match syscall!(
                        Sysno::ioctl,
                        fd,
                        KSU_IOCTL_GET_INFO_LEGACY,
                        &mut cmd as *mut _
                    ) {
                        Ok(_) => cmd.version,
                        Err(_) => 0,
                    }
                }
            }
        };

        unsafe {
            let _ = syscall!(Sysno::close, fd);
        }

        version
    } else {
        0
    };

    log::info!("KernelSU version: {}", version);

    version != 0
}

pub fn has_kernelsu() -> bool {
    has_kernelsu_v2() || has_kernelsu_legacy()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write_u64_at(data: &mut [u8], offset: usize, value: u64) {
        data[offset..offset + 8].copy_from_slice(&value.to_le_bytes());
    }

    fn align(value: usize, alignment: usize) -> usize {
        (value + alignment - 1) & !(alignment - 1)
    }

    /// Minimal little-endian ELF64 with `.modinfo`, `.text`, `__versions`
    /// (64-byte modversion entries) and `.shstrtab`.
    fn build_module(vermagic: &str, versions: &[(&str, u64)]) -> Vec<u8> {
        let shstrtab = b"\0.modinfo\0.text\0__versions\0.shstrtab\0";
        let modinfo = format!("license=GPL\0vermagic={vermagic}\0");
        let text = b"\x11\x22\x33\x44";
        let mut version_blob = Vec::new();
        for (name, crc) in versions {
            let mut entry = [0u8; 64];
            entry[..8].copy_from_slice(&crc.to_le_bytes());
            entry[8..8 + name.len()].copy_from_slice(name.as_bytes());
            version_blob.extend_from_slice(&entry);
        }
        let text_offset = 64;
        let modinfo_offset = align(text_offset + text.len(), 8);
        let versions_offset = align(modinfo_offset + modinfo.len(), 8);
        let shstr_offset = align(versions_offset + version_blob.len(), 8);
        let shoff = align(shstr_offset + shstrtab.len(), 8);
        let section_count = 5;
        let mut data = vec![0u8; shoff + 64 * section_count];
        data[..4].copy_from_slice(b"\x7fELF");
        data[4] = 2;
        data[5] = 1;
        data[6] = 1;
        write_u64_at(&mut data, 40, shoff as u64);
        data[0x3a..0x3c].copy_from_slice(&64u16.to_le_bytes());
        data[0x3c..0x3e].copy_from_slice(&(section_count as u16).to_le_bytes());
        data[0x3e..0x40].copy_from_slice(&4u16.to_le_bytes());

        data[text_offset..text_offset + text.len()].copy_from_slice(text);
        data[modinfo_offset..modinfo_offset + modinfo.len()].copy_from_slice(modinfo.as_bytes());
        data[versions_offset..versions_offset + version_blob.len()].copy_from_slice(&version_blob);
        data[shstr_offset..shstr_offset + shstrtab.len()].copy_from_slice(shstrtab);

        let names: [(u32, u32, usize, usize, u64); 5] = [
            (0, 0, 0, 0, 0),
            (1, 1, modinfo_offset, modinfo.len(), 0),
            (10, 1, text_offset, text.len(), 0),
            (16, 1, versions_offset, version_blob.len(), 64),
            (28, 3, shstr_offset, shstrtab.len(), 0),
        ];
        for (i, (name, ty, off, size, entsize)) in names.into_iter().enumerate() {
            let h = shoff + i * 64;
            data[h..h + 4].copy_from_slice(&name.to_le_bytes());
            data[h + 4..h + 8].copy_from_slice(&ty.to_le_bytes());
            write_u64_at(&mut data, h + 24, off as u64);
            write_u64_at(&mut data, h + 32, size as u64);
            write_u64_at(&mut data, h + 48, 8);
            write_u64_at(&mut data, h + 56, entsize);
        }
        data
    }

    #[test]
    fn preadjusts_vermagic_and_preserves_section_layout() {
        let mut module = build_module(
            "6.1.10-android14-11 SMP preempt mod_unload modversions aarch64",
            &[("module_layout", 0x1111)],
        );
        assert!(!align_vermagic_for_load(&mut module, None).unwrap());
        assert!(
            !align_vermagic_for_load(
                &mut module,
                Some("6.1.10-android14-11 SMP preempt mod_unload modversions aarch64")
            )
            .unwrap()
        );
        assert!(
            align_vermagic_for_load(
                &mut module,
                Some("6.1.99-android14-11 SMP preempt mod_unload modversions aarch64")
            )
            .unwrap()
        );
        assert_eq!(
            vermagic_elf::read_module_vermagic(&module)
                .unwrap()
                .as_deref(),
            Some("6.1.99-android14-11 SMP preempt mod_unload modversions aarch64")
        );
        assert_eq!(&module[64..68], b"\x11\x22\x33\x44");
    }

    #[test]
    fn probes_running_vermagic_from_module_directory() {
        let dir = std::env::temp_dir().join(format!("ksuinit-probe-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let module = build_module(
            "6.1.10-android14-11 SMP preempt mod_unload modversions aarch64",
            &[],
        );
        fs::write(dir.join("dummy.ko"), module).unwrap();
        assert_eq!(
            probe_vermagic_in_dirs(&[dir.clone()], Some("6.1.10-android14-11")).as_deref(),
            Some("6.1.10-android14-11 SMP preempt mod_unload modversions aarch64")
        );
        assert_eq!(probe_vermagic_in_dirs(&[dir.clone()], Some("6.6.0")), None);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn patches_versions_crcs_in_place() {
        let mut module = build_module(
            "6.1.10-android14-11 SMP preempt mod_unload modversions aarch64",
            &[("module_layout", 0x1234), ("printk", 0x5678)],
        );
        let original_len = module.len();
        let section = vermagic_elf::find_module_section(&module, "__versions")
            .unwrap()
            .unwrap();
        let mut crcs = HashMap::new();
        crcs.insert("module_layout".to_owned(), 0xdead_beef);
        assert_eq!(apply_version_crcs(&mut module, &crcs).unwrap(), 1);
        assert_eq!(module.len(), original_len);
        let patched = vermagic_elf::find_module_section(&module, "__versions")
            .unwrap()
            .unwrap();
        assert_eq!(patched.offset, section.offset);
        assert_eq!(
            u64::from_le_bytes(
                module[patched.offset..patched.offset + 8]
                    .try_into()
                    .unwrap()
            ),
            0xdead_beef
        );
        assert_eq!(
            &module[patched.offset + 8..patched.offset + 22],
            b"module_layout\0"
        );
        // The second entry keeps its original CRC.
        assert_eq!(
            u64::from_le_bytes(
                module[patched.offset + 64..patched.offset + 72]
                    .try_into()
                    .unwrap()
            ),
            0x5678
        );
    }
}
