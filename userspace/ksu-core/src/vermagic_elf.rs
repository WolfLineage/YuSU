// SPDX-License-Identifier: GPL-2.0-only

//! Minimal ELF64 `.modinfo` helpers shared by `ksuinit` and `ksud`.
//!
//! Relocating `.modinfo` to the tail of the file keeps every other section
//! offset untouched, which matters for kernel modules that are already signed
//! or parsed by other tools.

#![allow(dead_code)]

use anyhow::{Context, Result, bail};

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
pub struct ModuleSection {
    pub offset: usize,
    pub size: usize,
    pub entry_size: usize,
    pub little_endian: bool,
}

/// Finds a named section in an ELF64 module.
pub fn find_module_section(buffer: &[u8], name: &str) -> Result<Option<ModuleSection>> {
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
pub fn module_versions_size(buffer: &[u8]) -> Result<Option<usize>> {
    let elf = Elf64View::parse(buffer)?;
    Ok(elf
        .find_section("__versions")?
        .map(|(_, location)| location.size))
}

#[cfg(test)]
mod tests {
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
