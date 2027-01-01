// SPDX-License-Identifier: GPL-2.0-only

//! Flattened device tree parsing and 2 MiB-aligned sidecar reservation planning.

#![allow(dead_code)]

use std::io::Read;

use anyhow::{Context, Result, bail, ensure};
use flate2::read::GzDecoder;

const FDT_MAGIC: u32 = 0xd00d_feed;
const FDT_HEADER_SIZE: usize = 40;
const FDT_BEGIN_NODE: u32 = 1;
const FDT_END_NODE: u32 = 2;
const FDT_PROP: u32 = 3;
const FDT_NOP: u32 = 4;
const FDT_END: u32 = 9;
const FDT_MAX_DEPTH: usize = 64;
const FDT_MAX_NODES: usize = 16384;

pub const SIDECAR_RESERVED_ALIGN: u64 = 2 * 1024 * 1024;
pub const SIDECAR_RESERVED_MIN: u64 = 4 * 1024 * 1024;
pub const SIDECAR_RESERVED_MAX: u64 = 6 * 1024 * 1024;
pub const SIDECAR_DTB_OFFSET: u64 = 2 * 1024 * 1024;
pub const SIDECAR_MIN_PHYS_BASE: u64 = 0x4000_0000;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FdtProperty {
    pub name: String,
    pub value: Vec<u8>,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FdtNode {
    pub name: String,
    pub properties: Vec<FdtProperty>,
    pub children: Vec<Self>,
}

impl FdtNode {
    pub fn property(&self, name: &str) -> Option<&[u8]> {
        self.properties
            .iter()
            .find(|property| property.name == name)
            .map(|property| property.value.as_slice())
    }

    pub fn property_u32(&self, name: &str) -> Option<u32> {
        let value = self.property(name)?;
        (value.len() >= 4).then(|| u32::from_be_bytes([value[0], value[1], value[2], value[3]]))
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Fdt {
    pub reserved: Vec<(u64, u64)>,
    pub root: FdtNode,
}

fn read_be_u32(data: &[u8], offset: usize) -> Option<u32> {
    let bytes = data.get(offset..offset.checked_add(4)?)?;
    Some(u32::from_be_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
}

fn read_be_u64(data: &[u8], offset: usize) -> Option<u64> {
    let bytes = data.get(offset..offset.checked_add(8)?)?;
    Some(u64::from_be_bytes(bytes.try_into().ok()?))
}

fn align_up(value: usize, alignment: usize) -> Option<usize> {
    value
        .checked_add(alignment.checked_sub(1)?)
        .map(|rounded| rounded & !(alignment - 1))
}

fn read_c_string(data: &[u8], offset: usize, limit: usize) -> Option<String> {
    let end = data
        .get(offset..limit)?
        .iter()
        .position(|byte| *byte == 0)?
        + offset;
    Some(String::from_utf8_lossy(data.get(offset..end)?).into_owned())
}

struct StructParser<'a> {
    data: &'a [u8],
    strings: &'a [u8],
    struct_end: usize,
    cursor: usize,
    property_limit: usize,
}

impl StructParser<'_> {
    fn token(&mut self) -> Result<u32> {
        let token = read_be_u32(self.data, self.cursor).context("truncated FDT structure token")?;
        self.cursor += 4;
        Ok(token)
    }

    fn node_name(&mut self) -> Result<String> {
        let name = read_c_string(self.data, self.cursor, self.struct_end)
            .context("unterminated FDT node name")?;
        let length = name.len() + 1;
        self.cursor = align_up(self.cursor + length, 4).context("FDT node name overflow")?;
        ensure!(
            self.cursor <= self.struct_end,
            "FDT node name out of bounds"
        );
        Ok(name)
    }

    fn property(&mut self) -> Result<FdtProperty> {
        ensure!(self.property_limit > 0, "FDT property count limit exceeded");
        self.property_limit -= 1;
        let length =
            read_be_u32(self.data, self.cursor).context("truncated FDT property length")? as usize;
        let name_offset = read_be_u32(self.data, self.cursor + 4)
            .context("truncated FDT property name offset")? as usize;
        self.cursor += 8;
        let value_end = self
            .cursor
            .checked_add(length)
            .context("FDT property length overflow")?;
        ensure!(
            value_end <= self.struct_end,
            "FDT property value out of bounds"
        );
        let value = self.data[self.cursor..value_end].to_vec();
        self.cursor = align_up(value_end, 4).context("FDT property padding overflow")?;
        ensure!(
            self.cursor <= self.struct_end,
            "FDT property padding out of bounds"
        );
        let name = read_c_string(self.strings, name_offset, self.strings.len())
            .context("invalid FDT property name offset")?;
        Ok(FdtProperty { name, value })
    }

    fn parse_node(&mut self, depth: usize, node_counter: &mut usize) -> Result<FdtNode> {
        if depth > FDT_MAX_DEPTH {
            bail!("FDT nesting exceeds {FDT_MAX_DEPTH}");
        }
        if *node_counter == 0 {
            bail!("FDT node count limit exceeded");
        }
        *node_counter -= 1;
        let name = self.node_name()?;
        let mut properties = Vec::new();
        let mut children = Vec::new();
        loop {
            ensure!(self.cursor + 4 <= self.struct_end, "unterminated FDT node");
            let token = read_be_u32(self.data, self.cursor).context("truncated FDT token")?;
            match token {
                FDT_PROP => {
                    self.cursor += 4;
                    properties.push(self.property()?);
                }
                FDT_BEGIN_NODE => {
                    self.cursor += 4;
                    children.push(self.parse_node(depth + 1, node_counter)?);
                }
                FDT_END_NODE => {
                    self.cursor += 4;
                    break;
                }
                FDT_NOP => self.cursor += 4,
                FDT_END => bail!("FDT END token inside node {name}"),
                _ => bail!("unknown FDT token 0x{token:08x}"),
            }
        }
        Ok(FdtNode {
            name,
            properties,
            children,
        })
    }

    fn parse(mut self) -> Result<FdtNode> {
        let mut node_counter = FDT_MAX_NODES;
        self.property_limit = usize::MAX;
        loop {
            ensure!(self.cursor + 4 <= self.struct_end, "missing FDT root node");
            let token = self.token()?;
            match token {
                FDT_BEGIN_NODE => return self.parse_node(0, &mut node_counter),
                FDT_NOP => {}
                _ => bail!("FDT does not start with a root node"),
            }
        }
    }
}

/// Parses an uncompressed or gzip-compressed FDT blob.
pub fn parse_fdt(blob: &[u8]) -> Result<Fdt> {
    ensure!(blob.len() >= FDT_HEADER_SIZE, "FDT blob too small");
    let mut decompressed = Vec::new();
    let data = if blob[0] == 0x1f && blob[1] == 0x8b {
        let mut decoder = GzDecoder::new(blob);
        decoder
            .read_to_end(&mut decompressed)
            .context("failed to gunzip FDT blob")?;
        &decompressed[..]
    } else {
        blob
    };
    ensure!(data.len() >= FDT_HEADER_SIZE, "FDT blob truncated");
    let magic = read_be_u32(data, 0).context("truncated FDT magic")?;
    ensure!(magic == FDT_MAGIC, "invalid FDT magic 0x{magic:08x}");
    let totalsize = read_be_u32(data, 4).context("truncated FDT totalsize")? as usize;
    let off_struct = read_be_u32(data, 8).context("truncated FDT struct offset")? as usize;
    let off_strings = read_be_u32(data, 12).context("truncated FDT strings offset")? as usize;
    let off_rsvmap = read_be_u32(data, 16).context("truncated FDT memreserve offset")? as usize;
    let version = read_be_u32(data, 20).context("truncated FDT version")?;
    ensure!(version >= 16, "unsupported FDT version {version}");
    ensure!(
        totalsize >= FDT_HEADER_SIZE && totalsize <= data.len(),
        "FDT totalsize {totalsize} exceeds input {}",
        data.len()
    );
    let size_strings = read_be_u32(data, 32).context("truncated FDT strings size")? as usize;
    let size_struct = read_be_u32(data, 36).context("truncated FDT struct size")? as usize;
    let strings_start = off_strings;
    let strings_end = strings_start
        .checked_add(size_strings)
        .context("FDT strings overflow")?;
    let struct_start = off_struct;
    let struct_end = struct_start
        .checked_add(size_struct)
        .context("FDT struct overflow")?;
    ensure!(
        strings_end <= totalsize && struct_end <= totalsize,
        "FDT sections exceed totalsize"
    );
    ensure!(
        off_rsvmap >= FDT_HEADER_SIZE && off_rsvmap + 16 <= totalsize,
        "FDT memreserve table out of bounds"
    );
    let mut reserved = Vec::new();
    let mut position = off_rsvmap;
    loop {
        ensure!(
            position + 16 <= totalsize,
            "unterminated FDT memreserve table"
        );
        let address = read_be_u64(data, position).context("truncated memreserve address")?;
        let size = read_be_u64(data, position + 8).context("truncated memreserve size")?;
        position += 16;
        if address == 0 && size == 0 {
            break;
        }
        if size > 0 {
            reserved.push((address, size));
        }
        ensure!(reserved.len() <= 256, "too many FDT memreserve entries");
    }
    let parser = StructParser {
        data,
        strings: &data[strings_start..strings_end],
        struct_end,
        cursor: struct_start,
        property_limit: usize::MAX,
    };
    let root = parser.parse()?;
    Ok(Fdt { reserved, root })
}

fn parse_cells(value: &[u8], address_cells: u32, size_cells: u32) -> Result<Vec<(u64, u64)>> {
    let address_cells = address_cells as usize;
    let size_cells = size_cells as usize;
    ensure!(
        (1..=2).contains(&address_cells) && (1..=2).contains(&size_cells),
        "unsupported cell configuration"
    );
    let entry_size = (address_cells + size_cells) * 4;
    ensure!(entry_size > 0, "invalid cell entry size");
    let mut regions = Vec::new();
    for entry in value.chunks_exact(entry_size) {
        let mut address = 0u64;
        for index in 0..address_cells {
            let word = u32::from_be_bytes(
                entry[index * 4..index * 4 + 4]
                    .try_into()
                    .expect("cell word"),
            );
            let word = u64::from(word);
            address = (address << 32) | word;
        }
        let mut size = 0u64;
        for index in 0..size_cells {
            let offset = (address_cells + index) * 4;
            let word = u64::from(u32::from_be_bytes(
                entry[offset..offset + 4].try_into().expect("cell word"),
            ));
            size = (size << 32) | word;
        }
        if size > 0 {
            regions.push((address, size));
        }
    }
    Ok(regions)
}

/// Returns (address_cells, size_cells) declared by a node, with root defaults.
fn node_cells(node: &FdtNode, defaults: (u32, u32)) -> (u32, u32) {
    (
        node.property_u32("#address-cells").unwrap_or(defaults.0),
        node.property_u32("#size-cells").unwrap_or(defaults.1),
    )
}

impl Fdt {
    fn root_cells(&self) -> (u32, u32) {
        (
            self.root.property_u32("#address-cells").unwrap_or(2),
            self.root.property_u32("#size-cells").unwrap_or(2),
        )
    }

    /// Parses all `/memory` regions declared by the root node.
    pub fn ram_regions(&self) -> Result<Vec<(u64, u64)>> {
        let cells = self.root_cells();
        let mut regions = Vec::new();
        for child in &self.root.children {
            if child.name == "memory" || child.name.starts_with("memory@") {
                let Some(reg) = child.property("reg") else {
                    continue;
                };
                regions.extend(parse_cells(reg, cells.0, cells.1)?);
            }
        }
        ensure!(!regions.is_empty(), "FDT declares no memory regions");
        regions.sort_unstable();
        Ok(regions)
    }

    /// Parses `/reserved-memory` child regions.
    pub fn reserved_memory_regions(&self) -> Result<Vec<(u64, u64)>> {
        let root_cells = self.root_cells();
        let mut regions = Vec::new();
        for child in &self.root.children {
            if child.name != "reserved-memory" {
                continue;
            }
            let cells = node_cells(child, root_cells);
            for region in &child.children {
                let Some(reg) = region.property("reg") else {
                    continue;
                };
                regions.extend(parse_cells(reg, cells.0, cells.1)?);
            }
        }
        Ok(regions)
    }

    /// Finds a direct child property by node name (optional path traversal).
    pub fn find_child(&self, name: &str) -> Option<&FdtNode> {
        self.root
            .children
            .iter()
            .find(|child| child.name == name || child.name.starts_with(&format!("{name}@")))
    }

    /// Total reserved-memory bytes reported by the tree.
    pub fn reserved_memory_bytes(&self) -> Result<u64> {
        let mut total = 0u64;
        for (_, size) in self.reserved_memory_regions()? {
            total = total.saturating_add(size);
        }
        Ok(total)
    }

    /// Root node property lookup helper.
    pub fn root_property(&self, name: &str) -> Option<&[u8]> {
        self.root.property(name)
    }

    /// Parses /chosen linux,initrd-start/end range when present.
    pub fn initrd_range(&self) -> Result<Option<(u64, u64)>> {
        let Some(chosen) = self
            .root
            .children
            .iter()
            .find(|child| child.name == "chosen")
        else {
            return Ok(None);
        };
        let (Some(start), Some(end)) = (
            chosen.property("linux,initrd-start"),
            chosen.property("linux,initrd-end"),
        ) else {
            return Ok(None);
        };
        let parse_number = |value: &[u8]| -> Result<u64> {
            match value.len() {
                8 => Ok(u64::from_be_bytes(value.try_into()?)),
                4 => Ok(u64::from(u32::from_be_bytes(value.try_into()?))),
                _ => bail!("invalid initrd range property length {}", value.len()),
            }
        };
        let start = parse_number(start)?;
        let end = parse_number(end)?;
        ensure!(end > start, "invalid initrd range 0x{start:x}..0x{end:x}");
        Ok(Some((start, end)))
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SidecarLayoutPlan {
    pub reserved_base: u64,
    pub reserved_size: u64,
    pub dtb_addr: u64,
    pub ram_base: u64,
    pub ram_size: u64,
}

fn subtract_range(ranges: &mut Vec<(u64, u64)>, start: u64, end: u64) {
    if end <= start {
        return;
    }
    let mut updated = Vec::with_capacity(ranges.len() + 1);
    for &(range_start, range_end) in ranges.iter() {
        if end <= range_start || start >= range_end {
            updated.push((range_start, range_end));
            continue;
        }
        if start > range_start {
            updated.push((range_start, start));
        }
        if end < range_end {
            updated.push((end, range_end));
        }
    }
    *ranges = updated;
}

fn merge_ranges(mut ranges: Vec<(u64, u64)>) -> Vec<(u64, u64)> {
    ranges.sort_unstable();
    let mut merged: Vec<(u64, u64)> = Vec::new();
    for (start, end) in ranges {
        if end <= start {
            continue;
        }
        if let Some(last) = merged.last_mut()
            && start <= last.1
        {
            last.1 = last.1.max(end);
            continue;
        }
        merged.push((start, end));
    }
    merged
}

fn find_candidate(free: &[(u64, u64)], floor: u64, size: u64) -> Option<(u64, u64)> {
    for &(start, end) in free {
        if end <= floor {
            continue;
        }
        let base_floor = start.max(floor).max(SIDECAR_MIN_PHYS_BASE);
        let Some(round_up) = base_floor.checked_add(SIDECAR_RESERVED_ALIGN - 1) else {
            continue;
        };
        let aligned = round_up & !(SIDECAR_RESERVED_ALIGN - 1);
        let Some(candidate_end) = aligned.checked_add(size) else {
            continue;
        };
        if candidate_end <= end {
            return Some((aligned, aligned - start));
        }
    }
    None
}

/// Plans a 2 MiB-aligned reservation avoiding kernel, DTB, memreserve, and
/// reserved-memory regions.
pub fn plan_layout(
    fdt: &Fdt,
    kernel_base: u64,
    kernel_size: u64,
    dtb_range: Option<(u64, u64)>,
    reserved_size: u64,
) -> Result<SidecarLayoutPlan> {
    ensure!(
        (SIDECAR_RESERVED_MIN..=SIDECAR_RESERVED_MAX).contains(&reserved_size),
        "sidecar reserved size {reserved_size} must be between 4 MiB and 6 MiB"
    );
    ensure!(
        reserved_size.is_multiple_of(SIDECAR_RESERVED_ALIGN),
        "sidecar reserved size must be 2 MiB aligned"
    );
    ensure!(kernel_size > 0, "kernel size must be non-zero");
    let kernel_end = kernel_base
        .checked_add(kernel_size)
        .context("kernel region overflow")?;
    let ram: Vec<(u64, u64)> = fdt
        .ram_regions()?
        .into_iter()
        .filter_map(|(base, size)| base.checked_add(size).map(|end| (base, end)))
        .collect();
    let ram = merge_ranges(ram);
    let mut free = ram.clone();
    for &(address, size) in &fdt.reserved {
        let end = address.checked_add(size).context("memreserve overflow")?;
        subtract_range(&mut free, address, end);
    }
    for (address, size) in fdt.reserved_memory_regions()? {
        let end = address
            .checked_add(size)
            .context("reserved-memory overflow")?;
        subtract_range(&mut free, address, end);
    }
    subtract_range(&mut free, kernel_base, kernel_end);
    if let Some((initrd_start, initrd_end)) = fdt.initrd_range()? {
        subtract_range(&mut free, initrd_start, initrd_end);
    }
    if let Some((dtb_addr, dtb_size)) = dtb_range
        && dtb_size > 0
    {
        let end = dtb_addr
            .checked_add(dtb_size)
            .context("dtb region overflow")?;
        subtract_range(&mut free, dtb_addr, end);
    }
    // Prefer leaving a 4 MiB safety gap after the kernel before reserving
    // sidecar memory; fall back to the bare kernel end when the gap would not
    // leave enough room.
    let gap_floor = kernel_end
        .checked_add(4 * 1024 * 1024)
        .context("kernel + 4 MiB gap overflow")?;
    let (reserved_base, _) = find_candidate(&free, gap_floor, reserved_size)
        .or_else(|| find_candidate(&free, kernel_end, reserved_size))
        .or_else(|| find_candidate(&free, 0, reserved_size))
        .context("no free 2 MiB-aligned region for sidecar reservation")?;
    let reserved_end = reserved_base
        .checked_add(reserved_size)
        .context("reserved region overflow")?;
    let (ram_base, ram_end) = ram
        .iter()
        .copied()
        .find(|&(start, end)| start <= reserved_base && reserved_end <= end)
        .context("reserved region is not contained in a memory node")?;
    let ram_size = ram_end - ram_base;
    Ok(SidecarLayoutPlan {
        reserved_base,
        reserved_size,
        dtb_addr: reserved_base + SIDECAR_DTB_OFFSET,
        ram_base,
        ram_size,
    })
}

/// Checks whether a planned reservation overlaps any known constraint.
pub fn layout_conflicts(
    fdt: &Fdt,
    kernel_base: u64,
    kernel_size: u64,
    plan: &SidecarLayoutPlan,
) -> bool {
    let start = plan.reserved_base;
    let end = start.saturating_add(plan.reserved_size);
    let overlaps = |other_start: u64, other_size: u64| {
        let other_end = other_start.saturating_add(other_size);
        start < other_end && other_start < end
    };
    if overlaps(kernel_base, kernel_size) {
        return true;
    }
    if fdt
        .reserved
        .iter()
        .any(|&(address, size)| overlaps(address, size))
    {
        return true;
    }
    if let Ok(regions) = fdt.reserved_memory_regions()
        && regions
            .iter()
            .any(|&(address, size)| overlaps(address, size))
    {
        return true;
    }
    if plan.dtb_addr != plan.reserved_base + SIDECAR_DTB_OFFSET {
        return true;
    }
    if !plan.reserved_base.is_multiple_of(SIDECAR_RESERVED_ALIGN)
        || plan.reserved_base < SIDECAR_MIN_PHYS_BASE
        || !(SIDECAR_RESERVED_MIN..=SIDECAR_RESERVED_MAX).contains(&plan.reserved_size)
    {
        return true;
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::Compression;
    use flate2::write::GzEncoder;
    use std::collections::BTreeMap;
    use std::io::Write;

    struct FdtBuilder {
        structure: Vec<u8>,
        strings: Vec<u8>,
        string_offsets: BTreeMap<String, u32>,
    }

    impl FdtBuilder {
        fn new() -> Self {
            Self {
                structure: Vec::new(),
                strings: Vec::new(),
                string_offsets: BTreeMap::new(),
            }
        }

        fn token(&mut self, value: u32) {
            self.structure.extend_from_slice(&value.to_be_bytes());
        }

        fn begin(&mut self, name: &str) {
            self.token(FDT_BEGIN_NODE);
            self.structure.extend_from_slice(name.as_bytes());
            self.structure.push(0);
            while self.structure.len() % 4 != 0 {
                self.structure.push(0);
            }
        }

        fn end(&mut self) {
            self.token(FDT_END_NODE);
        }

        fn prop(&mut self, name: &str, value: &[u8]) {
            let offset = if let Some(&offset) = self.string_offsets.get(name) {
                offset
            } else {
                let offset = self.strings.len() as u32;
                self.strings.extend_from_slice(name.as_bytes());
                self.strings.push(0);
                self.string_offsets.insert(name.to_string(), offset);
                offset
            };
            self.token(FDT_PROP);
            self.structure
                .extend_from_slice(&(value.len() as u32).to_be_bytes());
            self.structure.extend_from_slice(&offset.to_be_bytes());
            self.structure.extend_from_slice(value);
            while self.structure.len() % 4 != 0 {
                self.structure.push(0);
            }
        }

        fn u32_prop(&mut self, name: &str, value: u32) {
            self.prop(name, &value.to_be_bytes());
        }

        fn reg(&mut self, name: &str, base: u64, size: u64) {
            let mut bytes = Vec::with_capacity(16);
            bytes.extend_from_slice(&base.to_be_bytes());
            bytes.extend_from_slice(&size.to_be_bytes());
            self.prop(name, &bytes);
        }

        fn finish(mut self, memreserve: &[(u64, u64)]) -> Vec<u8> {
            self.token(FDT_END);
            let header_size = FDT_HEADER_SIZE;
            let rsvmap_offset = header_size;
            let rsvmap_size = align_up((memreserve.len() + 1) * 16, 8).unwrap();
            let struct_offset = rsvmap_offset + rsvmap_size;
            let strings_offset = struct_offset + self.structure.len();
            let totalsize = strings_offset + self.strings.len();
            let mut blob = vec![0u8; totalsize];
            blob[0..4].copy_from_slice(&FDT_MAGIC.to_be_bytes());
            blob[4..8].copy_from_slice(&(totalsize as u32).to_be_bytes());
            blob[8..12].copy_from_slice(&(struct_offset as u32).to_be_bytes());
            blob[12..16].copy_from_slice(&(strings_offset as u32).to_be_bytes());
            blob[16..20].copy_from_slice(&(rsvmap_offset as u32).to_be_bytes());
            blob[20..24].copy_from_slice(&17u32.to_be_bytes());
            blob[24..28].copy_from_slice(&16u32.to_be_bytes());
            blob[32..36].copy_from_slice(&(self.strings.len() as u32).to_be_bytes());
            blob[36..40].copy_from_slice(&(self.structure.len() as u32).to_be_bytes());
            let mut pos = rsvmap_offset;
            for &(address, size) in memreserve {
                blob[pos..pos + 8].copy_from_slice(&address.to_be_bytes());
                blob[pos + 8..pos + 16].copy_from_slice(&size.to_be_bytes());
                pos += 16;
            }
            blob[struct_offset..struct_offset + self.structure.len()]
                .copy_from_slice(&self.structure);
            blob[strings_offset..].copy_from_slice(&self.strings);
            blob
        }
    }

    fn sample_fdt(
        ram: &[(u64, u64)],
        reserved_memory: &[(u64, u64)],
        memreserve: &[(u64, u64)],
    ) -> Vec<u8> {
        let mut builder = FdtBuilder::new();
        builder.begin("");
        builder.u32_prop("#address-cells", 2);
        builder.u32_prop("#size-cells", 2);
        builder.prop("compatible", b"yusu,test\0");
        for (index, &(base, size)) in ram.iter().enumerate() {
            builder.begin(&format!("memory@{base:x}"));
            builder.prop("device_type", b"memory\0");
            builder.reg("reg", base, size);
            builder.end();
            let _ = index;
        }
        if !reserved_memory.is_empty() {
            builder.begin("reserved-memory");
            builder.u32_prop("#address-cells", 2);
            builder.u32_prop("#size-cells", 2);
            for (index, &(base, size)) in reserved_memory.iter().enumerate() {
                builder.begin(&format!("region@{index}"));
                builder.reg("reg", base, size);
                builder.end();
            }
            builder.end();
        }
        builder.end();
        builder.finish(memreserve)
    }

    #[test]
    fn parses_plain_and_gzip_fdt() {
        let blob = sample_fdt(
            &[(0x8000_0000, 0x2000_0000)],
            &[(0x8100_0000, 0x100_0000)],
            &[(0x8800_0000, 0x200_0000)],
        );
        let fdt = parse_fdt(&blob).unwrap();
        assert_eq!(fdt.ram_regions().unwrap(), vec![(0x8000_0000, 0x2000_0000)]);
        assert_eq!(
            fdt.reserved_memory_regions().unwrap(),
            vec![(0x8100_0000, 0x100_0000)]
        );
        assert_eq!(fdt.reserved, vec![(0x8800_0000, 0x200_0000)]);
        assert_eq!(fdt.reserved_memory_bytes().unwrap(), 0x100_0000);
        assert!(fdt.find_child("memory").is_some());

        let mut encoder = GzEncoder::new(Vec::new(), Compression::fast());
        encoder.write_all(&blob).unwrap();
        let gz = encoder.finish().unwrap();
        assert_eq!(parse_fdt(&gz).unwrap(), fdt);
    }

    #[test]
    fn planner_places_reservation_after_kernel_and_avoids_conflicts() {
        let blob = sample_fdt(
            &[(0x8000_0000, 0x2000_0000)],
            &[(0x8100_0000, 0x100_0000)],
            &[(0x8200_0000, 0x200_0000)],
        );
        let fdt = parse_fdt(&blob).unwrap();
        let plan = plan_layout(
            &fdt,
            0x8000_0000,
            0x100_0000,
            Some((0x8300_0000, 0x200_0000)),
            4 * 1024 * 1024,
        )
        .unwrap();
        // Kernel ends at 0x81000000, reserved-memory occupies 0x81000000..0x82000000,
        // memreserve 0x82000000..0x84000000, dtb 0x83000000..0x85000000 => next free is 0x85000000.
        assert_eq!(plan.reserved_base, 0x8500_0000);
        assert_eq!(plan.reserved_size, 4 * 1024 * 1024);
        assert_eq!(plan.dtb_addr, 0x8520_0000);
        assert!(!layout_conflicts(&fdt, 0x8000_0000, 0x100_0000, &plan));
    }

    #[test]
    fn planner_supports_6mib_and_rejects_invalid_sizes() {
        let blob = sample_fdt(&[(0x8000_0000, 0x1000_0000)], &[], &[]);
        let fdt = parse_fdt(&blob).unwrap();
        let plan = plan_layout(&fdt, 0x8000_0000, 0x400_0000, None, 6 * 1024 * 1024).unwrap();
        assert_eq!(plan.reserved_base, 0x8440_0000);
        assert_eq!(plan.reserved_size, 6 * 1024 * 1024);
        assert!(plan_layout(&fdt, 0x8000_0000, 0x400_0000, None, 8 * 1024 * 1024).is_err());
        assert!(plan_layout(&fdt, 0x8000_0000, 0x400_0000, None, 3 * 1024 * 1024).is_err());
        assert!(plan_layout(&fdt, 0x8000_0000, 0x400_0000, None, 5 * 1024 * 1024).is_err());
    }

    #[test]
    fn planner_detects_no_space_and_conflicts() {
        let blob = sample_fdt(&[(0x8000_0000, 0x10_0000)], &[], &[]);
        let fdt = parse_fdt(&blob).unwrap();
        assert!(plan_layout(&fdt, 0x8000_0000, 0x8_0000, None, 4 * 1024 * 1024).is_err());

        let blob = sample_fdt(&[(0x8000_0000, 0x1000_0000)], &[], &[]);
        let fdt = parse_fdt(&blob).unwrap();
        let mut plan = plan_layout(&fdt, 0x8000_0000, 0x400_0000, None, 4 * 1024 * 1024).unwrap();
        assert!(!layout_conflicts(&fdt, 0x8000_0000, 0x400_0000, &plan));
        plan.reserved_base -= 10 * 1024 * 1024;
        assert!(layout_conflicts(&fdt, 0x8000_0000, 0x400_0000, &plan));
    }

    #[test]
    fn planner_avoids_chosen_initrd() {
        let mut builder = FdtBuilder::new();
        builder.begin("");
        builder.u32_prop("#address-cells", 2);
        builder.u32_prop("#size-cells", 2);
        builder.begin("memory@80000000");
        builder.reg("reg", 0x8000_0000, 0x2000_0000);
        builder.end();
        builder.begin("chosen");
        builder.prop("linux,initrd-start", &0x8100_0000u64.to_be_bytes());
        builder.prop("linux,initrd-end", &0x8500_0000u64.to_be_bytes());
        builder.end();
        builder.end();
        let blob = builder.finish(&[]);
        let fdt = parse_fdt(&blob).unwrap();
        assert_eq!(
            fdt.initrd_range().unwrap(),
            Some((0x8100_0000, 0x8500_0000))
        );
        let plan = plan_layout(&fdt, 0x8000_0000, 0x100_0000, None, 4 * 1024 * 1024).unwrap();
        assert_eq!(plan.reserved_base, 0x8500_0000);
        assert!(!layout_conflicts(&fdt, 0x8000_0000, 0x100_0000, &plan));
    }

    #[test]
    fn planner_skips_to_second_ram_bank() {
        let blob = sample_fdt(
            &[(0x8000_0000, 0x400_0000), (0x9000_0000, 0x4000_0000)],
            &[(0x8040_0000, 0x20_0000)],
            &[],
        );
        let fdt = parse_fdt(&blob).unwrap();
        let plan = plan_layout(&fdt, 0x8000_0000, 0x3e0_0000, None, 4 * 1024 * 1024).unwrap();
        assert_eq!(plan.reserved_base, 0x9000_0000);
        assert_eq!(plan.ram_base, 0x9000_0000);
        assert_eq!(plan.ram_size, 0x4000_0000);
    }
}
