use anyhow::{Context, Result, bail};
use goblin::elf::{Elf, section_header, sym::Sym};
use scroll::{Pwrite, ctx::SizeWith};
use std::collections::{HashMap, HashSet};
use std::ffi::CStr;
use std::fs::{self, File, OpenOptions};
use std::io::{BufRead, BufReader, ErrorKind, Read, Seek, SeekFrom};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};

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

const ELF_MAGIC: &[u8; 4] = b"\x7fELF";
const ELFCLASS64: u8 = 2;
const ELFDATA2LSB: u8 = 1;
const ELFDATA2MSB: u8 = 2;
const SHT_NOBITS: u32 = 8;

struct Elf64View<'a> {
    data: &'a [u8],
    little_endian: bool,
    section_table_offset: usize,
    section_entry_size: usize,
    section_count: usize,
}

#[derive(Clone, Copy)]
struct ModinfoLocation {
    offset: usize,
    size: usize,
    section_header_offset: usize,
    alignment: usize,
    entry_size: usize,
}

/// Location and metadata of a named ELF64 section inside a kernel module.
#[derive(Clone, Copy, Debug)]
pub(crate) struct ModuleSection {
    pub offset: usize,
    pub size: usize,
    pub entry_size: usize,
    pub little_endian: bool,
}

/// Finds a named section in an ELF64 module.
pub(crate) fn find_module_section(buffer: &[u8], name: &str) -> Result<Option<ModuleSection>> {
    let elf = Elf64View::parse(buffer)?;
    Ok(elf.find_section(name)?.map(|(_, location)| ModuleSection {
        offset: location.offset,
        size: location.size,
        entry_size: location.entry_size,
        little_endian: elf.little_endian,
    }))
}

fn read_u16(data: &[u8], offset: usize, little_endian: bool) -> Result<u16> {
    let bytes: [u8; 2] = data
        .get(offset..offset.checked_add(2).context("ELF offset overflow")?)
        .context("ELF read outside buffer")?
        .try_into()?;
    Ok(if little_endian {
        u16::from_le_bytes(bytes)
    } else {
        u16::from_be_bytes(bytes)
    })
}

fn read_u32(data: &[u8], offset: usize, little_endian: bool) -> Result<u32> {
    let bytes: [u8; 4] = data
        .get(offset..offset.checked_add(4).context("ELF offset overflow")?)
        .context("ELF read outside buffer")?
        .try_into()?;
    Ok(if little_endian {
        u32::from_le_bytes(bytes)
    } else {
        u32::from_be_bytes(bytes)
    })
}

fn read_u64(data: &[u8], offset: usize, little_endian: bool) -> Result<u64> {
    let bytes: [u8; 8] = data
        .get(offset..offset.checked_add(8).context("ELF offset overflow")?)
        .context("ELF read outside buffer")?
        .try_into()?;
    Ok(if little_endian {
        u64::from_le_bytes(bytes)
    } else {
        u64::from_be_bytes(bytes)
    })
}

fn write_u64(data: &mut [u8], offset: usize, value: u64, little_endian: bool) -> Result<()> {
    let end = offset.checked_add(8).context("ELF write overflow")?;
    let destination = data
        .get_mut(offset..end)
        .context("ELF write outside module buffer")?;
    destination.copy_from_slice(&if little_endian {
        value.to_le_bytes()
    } else {
        value.to_be_bytes()
    });
    Ok(())
}

fn align_up(value: usize, alignment: usize) -> Result<usize> {
    let alignment = alignment.max(1);
    if !alignment.is_power_of_two() {
        bail!("Invalid ELF alignment: {alignment}");
    }
    value
        .checked_add(alignment - 1)
        .map(|value| value & !(alignment - 1))
        .context("ELF alignment overflow")
}

fn read_c_string(data: &[u8], offset: usize) -> Option<&str> {
    let tail = data.get(offset..)?;
    let end = tail.iter().position(|byte| *byte == 0)?;
    std::str::from_utf8(&tail[..end]).ok()
}

impl<'a> Elf64View<'a> {
    fn parse(data: &'a [u8]) -> Result<Self> {
        if data.len() < 64 || &data[..4] != ELF_MAGIC {
            bail!("Module is not an ELF file");
        }
        if data[4] != ELFCLASS64 {
            bail!("Only ELF64 modules are supported");
        }
        let little_endian = match data[5] {
            ELFDATA2LSB => true,
            ELFDATA2MSB => false,
            _ => bail!("Unsupported ELF endianness"),
        };
        let section_table_offset = usize::try_from(read_u64(data, 40, little_endian)?)
            .context("Section table offset overflow")?;
        let section_entry_size = usize::from(read_u16(data, 58, little_endian)?);
        let section_count = usize::from(read_u16(data, 60, little_endian)?);
        if section_entry_size < 64 || section_count == 0 {
            bail!("Malformed or empty ELF section table");
        }
        let table_end = section_table_offset
            .checked_add(
                section_entry_size
                    .checked_mul(section_count)
                    .context("Section table size overflow")?,
            )
            .context("Section table offset overflow")?;
        if table_end > data.len() {
            bail!("ELF section table is outside the module buffer");
        }
        Ok(Self {
            data,
            little_endian,
            section_table_offset,
            section_entry_size,
            section_count,
        })
    }

    fn section(&self, index: usize) -> (usize, usize) {
        let header_offset = self.section_table_offset + index * self.section_entry_size;
        let name_offset =
            read_u64(self.data, header_offset, self.little_endian).unwrap_or(0) as u32;
        let name_offset = usize::try_from(name_offset).unwrap_or(0);
        (header_offset, name_offset)
    }

    fn section_name<'b>(&self, name_table: &'b [u8], index: usize) -> Option<&'b str> {
        let (header_offset, _) = self.section(index);
        let name_offset = read_u32(self.data, header_offset, self.little_endian).ok()? as usize;
        read_c_string(name_table, name_offset)
    }

    fn find_section(&self, section_name: &str) -> Result<Option<(usize, ModinfoLocation)>> {
        let shstr_index = usize::from(read_u16(self.data, 62, self.little_endian)?);
        if shstr_index >= self.section_count {
            bail!("Invalid ELF section-name table index");
        }
        let (shstr_header, _) = self.section(shstr_index);
        let name_table_offset =
            usize::try_from(read_u64(self.data, shstr_header + 24, self.little_endian)?)?;
        let name_table_size =
            usize::try_from(read_u64(self.data, shstr_header + 32, self.little_endian)?)?;
        let name_table_end = name_table_offset
            .checked_add(name_table_size)
            .context("Section-name table overflow")?;
        let name_table = self
            .data
            .get(name_table_offset..name_table_end)
            .context("Section-name table is outside the module")?;

        for index in 0..self.section_count {
            if self.section_name(name_table, index) != Some(section_name) {
                continue;
            }
            let (header_offset, _) = self.section(index);
            let section_type = read_u32(self.data, header_offset + 4, self.little_endian)?;
            if section_type == SHT_NOBITS {
                bail!("Section {section_name} has no file contents");
            }
            let offset =
                usize::try_from(read_u64(self.data, header_offset + 24, self.little_endian)?)
                    .context("ELF section offset overflow")?;
            let size =
                usize::try_from(read_u64(self.data, header_offset + 32, self.little_endian)?)
                    .context("ELF section size overflow")?;
            let end = offset
                .checked_add(size)
                .context("ELF section range overflow")?;
            if end > self.data.len() {
                bail!("Section {section_name} is outside the module buffer");
            }
            let alignment =
                usize::try_from(read_u64(self.data, header_offset + 48, self.little_endian)?)
                    .unwrap_or(1)
                    .max(1);
            let entry_size =
                usize::try_from(read_u64(self.data, header_offset + 56, self.little_endian)?)
                    .unwrap_or(0);
            return Ok(Some((
                index,
                ModinfoLocation {
                    offset,
                    size,
                    section_header_offset: header_offset,
                    alignment,
                    entry_size,
                },
            )));
        }
        Ok(None)
    }
}

fn read_entry<'a>(old_modinfo: &'a [u8], prefix: &[u8]) -> Option<&'a [u8]> {
    for entry in old_modinfo.split(|byte| *byte == 0) {
        if let Some(value) = entry.strip_prefix(prefix) {
            return Some(value);
        }
    }
    None
}

/// Reads the module's `vermagic=` entry from `.modinfo`.
pub fn read_module_vermagic(buffer: &[u8]) -> Result<Option<String>> {
    let elf = Elf64View::parse(buffer)?;
    let Some((_, location)) = elf.find_section(".modinfo")? else {
        return Ok(None);
    };
    let old_modinfo = &buffer[location.offset..location.offset + location.size];
    let Some(value) = read_entry(old_modinfo, b"vermagic=") else {
        return Ok(None);
    };
    String::from_utf8(value.to_vec())
        .map(Some)
        .context("Module vermagic is not UTF-8")
}

/// Rewrites `vermagic=` to `required_vermagic` by appending a relocated
/// `.modinfo` section at the end of the file and updating its section header.
pub fn replace_module_vermagic(buffer: &mut Vec<u8>, required_vermagic: &str) -> Result<()> {
    let location = {
        let elf = Elf64View::parse(buffer)?;
        let Some((_, location)) = elf.find_section(".modinfo")? else {
            bail!("Module has no .modinfo section");
        };
        let little_endian = elf.little_endian;
        (
            location,
            little_endian,
            usize::try_from(read_u64(buffer, 40, little_endian)?)?,
        )
    };

    let (location, little_endian, _) = location;
    let old_modinfo = &buffer[location.offset..location.offset + location.size];
    let replacement = format!("vermagic={required_vermagic}");
    let mut new_modinfo = Vec::with_capacity(old_modinfo.len().max(replacement.len() + 1));
    let mut replaced = false;

    for entry in old_modinfo.split(|byte| *byte == 0) {
        if entry.is_empty() {
            continue;
        }
        if entry.starts_with(b"vermagic=") {
            if !replaced {
                new_modinfo.extend_from_slice(replacement.as_bytes());
                new_modinfo.push(0);
                replaced = true;
            }
        } else {
            new_modinfo.extend_from_slice(entry);
            new_modinfo.push(0);
        }
    }
    if !replaced {
        new_modinfo.extend_from_slice(replacement.as_bytes());
        new_modinfo.push(0);
    }

    let new_offset = align_up(buffer.len(), location.alignment)?;
    buffer.resize(new_offset, 0);
    buffer.extend_from_slice(&new_modinfo);

    // Elf64_Shdr: sh_offset at +0x18, sh_size at +0x20.
    write_u64(
        buffer,
        location.section_header_offset + 0x18,
        new_offset as u64,
        little_endian,
    )?;
    write_u64(
        buffer,
        location.section_header_offset + 0x20,
        new_modinfo.len() as u64,
        little_endian,
    )?;
    log::info!(
        "Replaced module vermagic with kernel-required value: {:?}",
        required_vermagic
    );
    Ok(())
}

/// Aligns a module's vermagic release with `kernel_release`, keeping any
/// existing vermagic suffix (e.g. `SMP preempt mod_unload modversions aarch64`).
/// Returns `true` when the module was rewritten.
pub fn replace_module_vermagic_release(buffer: &mut Vec<u8>, kernel_release: &str) -> Result<bool> {
    let Some(current) = read_module_vermagic(buffer)? else {
        bail!("Module .modinfo has no vermagic entry");
    };
    let release_end = current
        .find(|character: char| character.is_ascii_whitespace())
        .unwrap_or(current.len());
    if &current[..release_end] == kernel_release {
        return Ok(false);
    }
    let suffix = &current[release_end..];
    let required = format!("{kernel_release}{suffix}");
    replace_module_vermagic(buffer, &required)?;
    Ok(true)
}

/// Returns the current `__versions` section size, if the section exists.
#[cfg(test)]
pub(crate) fn module_versions_size(buffer: &[u8]) -> Result<Option<usize>> {
    let elf = Elf64View::parse(buffer)?;
    Ok(elf
        .find_section("__versions")?
        .map(|(_, location)| location.size))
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
            let Ok(Some(vermagic)) = read_module_vermagic(&data) else {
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

fn module_search_dirs(release: Option<&str>) -> Vec<PathBuf> {
    let mut dirs = vec![
        PathBuf::from("/vendor/lib/modules"),
        PathBuf::from("/vendor_dlkm/lib/modules"),
        PathBuf::from("/odm/lib/modules"),
        PathBuf::from("/system/lib/modules"),
        PathBuf::from("/lib/modules"),
    ];
    if let Some(release) = release {
        dirs.insert(0, Path::new("/lib/modules").join(release));
    }
    dirs
}

fn probe_running_vermagic() -> Option<String> {
    let release = read_running_release();
    let dirs = module_search_dirs(release.as_deref());
    probe_vermagic_in_dirs(&dirs, release.as_deref())
}

/// Rewrites the module vermagic before the first init_module when the running
/// kernel's vermagic is known, avoiding a failed load and dmesg warning.
fn align_vermagic_for_load(buffer: &mut Vec<u8>, required_vermagic: Option<&str>) -> Result<bool> {
    let Some(required_vermagic) = required_vermagic else {
        return Ok(false);
    };
    let Some(current) = read_module_vermagic(buffer)? else {
        return Ok(false);
    };
    if current == required_vermagic {
        return Ok(false);
    }
    replace_module_vermagic(buffer, required_vermagic)?;
    Ok(true)
}

fn module_versions_entries(buffer: &[u8]) -> Result<Vec<(usize, String)>> {
    let Some(section) = find_module_section(buffer, "__versions")? else {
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
    let Some(section) = find_module_section(buffer, "__versions")? else {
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

fn module_versions_map(buffer: &[u8]) -> Result<HashMap<String, u64>> {
    let Some(section) = find_module_section(buffer, "__versions")? else {
        return Ok(HashMap::new());
    };
    if section.size == 0 {
        return Ok(HashMap::new());
    }
    let mut map = HashMap::new();
    for (entry_offset, name) in module_versions_entries(buffer)? {
        let raw = buffer
            .get(entry_offset..entry_offset + 8)
            .context("__versions CRC outside module buffer")?;
        let bytes: [u8; 8] = raw.try_into()?;
        let crc = if section.little_endian {
            u64::from_le_bytes(bytes)
        } else {
            u64::from_be_bytes(bytes)
        };
        map.insert(name, crc);
    }
    Ok(map)
}

fn collect_module_crcs_in_dirs(
    dirs: &[PathBuf],
    running_release: Option<&str>,
    wanted: &mut HashSet<String>,
    found: &mut HashMap<String, u64>,
) -> Result<()> {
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
            if wanted.is_empty() {
                return Ok(());
            }
            let Ok(data) = fs::read(&candidate) else {
                continue;
            };
            if let Some(release) = running_release {
                let Ok(Some(vermagic)) = read_module_vermagic(&data) else {
                    continue;
                };
                if vermagic.split_whitespace().next().unwrap_or("") != release {
                    continue;
                }
            }
            let Ok(versions) = module_versions_map(&data) else {
                continue;
            };
            for name in wanted.iter() {
                if let Some(&crc) = versions.get(name) {
                    found.insert(name.clone(), crc);
                }
            }
            wanted.retain(|name| !found.contains_key(name));
        }
    }
    Ok(())
}

fn record_kallsyms_crc_symbol(
    symbol: &str,
    addr: u64,
    wanted: &mut HashSet<String>,
    found: &mut HashMap<String, u64>,
) -> bool {
    if let Some(name) = symbol.strip_prefix("__crc_")
        && wanted.remove(name)
    {
        found.insert(name.to_owned(), addr);
    }
    !wanted.is_empty()
}

fn resolve_kernel_crcs(names: &[String]) -> Result<HashMap<String, u64>> {
    let mut wanted = names.iter().cloned().collect::<HashSet<_>>();
    let mut found = HashMap::new();
    if wanted.is_empty() {
        return Ok(found);
    }
    if let Err(error) = for_each_kernel_symbols(|(symbol, addr)| {
        Ok(record_kallsyms_crc_symbol(
            symbol,
            *addr,
            &mut wanted,
            &mut found,
        ))
    }) {
        log::warn!("Cannot read /proc/kallsyms for __crc_* symbols: {error:#}");
    }
    if !wanted.is_empty() {
        let mut remaining = wanted;
        let release = read_running_release();
        let dirs = module_search_dirs(release.as_deref());
        if let Err(error) =
            collect_module_crcs_in_dirs(&dirs, release.as_deref(), &mut remaining, &mut found)
        {
            log::warn!("Cannot extract __versions CRCs from system modules: {error:#}");
        }
    }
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
            read_module_vermagic(&module).unwrap().as_deref(),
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
    fn kallsyms_crc_hit_path_matches_prefixed_symbols() {
        let mut wanted: HashSet<String> = ["module_layout", "printk", "missing"]
            .into_iter()
            .map(str::to_owned)
            .collect();
        let mut found = HashMap::new();
        assert!(record_kallsyms_crc_symbol(
            "__crc_module_layout",
            0xdead_beef,
            &mut wanted,
            &mut found
        ));
        assert!(record_kallsyms_crc_symbol(
            "not_a_crc",
            1,
            &mut wanted,
            &mut found
        ));
        assert!(record_kallsyms_crc_symbol(
            "__crc_printk",
            0x1234,
            &mut wanted,
            &mut found
        ));
        assert!(record_kallsyms_crc_symbol(
            "__crc_extra",
            9,
            &mut wanted,
            &mut found
        ));
        assert_eq!(found.get("module_layout"), Some(&0xdead_beef));
        assert_eq!(found.get("printk"), Some(&0x1234));
        assert_eq!(wanted.len(), 1);
        assert!(wanted.contains("missing"));
        assert!(!record_kallsyms_crc_symbol(
            "__crc_missing",
            0x77,
            &mut wanted,
            &mut found
        ));
        assert_eq!(found.get("missing"), Some(&0x77));
        assert!(wanted.is_empty());
    }

    #[test]
    fn resolves_crcs_from_matching_system_module() {
        let dir = std::env::temp_dir().join(format!(
            "ksuinit-crc-scan-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let module = build_module(
            "6.1.10-android14-11 SMP preempt mod_unload modversions aarch64",
            &[("module_layout", 0xdead_beef), ("printk", 0x1234)],
        );
        fs::write(dir.join("vendor.ko"), module).unwrap();

        let mut wanted = HashSet::from([
            "module_layout".to_owned(),
            "printk".to_owned(),
            "missing".to_owned(),
        ]);
        let mut found = HashMap::new();
        collect_module_crcs_in_dirs(
            &[dir.clone()],
            Some("6.1.10-android14-11"),
            &mut wanted,
            &mut found,
        )
        .unwrap();
        assert_eq!(found.get("module_layout"), Some(&0xdead_beef));
        assert_eq!(found.get("printk"), Some(&0x1234));
        assert!(wanted.contains("missing"));

        let mut mismatched = HashSet::from(["module_layout".to_owned()]);
        let mut found_mismatch = HashMap::new();
        collect_module_crcs_in_dirs(
            &[dir.clone()],
            Some("6.6.0-android15"),
            &mut mismatched,
            &mut found_mismatch,
        )
        .unwrap();
        assert!(found_mismatch.is_empty());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn patches_versions_crcs_in_place() {
        let mut module = build_module(
            "6.1.10-android14-11 SMP preempt mod_unload modversions aarch64",
            &[("module_layout", 0x1234), ("printk", 0x5678)],
        );
        let original_len = module.len();
        let section = find_module_section(&module, "__versions").unwrap().unwrap();
        let mut crcs = HashMap::new();
        crcs.insert("module_layout".to_owned(), 0xdead_beef);
        assert_eq!(apply_version_crcs(&mut module, &crcs).unwrap(), 1);
        assert_eq!(module.len(), original_len);
        let patched = find_module_section(&module, "__versions").unwrap().unwrap();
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

#[cfg(test)]
mod vermagic_elf_tests {
    use super::*;

    /// Builds a minimal ELF64 with a `.modinfo` section and one synonym
    /// section so relocation checks can verify unrelated offsets survive.
    fn build_test_module(vermagic: Option<&str>, extra_section_name: Option<&str>) -> Vec<u8> {
        let shstrtab = b"\0.modinfo\0.text\0__versions\0.shstrtab\0";
        let modinfo = match vermagic {
            Some(value) => format!("license=GPL\0vermagic={value}\0author=test\0"),
            None => "license=GPL\0".to_owned(),
        };
        let text = b"\x00\x01\x02\x03";
        let versions = b"version-bytes\0";

        let text_offset = 64usize;
        let modinfo_offset = align_up(text_offset + text.len(), 8).unwrap();
        let versions_offset = align_up(modinfo_offset + modinfo.len(), 8).unwrap();
        let shstr_offset = align_up(versions_offset + versions.len(), 8).unwrap();
        let shoff = align_up(shstr_offset + shstrtab.len(), 8).unwrap();
        let mut data = vec![0u8; shoff + 64 * 5];

        data[..4].copy_from_slice(ELF_MAGIC);
        data[4] = ELFCLASS64;
        data[5] = ELFDATA2LSB;
        data[6] = 1;
        write_u64(&mut data, 40, shoff as u64, true).unwrap();
        data[0x3a..0x3c].copy_from_slice(&64u16.to_le_bytes());
        data[0x3c..0x3e].copy_from_slice(&5u16.to_le_bytes());
        data[0x3e..0x40].copy_from_slice(&4u16.to_le_bytes()); // shstrndx

        data[text_offset..text_offset + text.len()].copy_from_slice(text);
        data[modinfo_offset..modinfo_offset + modinfo.len()].copy_from_slice(modinfo.as_bytes());
        data[versions_offset..versions_offset + versions.len()].copy_from_slice(versions);
        data[shstr_offset..shstr_offset + shstrtab.len()].copy_from_slice(shstrtab);

        let mut write_section =
            |index: usize, name: u32, section_type: u32, offset: usize, size: usize, align: u64| {
                let header = shoff + index * 64;
                data[header..header + 4].copy_from_slice(&name.to_le_bytes());
                data[header + 4..header + 8].copy_from_slice(&section_type.to_le_bytes());
                data[header + 24..header + 32].copy_from_slice(&(offset as u64).to_le_bytes());
                data[header + 32..header + 40].copy_from_slice(&(size as u64).to_le_bytes());
                data[header + 48..header + 56].copy_from_slice(&align.to_le_bytes());
            };
        write_section(0, 0, 0, 0, 0, 0);
        write_section(1, 1, 1, modinfo_offset, modinfo.len(), 8);
        write_section(2, 10, 1, text_offset, text.len(), 4);
        if let Some(name) = extra_section_name {
            let name_offset = shstrtab
                .windows(name.len() + 1)
                .position(|window| window == format!("{name}\0").as_bytes())
                .unwrap() as u32;
            write_section(3, name_offset, 1, versions_offset, versions.len(), 8);
        }
        write_section(4, 28, 3, shstr_offset, shstrtab.len(), 1);
        data
    }

    #[test]
    fn reads_and_rewrites_vermagic_preserving_suffix() {
        let mut module = build_test_module(
            Some("6.1.10-android14-11 SMP preempt mod_unload modversions aarch64"),
            Some("__versions"),
        );
        assert_eq!(
            read_module_vermagic(&module).unwrap().as_deref(),
            Some("6.1.10-android14-11 SMP preempt mod_unload modversions aarch64")
        );
        let old_len = module.len();

        assert!(replace_module_vermagic_release(&mut module, "6.1.99-android14-11").unwrap());
        assert!(module.len() > old_len);
        assert_eq!(
            read_module_vermagic(&module).unwrap().as_deref(),
            Some("6.1.99-android14-11 SMP preempt mod_unload modversions aarch64")
        );
        assert!(!replace_module_vermagic_release(&mut module, "6.1.99-android14-11").unwrap());
        assert_eq!(module_versions_size(&module).unwrap(), Some(14));
        // The unrelated .text section must keep its original offset.
        assert_eq!(&module[64..68], b"\x00\x01\x02\x03");
    }

    #[test]
    fn rejects_missing_modinfo() {
        let mut module = build_test_module(None, None);
        assert!(read_module_vermagic(&module).unwrap().is_none());
        assert!(replace_module_vermagic_release(&mut module, "6.1.0").is_err());
    }
}
