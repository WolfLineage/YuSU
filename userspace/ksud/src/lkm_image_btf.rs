// SPDX-License-Identifier: GPL-2.0-only

#![allow(clippy::similar_names, dead_code)]

use std::collections::{BTreeMap, BTreeSet};

use anyhow::{Context, Result, ensure};

use crate::crc32c::crc32c_update;

const BTF_MAGIC: u16 = 0xeb9f;
const BTF_VERSION: u8 = 1;
const BTF_HEADER_SIZE: usize = 24;
const BTF_MAGIC_BYTES: &[u8; 4] = b"\x9f\xeb\x01\x00";
const ARM64_POINTER_SIZE: u64 = 8;

const BTF_KIND_INT: u8 = 1;
const BTF_KIND_PTR: u8 = 2;
const BTF_KIND_ARRAY: u8 = 3;
const BTF_KIND_STRUCT: u8 = 4;
const BTF_KIND_UNION: u8 = 5;
const BTF_KIND_ENUM: u8 = 6;
const BTF_KIND_FWD: u8 = 7;
const BTF_KIND_TYPEDEF: u8 = 8;
const BTF_KIND_VOLATILE: u8 = 9;
const BTF_KIND_CONST: u8 = 10;
const BTF_KIND_RESTRICT: u8 = 11;
const BTF_KIND_FUNC: u8 = 12;
const BTF_KIND_FUNC_PROTO: u8 = 13;
const BTF_KIND_VAR: u8 = 14;
const BTF_KIND_DATASEC: u8 = 15;
const BTF_KIND_FLOAT: u8 = 16;
const BTF_KIND_DECL_TAG: u8 = 17;
const BTF_KIND_TYPE_TAG: u8 = 18;
const BTF_KIND_ENUM64: u8 = 19;

#[derive(Clone, Copy, Debug, Eq, Ord, PartialEq, PartialOrd)]
pub struct LoadInfoLayout {
    pub structure_size: u64,
    pub hdr_offset: u64,
    pub len_offset: u64,
}

#[derive(Clone, Debug)]
pub struct KernelBtf {
    pub file_offset: usize,
    pub size: usize,
    pub type_count: usize,
    pub load_info: Option<LoadInfoLayout>,
    pub sidecar: Option<SidecarKernelLayout>,
}

pub const SIDECAR_OFFSET_NONE: u16 = 0xffff;
pub const SIDECAR_PROFILE_MAGIC: u32 = 0x5344_5052;
pub const SIDECAR_PROFILE_VERSION: u32 = 1;
pub const SIDECAR_PROFILE_SIZE: usize = 256;
pub const SIDECAR_SELINUX_NONE: u16 = 0;
pub const SIDECAR_SELINUX_TASK: u16 = 1;
pub const SIDECAR_SELINUX_CRED: u16 = 2;

/// Offline BTF-derived field layout for the SA standalone channel.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SidecarKernelLayout {
    pub task_size: u16,
    pub task_tasks: u16,
    pub task_pid: u16,
    pub task_tgid: u16,
    pub task_comm: u16,
    pub task_comm_size: u16,
    pub task_mm: u16,
    pub task_cred: u16,
    pub task_real_cred: u16,
    pub task_thread_info: u16,
    pub task_thread_info_flags: u16,
    pub mm_size: u16,
    pub mm_pgd: u16,
    pub cred_size: u16,
    pub cred_usage: u16,
    pub cred_uid: u16,
    pub cred_gid: u16,
    pub cred_suid: u16,
    pub cred_sgid: u16,
    pub cred_euid: u16,
    pub cred_egid: u16,
    pub cred_fsuid: u16,
    pub cred_fsgid: u16,
    pub cred_cap_inheritable: u16,
    pub cred_cap_permitted: u16,
    pub cred_cap_effective: u16,
    pub cred_cap_bset: u16,
    pub cred_cap_ambient: u16,
    pub cred_security: u16,
    pub selinux_sid: u16,
    pub selinux_kind: u16,
    pub uid_size: u16,
    pub cap_size: u16,
    pub sid_size: u16,
}

/// Fixed-size 256-byte C-compatible sidecar kernel profile.
#[repr(C)]
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SidecarKernelProfile {
    pub magic: u32,
    pub version: u32,
    pub size: u32,
    pub flags: u32,
    pub task_size: u16,
    pub task_tasks: u16,
    pub task_pid: u16,
    pub task_tgid: u16,
    pub task_comm: u16,
    pub task_comm_size: u16,
    pub task_mm: u16,
    pub task_cred: u16,
    pub task_real_cred: u16,
    pub task_thread_info: u16,
    pub task_thread_info_flags: u16,
    pub mm_size: u16,
    pub mm_pgd: u16,
    pub cred_size: u16,
    pub cred_usage: u16,
    pub cred_uid: u16,
    pub cred_gid: u16,
    pub cred_suid: u16,
    pub cred_sgid: u16,
    pub cred_euid: u16,
    pub cred_egid: u16,
    pub cred_fsuid: u16,
    pub cred_fsgid: u16,
    pub cred_cap_inheritable: u16,
    pub cred_cap_permitted: u16,
    pub cred_cap_effective: u16,
    pub cred_cap_bset: u16,
    pub cred_cap_ambient: u16,
    pub cred_security: u16,
    pub selinux_sid: u16,
    pub selinux_kind: u16,
    pub uid_size: u16,
    pub cap_size: u16,
    pub sid_size: u16,
    pub reserved0: [u16; 6],
    pub checksum: u32,
    pub reserved: [u8; 156],
}

#[derive(Clone, Copy, Debug)]
struct BtfType {
    kind: u8,
    vlen: u16,
    kind_flag: bool,
    name_offset: u32,
    size_or_type: u32,
    payload_offset: usize,
}

#[derive(Debug)]
pub struct BtfCandidate<'a> {
    data: &'a [u8],
    file_offset: usize,
    blob_end: usize,
    strings_start: usize,
    strings_end: usize,
    types: Vec<BtfType>,
}

fn read_u16(data: &[u8], offset: usize) -> Option<u16> {
    Some(u16::from_le_bytes(
        data.get(offset..offset.checked_add(2)?)?.try_into().ok()?,
    ))
}

fn read_u32(data: &[u8], offset: usize) -> Option<u32> {
    Some(u32::from_le_bytes(
        data.get(offset..offset.checked_add(4)?)?.try_into().ok()?,
    ))
}

fn ranges_overlap(
    left_start: usize,
    left_end: usize,
    right_start: usize,
    right_end: usize,
) -> bool {
    left_start.max(right_start) < left_end.min(right_end)
}

fn read_string(data: &[u8], strings_start: usize, strings_end: usize, offset: u32) -> Option<&str> {
    let start = strings_start.checked_add(usize::try_from(offset).ok()?)?;
    if start >= strings_end {
        return None;
    }
    let tail = data.get(start..strings_end)?;
    let length = tail.iter().position(|byte| *byte == 0)?;
    std::str::from_utf8(tail.get(..length)?).ok()
}

fn payload_size(kind: u8, vlen: u16) -> Option<usize> {
    let vlen = usize::from(vlen);
    match kind {
        BTF_KIND_INT | BTF_KIND_VAR | BTF_KIND_DECL_TAG => Some(4),
        BTF_KIND_PTR | BTF_KIND_FWD | BTF_KIND_TYPEDEF | BTF_KIND_VOLATILE | BTF_KIND_CONST
        | BTF_KIND_RESTRICT | BTF_KIND_FUNC | BTF_KIND_FLOAT | BTF_KIND_TYPE_TAG => Some(0),
        BTF_KIND_ARRAY => Some(12),
        BTF_KIND_STRUCT | BTF_KIND_UNION | BTF_KIND_DATASEC | BTF_KIND_ENUM64 => {
            vlen.checked_mul(12)
        }
        BTF_KIND_ENUM | BTF_KIND_FUNC_PROTO => vlen.checked_mul(8),
        _ => None,
    }
}

impl<'a> BtfCandidate<'a> {
    fn parse(data: &'a [u8], file_offset: usize) -> Option<Self> {
        let magic = read_u16(data, file_offset)?;
        let version = *data.get(file_offset.checked_add(2)?)?;
        let flags = *data.get(file_offset.checked_add(3)?)?;
        let header_length = usize::try_from(read_u32(data, file_offset.checked_add(4)?)?).ok()?;
        if magic != BTF_MAGIC
            || version != BTF_VERSION
            || flags != 0
            || header_length < BTF_HEADER_SIZE
        {
            return None;
        }

        let header_end = file_offset.checked_add(header_length)?;
        let type_offset = usize::try_from(read_u32(data, file_offset.checked_add(8)?)?).ok()?;
        let type_length = usize::try_from(read_u32(data, file_offset.checked_add(12)?)?).ok()?;
        let strings_offset = usize::try_from(read_u32(data, file_offset.checked_add(16)?)?).ok()?;
        let strings_length = usize::try_from(read_u32(data, file_offset.checked_add(20)?)?).ok()?;
        let types_start = header_end.checked_add(type_offset)?;
        let types_end = types_start.checked_add(type_length)?;
        let strings_start = header_end.checked_add(strings_offset)?;
        let strings_end = strings_start.checked_add(strings_length)?;
        if header_end > data.len()
            || types_start < header_end
            || strings_start < header_end
            || types_end > data.len()
            || strings_end > data.len()
            || strings_length == 0
            || ranges_overlap(types_start, types_end, strings_start, strings_end)
            || data.get(strings_start).copied() != Some(0)
            || data.get(strings_end.checked_sub(1)?).copied() != Some(0)
        {
            return None;
        }

        let mut types = Vec::new();
        let mut position = types_start;
        while position < types_end {
            let header_end = position.checked_add(12)?;
            if header_end > types_end {
                return None;
            }
            let name_offset = read_u32(data, position)?;
            let info = read_u32(data, position.checked_add(4)?)?;
            let size_or_type = read_u32(data, position.checked_add(8)?)?;
            let kind = u8::try_from((info >> 24) & 0x1f).ok()?;
            let vlen = u16::try_from(info & 0xffff).ok()?;
            let payload_length = payload_size(kind, vlen)?;
            let next = header_end.checked_add(payload_length)?;
            if next > types_end {
                return None;
            }
            read_string(data, strings_start, strings_end, name_offset)?;
            types.push(BtfType {
                kind,
                vlen,
                kind_flag: info >> 31 != 0,
                name_offset,
                size_or_type,
                payload_offset: header_end,
            });
            position = next;
        }
        if position != types_end {
            return None;
        }

        let parsed = Self {
            data,
            file_offset,
            blob_end: strings_end.max(types_end),
            strings_start,
            strings_end,
            types,
        };
        parsed.validate_references().then_some(parsed)
    }

    fn string(&self, offset: u32) -> Option<&'a str> {
        read_string(self.data, self.strings_start, self.strings_end, offset)
    }

    fn type_by_id(&self, type_id: u32) -> Option<&BtfType> {
        if type_id == 0 {
            return None;
        }
        self.types
            .get(usize::try_from(type_id).ok()?.checked_sub(1)?)
    }

    fn valid_type_id(&self, type_id: u32) -> bool {
        type_id == 0 || usize::try_from(type_id).is_ok_and(|id| id <= self.types.len())
    }

    fn validate_references(&self) -> bool {
        self.types.iter().all(|btf_type| {
            let valid_name = self.string(btf_type.name_offset).is_some();
            if !valid_name {
                return false;
            }
            let valid_base_reference = match btf_type.kind {
                BTF_KIND_PTR | BTF_KIND_TYPEDEF | BTF_KIND_VOLATILE | BTF_KIND_CONST
                | BTF_KIND_RESTRICT | BTF_KIND_FUNC | BTF_KIND_FUNC_PROTO | BTF_KIND_VAR
                | BTF_KIND_DECL_TAG | BTF_KIND_TYPE_TAG => {
                    self.valid_type_id(btf_type.size_or_type)
                }
                _ => true,
            };
            if !valid_base_reference {
                return false;
            }
            match btf_type.kind {
                BTF_KIND_ARRAY => {
                    let Some(element_type) = read_u32(self.data, btf_type.payload_offset) else {
                        return false;
                    };
                    let Some(index_type) = read_u32(self.data, btf_type.payload_offset + 4) else {
                        return false;
                    };
                    self.valid_type_id(element_type) && self.valid_type_id(index_type)
                }
                BTF_KIND_STRUCT | BTF_KIND_UNION => (0..usize::from(btf_type.vlen)).all(|index| {
                    let offset = btf_type.payload_offset + index * 12;
                    read_u32(self.data, offset).is_some_and(|name| self.string(name).is_some())
                        && read_u32(self.data, offset + 4)
                            .is_some_and(|type_id| self.valid_type_id(type_id))
                }),
                BTF_KIND_ENUM => (0..usize::from(btf_type.vlen)).all(|index| {
                    read_u32(self.data, btf_type.payload_offset + index * 8)
                        .is_some_and(|name| self.string(name).is_some())
                }),
                BTF_KIND_FUNC => self
                    .type_by_id(btf_type.size_or_type)
                    .is_some_and(|prototype| prototype.kind == BTF_KIND_FUNC_PROTO),
                BTF_KIND_FUNC_PROTO => (0..usize::from(btf_type.vlen)).all(|index| {
                    let offset = btf_type.payload_offset + index * 8;
                    read_u32(self.data, offset).is_some_and(|name| self.string(name).is_some())
                        && read_u32(self.data, offset + 4)
                            .is_some_and(|type_id| self.valid_type_id(type_id))
                }),
                BTF_KIND_DATASEC => (0..usize::from(btf_type.vlen)).all(|index| {
                    read_u32(self.data, btf_type.payload_offset + index * 12)
                        .and_then(|type_id| self.type_by_id(type_id))
                        .is_some_and(|variable| variable.kind == BTF_KIND_VAR)
                }),
                BTF_KIND_ENUM64 => (0..usize::from(btf_type.vlen)).all(|index| {
                    read_u32(self.data, btf_type.payload_offset + index * 12)
                        .is_some_and(|name| self.string(name).is_some())
                }),
                _ => true,
            }
        })
    }

    fn strip_modifiers(&self, mut type_id: u32) -> Option<u32> {
        for _ in 0..self.types.len() {
            let Some(btf_type) = self.type_by_id(type_id) else {
                return (type_id == 0).then_some(0);
            };
            if matches!(
                btf_type.kind,
                BTF_KIND_TYPEDEF
                    | BTF_KIND_VOLATILE
                    | BTF_KIND_CONST
                    | BTF_KIND_RESTRICT
                    | BTF_KIND_TYPE_TAG
            ) {
                type_id = btf_type.size_or_type;
            } else {
                return Some(type_id);
            }
        }
        None
    }

    fn type_size(&self, type_id: u32) -> Option<u64> {
        self.type_size_inner(type_id, 0)
    }

    fn type_size_inner(&self, type_id: u32, depth: usize) -> Option<u64> {
        if depth > 64 {
            return None;
        }
        let type_id = self.strip_modifiers(type_id)?;
        let btf_type = self.type_by_id(type_id)?;
        match btf_type.kind {
            BTF_KIND_INT | BTF_KIND_STRUCT | BTF_KIND_UNION | BTF_KIND_ENUM | BTF_KIND_FLOAT
            | BTF_KIND_ENUM64 => Some(u64::from(btf_type.size_or_type)),
            BTF_KIND_PTR => Some(ARM64_POINTER_SIZE),
            BTF_KIND_ARRAY => {
                let element_type = read_u32(self.data, btf_type.payload_offset)?;
                let count = read_u32(self.data, btf_type.payload_offset + 8)?;
                self.type_size_inner(element_type, depth + 1)?
                    .checked_mul(u64::from(count))
            }
            _ => None,
        }
    }

    fn points_to_named_struct(&self, type_id: u32, expected_name: &str) -> bool {
        let Some(type_id) = self.strip_modifiers(type_id) else {
            return false;
        };
        let Some(pointer) = self.type_by_id(type_id) else {
            return false;
        };
        if pointer.kind != BTF_KIND_PTR {
            return false;
        }
        let Some(pointee_id) = self.strip_modifiers(pointer.size_or_type) else {
            return false;
        };
        self.type_by_id(pointee_id).is_some_and(|pointee| {
            pointee.kind == BTF_KIND_STRUCT
                && self.string(pointee.name_offset) == Some(expected_name)
        })
    }

    fn member_offset(&self, structure: &BtfType, member_index: usize) -> Option<u64> {
        let raw = read_u32(self.data, structure.payload_offset + member_index * 12 + 8)?;
        if structure.kind_flag && raw >> 24 != 0 {
            return None;
        }
        let bit_offset = if structure.kind_flag {
            raw & 0x00ff_ffff
        } else {
            raw
        };
        bit_offset
            .is_multiple_of(8)
            .then_some(u64::from(bit_offset / 8))
    }

    fn named_struct_id(&self, name: &str) -> Option<u32> {
        self.types.iter().enumerate().find_map(|(index, btf_type)| {
            (btf_type.kind == BTF_KIND_STRUCT && self.string(btf_type.name_offset) == Some(name))
                .then(|| u32::try_from(index + 1).ok())
                .flatten()
        })
    }

    fn direct_member(&self, type_id: u32, name: &str) -> Option<(u64, u32)> {
        let type_id = self.strip_modifiers(type_id)?;
        let structure = self.type_by_id(type_id)?;
        if !matches!(structure.kind, BTF_KIND_STRUCT | BTF_KIND_UNION) {
            return None;
        }
        for index in 0..usize::from(structure.vlen) {
            let member_offset = structure.payload_offset + index * 12;
            let member_name = self.string(read_u32(self.data, member_offset)?)?;
            if member_name == name {
                return Some((
                    self.member_offset(structure, index)?,
                    read_u32(self.data, member_offset + 4)?,
                ));
            }
        }
        None
    }

    fn collect_struct_fields(
        &self,
        type_id: u32,
        base_offset: u64,
        depth: usize,
        fields: &mut BTreeMap<String, u64>,
    ) -> Result<()> {
        ensure!(depth <= 16, "BTF nested struct depth exceeded");
        let stripped = self
            .strip_modifiers(type_id)
            .context("BTF member has invalid type")?;
        let structure = self
            .type_by_id(stripped)
            .context("BTF member has missing type")?;
        ensure!(
            matches!(structure.kind, BTF_KIND_STRUCT | BTF_KIND_UNION),
            "BTF member type is not a struct or union"
        );
        for index in 0..usize::from(structure.vlen) {
            let member_offset = structure.payload_offset + index * 12;
            let name = self
                .string(read_u32(self.data, member_offset).context("BTF member truncated")?)
                .context("BTF member name missing")?;
            let member_type =
                read_u32(self.data, member_offset + 4).context("BTF member type truncated")?;
            let Some(member_offset_bytes) = self.member_offset(structure, index) else {
                // Bitfield members (e.g. sched_reset_on_fork) carry no useful
                // byte offset for the sidecar profile; skip them instead of
                // failing the whole struct walk.
                continue;
            };
            let offset = base_offset
                .checked_add(member_offset_bytes)
                .context("BTF member offset overflow")?;
            if name.is_empty() {
                let Some(inner_id) = self.strip_modifiers(member_type) else {
                    continue;
                };
                if self
                    .type_by_id(inner_id)
                    .is_some_and(|inner| matches!(inner.kind, BTF_KIND_STRUCT | BTF_KIND_UNION))
                {
                    self.collect_struct_fields(member_type, offset, depth + 1, fields)?;
                }
                continue;
            }
            fields.entry(name.to_owned()).or_insert(offset);
        }
        Ok(())
    }

    fn struct_fields(&self, name: &str) -> Result<Option<(u16, BTreeMap<String, u64>)>> {
        let Some(type_id) = self.named_struct_id(name) else {
            return Ok(None);
        };
        let structure = self.type_by_id(type_id).context("BTF struct id vanished")?;
        let size = u16::try_from(structure.size_or_type)
            .with_context(|| format!("BTF struct {name} size does not fit u16"))?;
        let mut fields = BTreeMap::new();
        self.collect_struct_fields(type_id, 0, 0, &mut fields)?;
        Ok(Some((size, fields)))
    }

    fn sidecar_field(
        fields: &BTreeMap<String, u64>,
        struct_name: &str,
        field: &str,
    ) -> Result<u16> {
        let offset = fields
            .get(field)
            .with_context(|| format!("BTF struct {struct_name} has no member {field}"))?;
        u16::try_from(*offset)
            .with_context(|| format!("BTF {struct_name}.{field} offset does not fit u16"))
    }

    fn sidecar_optional_field(fields: &BTreeMap<String, u64>, field: &str) -> u16 {
        fields
            .get(field)
            .and_then(|offset| u16::try_from(*offset).ok())
            .unwrap_or(SIDECAR_OFFSET_NONE)
    }

    fn sidecar_kernel_layout(&self) -> Result<Option<SidecarKernelLayout>> {
        let Some((task_size, task_fields)) = self.struct_fields("task_struct")? else {
            return Ok(None);
        };
        let (mm_size, mm_fields) = self
            .struct_fields("mm_struct")?
            .context("BTF has task_struct but no mm_struct")?;
        let (cred_size, cred_fields) = self
            .struct_fields("cred")?
            .context("BTF has task_struct but no cred")?;
        let task_tasks = Self::sidecar_field(&task_fields, "task_struct", "tasks")?;
        let task_thread_info = Self::sidecar_optional_field(&task_fields, "thread_info");
        let task_thread_info_flags = self
            .named_struct_id("task_struct")
            .and_then(|task_id| self.direct_member(task_id, "thread_info"))
            .and_then(|(offset, member_type)| {
                let (flags_offset, _) = self.direct_member(member_type, "flags")?;
                u16::try_from(offset.checked_add(flags_offset)?).ok()
            })
            .unwrap_or(SIDECAR_OFFSET_NONE);
        let (selinux_sid, selinux_kind) = if let Some((_, fields)) =
            self.struct_fields("cred_security_struct")?
            && let Some(sid) = fields
                .get("sid")
                .and_then(|offset| u16::try_from(*offset).ok())
        {
            (sid, SIDECAR_SELINUX_CRED)
        } else if let Some((_, fields)) = self.struct_fields("task_security_struct")?
            && let Some(sid) = fields
                .get("sid")
                .and_then(|offset| u16::try_from(*offset).ok())
        {
            (sid, SIDECAR_SELINUX_TASK)
        } else {
            anyhow::bail!("BTF has no SELinux security struct with a sid member")
        };

        Ok(Some(SidecarKernelLayout {
            task_size,
            task_tasks,
            task_pid: Self::sidecar_field(&task_fields, "task_struct", "pid")?,
            task_tgid: Self::sidecar_field(&task_fields, "task_struct", "tgid")?,
            task_comm: Self::sidecar_field(&task_fields, "task_struct", "comm")?,
            task_comm_size: 16,
            task_mm: Self::sidecar_field(&task_fields, "task_struct", "mm")?,
            task_cred: Self::sidecar_field(&task_fields, "task_struct", "cred")?,
            task_real_cred: Self::sidecar_field(&task_fields, "task_struct", "real_cred")?,
            task_thread_info,
            task_thread_info_flags,
            mm_size,
            mm_pgd: Self::sidecar_field(&mm_fields, "mm_struct", "pgd")?,
            cred_size,
            cred_usage: Self::sidecar_field(&cred_fields, "cred", "usage")?,
            cred_uid: Self::sidecar_field(&cred_fields, "cred", "uid")?,
            cred_gid: Self::sidecar_field(&cred_fields, "cred", "gid")?,
            cred_suid: Self::sidecar_field(&cred_fields, "cred", "suid")?,
            cred_sgid: Self::sidecar_field(&cred_fields, "cred", "sgid")?,
            cred_euid: Self::sidecar_field(&cred_fields, "cred", "euid")?,
            cred_egid: Self::sidecar_field(&cred_fields, "cred", "egid")?,
            cred_fsuid: Self::sidecar_field(&cred_fields, "cred", "fsuid")?,
            cred_fsgid: Self::sidecar_field(&cred_fields, "cred", "fsgid")?,
            cred_cap_inheritable: Self::sidecar_field(&cred_fields, "cred", "cap_inheritable")?,
            cred_cap_permitted: Self::sidecar_field(&cred_fields, "cred", "cap_permitted")?,
            cred_cap_effective: Self::sidecar_field(&cred_fields, "cred", "cap_effective")?,
            cred_cap_bset: Self::sidecar_field(&cred_fields, "cred", "cap_bset")?,
            cred_cap_ambient: Self::sidecar_field(&cred_fields, "cred", "cap_ambient")?,
            cred_security: Self::sidecar_field(&cred_fields, "cred", "security")?,
            selinux_sid,
            selinux_kind,
            uid_size: 4,
            cap_size: 8,
            sid_size: 4,
        }))
    }

    fn validate_loading_module_enum(&self) -> Result<()> {
        let mut values = BTreeSet::new();
        let mut found = false;
        for enum_type in self.types.iter().filter(|btf_type| {
            btf_type.kind == BTF_KIND_ENUM
                && self.string(btf_type.name_offset) == Some("kernel_load_data_id")
        }) {
            for index in 0..usize::from(enum_type.vlen) {
                let offset = enum_type.payload_offset + index * 8;
                let name_offset = read_u32(self.data, offset).context("BTF enum truncated")?;
                if self.string(name_offset) == Some("LOADING_MODULE") {
                    let value =
                        read_u32(self.data, offset + 4).context("BTF enum value truncated")?;
                    values.insert(value);
                    found = true;
                }
            }
        }
        if found {
            ensure!(
                values.len() == 1,
                "BTF kernel_load_data_id has conflicting LOADING_MODULE values"
            );
        }
        Ok(())
    }

    fn load_info_layout(&self) -> Result<Option<LoadInfoLayout>> {
        let mut named_structs = 0usize;
        let mut layouts = BTreeSet::new();
        for structure in self.types.iter().filter(|btf_type| {
            btf_type.kind == BTF_KIND_STRUCT
                && self.string(btf_type.name_offset) == Some("load_info")
        }) {
            named_structs += 1;
            let mut hdr = None;
            let mut len = None;
            for index in 0..usize::from(structure.vlen) {
                let member_offset = structure.payload_offset + index * 12;
                let Some(name_offset) = read_u32(self.data, member_offset) else {
                    continue;
                };
                let Some(name) = self.string(name_offset) else {
                    continue;
                };
                if !matches!(name, "hdr" | "len") {
                    continue;
                }
                let member_type = read_u32(self.data, member_offset + 4)
                    .ok_or_else(|| anyhow::anyhow!("BTF load_info member type is truncated"))?;
                ensure!(
                    self.type_size(member_type) == Some(ARM64_POINTER_SIZE),
                    "BTF struct load_info.{name} is not eight bytes"
                );
                let offset = self.member_offset(structure, index).ok_or_else(|| {
                    anyhow::anyhow!("BTF struct load_info.{name} is not byte-aligned")
                })?;
                if name == "hdr" {
                    hdr = Some(offset);
                } else {
                    len = Some(offset);
                }
            }
            let Some((hdr_offset, len_offset)) = hdr.zip(len) else {
                continue;
            };
            let structure_size = u64::from(structure.size_or_type);
            let hdr_end = hdr_offset.checked_add(ARM64_POINTER_SIZE);
            let len_end = len_offset.checked_add(ARM64_POINTER_SIZE);
            ensure!(
                hdr_end.is_some_and(|end| end <= structure_size)
                    && len_end.is_some_and(|end| end <= structure_size),
                "BTF struct load_info fields exceed the structure size"
            );
            layouts.insert(LoadInfoLayout {
                structure_size,
                hdr_offset,
                len_offset,
            });
        }
        if named_structs == 0 {
            return Ok(None);
        }
        ensure!(
            !layouts.is_empty(),
            "BTF contains struct load_info without usable hdr/len members"
        );
        ensure!(
            layouts.len() == 1,
            "BTF contains conflicting struct load_info layouts"
        );
        Ok(layouts.into_iter().next())
    }

    fn validate_function_abis(&self) -> Result<()> {
        const EXPECTED_ARITIES: &[(&str, u16)] = &[
            ("load_module", 3),
            ("vmalloc", 1),
            ("vmalloc_noprof", 1),
            ("memcpy", 3),
            ("kstrdup", 2),
            ("strndup_user", 2),
            ("memblock_reserve", 2),
        ];

        for &(name, expected_arity) in EXPECTED_ARITIES {
            for function in self.types.iter().filter(|btf_type| {
                btf_type.kind == BTF_KIND_FUNC && self.string(btf_type.name_offset) == Some(name)
            }) {
                let prototype = self
                    .type_by_id(function.size_or_type)
                    .ok_or_else(|| anyhow::anyhow!("BTF function {name} has no prototype"))?;
                ensure!(
                    prototype.kind == BTF_KIND_FUNC_PROTO && prototype.vlen == expected_arity,
                    "BTF function {name} has {} parameters; expected {expected_arity}",
                    prototype.vlen
                );
                if name == "load_module" {
                    let first_parameter = read_u32(self.data, prototype.payload_offset + 4)
                        .ok_or_else(|| anyhow::anyhow!("BTF load_module prototype is truncated"))?;
                    ensure!(
                        self.points_to_named_struct(first_parameter, "load_info"),
                        "BTF load_module first parameter is not struct load_info *"
                    );
                }
            }
        }
        Ok(())
    }

    pub const fn file_offset(&self) -> usize {
        self.file_offset
    }

    pub const fn size(&self) -> usize {
        self.blob_end - self.file_offset
    }

    pub fn to_kernel_btf(&self) -> Result<KernelBtf> {
        let load_info = self.load_info_layout()?;
        self.validate_function_abis()?;
        self.validate_loading_module_enum()?;
        #[cfg(feature = "sidecar")]
        let sidecar = self.sidecar_kernel_layout()?;
        #[cfg(not(feature = "sidecar"))]
        let sidecar = None;
        Ok(KernelBtf {
            file_offset: self.file_offset,
            size: self.size(),
            type_count: self.types.len(),
            load_info,
            sidecar,
        })
    }
}

fn profile_store_u16(out: &mut [u8], position: &mut usize, value: u16) {
    out[*position..*position + 2].copy_from_slice(&value.to_le_bytes());
    *position += 2;
}

fn profile_store_u32(out: &mut [u8], position: &mut usize, value: u32) {
    out[*position..*position + 4].copy_from_slice(&value.to_le_bytes());
    *position += 4;
}

fn profile_load_u16(bytes: &[u8], position: &mut usize) -> Result<u16> {
    let slice = bytes
        .get(*position..*position + 2)
        .context("truncated sidecar profile")?;
    *position += 2;
    Ok(u16::from_le_bytes([slice[0], slice[1]]))
}

fn profile_load_u32(bytes: &[u8], position: &mut usize) -> Result<u32> {
    let slice = bytes
        .get(*position..*position + 4)
        .context("truncated sidecar profile")?;
    *position += 4;
    Ok(u32::from_le_bytes([slice[0], slice[1], slice[2], slice[3]]))
}

impl SidecarKernelProfile {
    pub const fn from_layout(layout: &SidecarKernelLayout) -> Self {
        Self {
            magic: SIDECAR_PROFILE_MAGIC,
            version: SIDECAR_PROFILE_VERSION,
            size: SIDECAR_PROFILE_SIZE as u32,
            flags: 0,
            task_size: layout.task_size,
            task_tasks: layout.task_tasks,
            task_pid: layout.task_pid,
            task_tgid: layout.task_tgid,
            task_comm: layout.task_comm,
            task_comm_size: layout.task_comm_size,
            task_mm: layout.task_mm,
            task_cred: layout.task_cred,
            task_real_cred: layout.task_real_cred,
            task_thread_info: layout.task_thread_info,
            task_thread_info_flags: layout.task_thread_info_flags,
            mm_size: layout.mm_size,
            mm_pgd: layout.mm_pgd,
            cred_size: layout.cred_size,
            cred_usage: layout.cred_usage,
            cred_uid: layout.cred_uid,
            cred_gid: layout.cred_gid,
            cred_suid: layout.cred_suid,
            cred_sgid: layout.cred_sgid,
            cred_euid: layout.cred_euid,
            cred_egid: layout.cred_egid,
            cred_fsuid: layout.cred_fsuid,
            cred_fsgid: layout.cred_fsgid,
            cred_cap_inheritable: layout.cred_cap_inheritable,
            cred_cap_permitted: layout.cred_cap_permitted,
            cred_cap_effective: layout.cred_cap_effective,
            cred_cap_bset: layout.cred_cap_bset,
            cred_cap_ambient: layout.cred_cap_ambient,
            cred_security: layout.cred_security,
            selinux_sid: layout.selinux_sid,
            selinux_kind: layout.selinux_kind,
            uid_size: layout.uid_size,
            cap_size: layout.cap_size,
            sid_size: layout.sid_size,
            reserved0: [0; 6],
            checksum: 0,
            reserved: [0; 156],
        }
    }

    pub fn validate(&self) -> Result<()> {
        ensure!(
            self.magic == SIDECAR_PROFILE_MAGIC
                && self.version == SIDECAR_PROFILE_VERSION
                && self.size as usize == SIDECAR_PROFILE_SIZE,
            "invalid sidecar profile header"
        );
        ensure!(
            self.task_size > 0 && self.mm_size > 0 && self.cred_size > 0,
            "sidecar profile has zero structure size"
        );
        let required = |name: &str, offset: u16, limit: u16| -> Result<()> {
            ensure!(
                offset != SIDECAR_OFFSET_NONE && offset < limit,
                "sidecar profile offset {name}=0x{offset:x} is invalid for size {limit}"
            );
            Ok(())
        };
        let optional = |name: &str, offset: u16, limit: u16| -> Result<()> {
            ensure!(
                offset == SIDECAR_OFFSET_NONE || offset < limit,
                "sidecar profile optional offset {name}=0x{offset:x} is invalid"
            );
            Ok(())
        };
        for (name, offset) in [
            ("task_tasks", self.task_tasks),
            ("task_pid", self.task_pid),
            ("task_tgid", self.task_tgid),
            ("task_comm", self.task_comm),
            ("task_mm", self.task_mm),
            ("task_cred", self.task_cred),
            ("task_real_cred", self.task_real_cred),
        ] {
            required(name, offset, self.task_size)?;
        }
        optional("task_thread_info", self.task_thread_info, self.task_size)?;
        optional(
            "task_thread_info_flags",
            self.task_thread_info_flags,
            self.task_size,
        )?;
        required("mm_pgd", self.mm_pgd, self.mm_size)?;
        for (name, offset) in [
            ("cred_usage", self.cred_usage),
            ("cred_uid", self.cred_uid),
            ("cred_gid", self.cred_gid),
            ("cred_suid", self.cred_suid),
            ("cred_sgid", self.cred_sgid),
            ("cred_euid", self.cred_euid),
            ("cred_egid", self.cred_egid),
            ("cred_fsuid", self.cred_fsuid),
            ("cred_fsgid", self.cred_fsgid),
            ("cred_cap_inheritable", self.cred_cap_inheritable),
            ("cred_cap_permitted", self.cred_cap_permitted),
            ("cred_cap_effective", self.cred_cap_effective),
            ("cred_cap_bset", self.cred_cap_bset),
            ("cred_cap_ambient", self.cred_cap_ambient),
            ("cred_security", self.cred_security),
        ] {
            required(name, offset, self.cred_size)?;
        }
        ensure!(
            self.selinux_sid != SIDECAR_OFFSET_NONE && self.selinux_sid < 256,
            "sidecar profile has invalid SELinux sid offset"
        );
        ensure!(
            matches!(
                self.selinux_kind,
                SIDECAR_SELINUX_TASK | SIDECAR_SELINUX_CRED
            ),
            "sidecar profile has invalid SELinux struct kind"
        );
        ensure!(
            self.uid_size == 4 && self.cap_size == 8 && self.sid_size == 4,
            "sidecar profile has unsupported field sizes"
        );
        ensure!(
            self.task_comm_size == 16,
            "sidecar profile has unexpected comm size"
        );
        Ok(())
    }

    /// Serializes to the fixed 256-byte C layout with a CRC32C checksum.
    pub fn to_bytes(&self) -> [u8; SIDECAR_PROFILE_SIZE] {
        let mut out = [0u8; SIDECAR_PROFILE_SIZE];
        let mut position = 0usize;
        profile_store_u32(&mut out, &mut position, self.magic);
        profile_store_u32(&mut out, &mut position, self.version);
        profile_store_u32(&mut out, &mut position, self.size);
        profile_store_u32(&mut out, &mut position, self.flags);
        for value in [
            self.task_size,
            self.task_tasks,
            self.task_pid,
            self.task_tgid,
            self.task_comm,
            self.task_comm_size,
            self.task_mm,
            self.task_cred,
            self.task_real_cred,
            self.task_thread_info,
            self.task_thread_info_flags,
            self.mm_size,
            self.mm_pgd,
            self.cred_size,
            self.cred_usage,
            self.cred_uid,
            self.cred_gid,
            self.cred_suid,
            self.cred_sgid,
            self.cred_euid,
            self.cred_egid,
            self.cred_fsuid,
            self.cred_fsgid,
            self.cred_cap_inheritable,
            self.cred_cap_permitted,
            self.cred_cap_effective,
            self.cred_cap_bset,
            self.cred_cap_ambient,
            self.cred_security,
            self.selinux_sid,
            self.selinux_kind,
            self.uid_size,
            self.cap_size,
            self.sid_size,
        ] {
            profile_store_u16(&mut out, &mut position, value);
        }
        for value in self.reserved0 {
            profile_store_u16(&mut out, &mut position, value);
        }
        debug_assert_eq!(position, 96);
        out[100..].copy_from_slice(&self.reserved);
        let mut state = !0u32;
        state = crc32c_update(state, &out[..96]);
        state = crc32c_update(state, &out[100..]);
        out[96..100].copy_from_slice(&(!state).to_le_bytes());
        out
    }

    /// Parses and validates the fixed 256-byte C layout.
    pub fn from_bytes(bytes: &[u8]) -> Result<Self> {
        ensure!(
            bytes.len() == SIDECAR_PROFILE_SIZE,
            "sidecar profile must be {SIDECAR_PROFILE_SIZE} bytes"
        );
        let mut position = 0usize;
        let magic = profile_load_u32(bytes, &mut position)?;
        let version = profile_load_u32(bytes, &mut position)?;
        let size = profile_load_u32(bytes, &mut position)?;
        let flags = profile_load_u32(bytes, &mut position)?;
        let mut fields = [0u16; 40];
        for field in &mut fields {
            *field = profile_load_u16(bytes, &mut position)?;
        }
        debug_assert_eq!(position, 96);
        let stored_checksum = u32::from_le_bytes(bytes[96..100].try_into()?);
        let mut state = !0u32;
        state = crc32c_update(state, &bytes[..96]);
        state = crc32c_update(state, &bytes[100..]);
        ensure!(
            !state == stored_checksum,
            "sidecar profile checksum mismatch: stored 0x{stored_checksum:08x}, computed 0x{:08x}",
            !state
        );
        let mut reserved = [0u8; 156];
        reserved.copy_from_slice(&bytes[100..]);
        let mut reserved0 = [0u16; 6];
        reserved0.copy_from_slice(&fields[34..40]);
        let profile = Self {
            magic,
            version,
            size,
            flags,
            task_size: fields[0],
            task_tasks: fields[1],
            task_pid: fields[2],
            task_tgid: fields[3],
            task_comm: fields[4],
            task_comm_size: fields[5],
            task_mm: fields[6],
            task_cred: fields[7],
            task_real_cred: fields[8],
            task_thread_info: fields[9],
            task_thread_info_flags: fields[10],
            mm_size: fields[11],
            mm_pgd: fields[12],
            cred_size: fields[13],
            cred_usage: fields[14],
            cred_uid: fields[15],
            cred_gid: fields[16],
            cred_suid: fields[17],
            cred_sgid: fields[18],
            cred_euid: fields[19],
            cred_egid: fields[20],
            cred_fsuid: fields[21],
            cred_fsgid: fields[22],
            cred_cap_inheritable: fields[23],
            cred_cap_permitted: fields[24],
            cred_cap_effective: fields[25],
            cred_cap_bset: fields[26],
            cred_cap_ambient: fields[27],
            cred_security: fields[28],
            selinux_sid: fields[29],
            selinux_kind: fields[30],
            uid_size: fields[31],
            cap_size: fields[32],
            sid_size: fields[33],
            reserved0,
            checksum: stored_checksum,
            reserved,
        };
        profile.validate()?;
        Ok(profile)
    }
}

pub fn find_btf_candidates(image: &[u8]) -> Vec<BtfCandidate<'_>> {
    let mut candidates = Vec::new();
    let mut search_from = 0usize;
    while search_from <= image.len().saturating_sub(BTF_MAGIC_BYTES.len()) {
        let Some(relative) = image[search_from..]
            .windows(BTF_MAGIC_BYTES.len())
            .position(|window| window == BTF_MAGIC_BYTES)
        else {
            break;
        };
        let file_offset = search_from + relative;
        if let Some(candidate) = BtfCandidate::parse(image, file_offset) {
            candidates.push(candidate);
        }
        search_from = file_offset.saturating_add(1);
    }
    candidates
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(Default)]
    struct Strings {
        data: Vec<u8>,
    }

    impl Strings {
        fn new() -> Self {
            Self { data: vec![0] }
        }

        fn add(&mut self, value: &str) -> u32 {
            let offset = u32::try_from(self.data.len()).unwrap();
            self.data.extend_from_slice(value.as_bytes());
            self.data.push(0);
            offset
        }
    }

    fn push_u32(output: &mut Vec<u8>, value: u32) {
        output.extend_from_slice(&value.to_le_bytes());
    }

    fn push_type(output: &mut Vec<u8>, name: u32, kind: u8, vlen: u16, size_or_type: u32) {
        push_u32(output, name);
        push_u32(output, (u32::from(kind) << 24) | u32::from(vlen));
        push_u32(output, size_or_type);
    }

    fn build_btf(
        load_info_layouts: &[(u32, u32, u32)],
        loading_modules: &[u32],
        arity: u16,
    ) -> Vec<u8> {
        let mut strings = Strings::new();
        let unsigned_long = strings.add("unsigned long");
        let hdr = strings.add("hdr");
        let len = strings.add("len");
        let load_info = strings.add("load_info");
        let enum_name = strings.add("kernel_load_data_id");
        let loading_module_name = strings.add("LOADING_MODULE");
        let load_module = strings.add("load_module");
        let parameter = strings.add("parameter");

        let mut types = Vec::new();
        push_type(&mut types, unsigned_long, BTF_KIND_INT, 0, 8);
        push_u32(&mut types, 64);
        push_type(&mut types, 0, BTF_KIND_PTR, 0, 1);
        for &(size, hdr_offset, len_offset) in load_info_layouts {
            push_type(&mut types, load_info, BTF_KIND_STRUCT, 2, size);
            push_u32(&mut types, hdr);
            push_u32(&mut types, 2);
            push_u32(&mut types, hdr_offset * 8);
            push_u32(&mut types, len);
            push_u32(&mut types, 1);
            push_u32(&mut types, len_offset * 8);
        }
        if !loading_modules.is_empty() {
            push_type(
                &mut types,
                enum_name,
                BTF_KIND_ENUM,
                u16::try_from(loading_modules.len()).unwrap(),
                4,
            );
            for &value in loading_modules {
                push_u32(&mut types, loading_module_name);
                push_u32(&mut types, value);
            }
        }
        if !load_info_layouts.is_empty() {
            let first_load_info_id = 3u32;
            let pointer_id = u32::try_from(3 + load_info_layouts.len()).unwrap()
                + u32::from(!loading_modules.is_empty());
            push_type(&mut types, 0, BTF_KIND_PTR, 0, first_load_info_id);
            let prototype_id = pointer_id + 1;
            push_type(&mut types, 0, BTF_KIND_FUNC_PROTO, arity, 1);
            for index in 0..arity {
                push_u32(&mut types, parameter);
                push_u32(&mut types, if index == 0 { pointer_id } else { 1 });
            }
            push_type(&mut types, load_module, BTF_KIND_FUNC, 0, prototype_id);
        }

        let mut output = Vec::new();
        output.extend_from_slice(&BTF_MAGIC.to_le_bytes());
        output.push(BTF_VERSION);
        output.push(0);
        push_u32(&mut output, BTF_HEADER_SIZE as u32);
        push_u32(&mut output, 0);
        push_u32(&mut output, u32::try_from(types.len()).unwrap());
        push_u32(&mut output, u32::try_from(types.len()).unwrap());
        push_u32(&mut output, u32::try_from(strings.data.len()).unwrap());
        output.extend_from_slice(&types);
        output.extend_from_slice(&strings.data);
        output
    }

    fn recover_single_btf(image: &[u8]) -> Result<KernelBtf> {
        let candidates = find_btf_candidates(image);
        assert_eq!(candidates.len(), 1);
        candidates[0].to_kernel_btf()
    }

    #[test]
    fn recovers_load_info_and_loading_module() {
        let blob = build_btf(&[(136, 16, 24)], &[2], 3);
        let mut image = vec![0xaa; 32];
        image.extend_from_slice(&blob);
        let btf = recover_single_btf(&image).unwrap();
        assert_eq!(btf.file_offset, 32);
        assert_eq!(btf.size, blob.len());
        assert_eq!(
            btf.load_info,
            Some(LoadInfoLayout {
                structure_size: 136,
                hdr_offset: 16,
                len_offset: 24,
            })
        );
    }

    #[test]
    fn ignores_false_magic_before_valid_btf() {
        let mut image = BTF_MAGIC_BYTES.to_vec();
        image.extend_from_slice(&[0; 20]);
        image.extend_from_slice(&build_btf(&[(136, 16, 24)], &[2], 3));
        assert_eq!(find_btf_candidates(&image).len(), 1);
    }

    #[test]
    fn returns_multiple_valid_btf_candidates() {
        let blob = build_btf(&[(136, 16, 24)], &[2], 3);
        let mut image = blob.clone();
        image.extend_from_slice(&blob);
        let candidates = find_btf_candidates(&image);
        assert_eq!(candidates.len(), 2);
        assert_eq!(candidates[0].file_offset(), 0);
        assert_eq!(candidates[1].file_offset(), blob.len());
    }

    #[test]
    fn malformed_btf_is_treated_as_unavailable() {
        assert!(find_btf_candidates(BTF_MAGIC_BYTES).is_empty());
    }

    #[test]
    fn rejects_conflicting_load_info_layouts() {
        let blob = build_btf(&[(136, 16, 24), (152, 24, 32)], &[2], 3);
        assert!(
            recover_single_btf(&blob)
                .unwrap_err()
                .to_string()
                .contains("conflicting struct load_info layouts")
        );
    }

    #[test]
    fn rejects_incompatible_load_module_arity() {
        let blob = build_btf(&[(136, 16, 24)], &[2], 2);
        assert!(
            recover_single_btf(&blob)
                .unwrap_err()
                .to_string()
                .contains("load_module has 2 parameters")
        );
    }

    #[test]
    fn missing_abi_records_use_callers_fallback() {
        let blob = build_btf(&[], &[], 0);
        let btf = recover_single_btf(&blob).unwrap();
        assert_eq!(btf.load_info, None);
    }

    #[test]
    fn rejects_conflicting_loading_module_values() {
        let blob = build_btf(&[(136, 16, 24)], &[2, 3], 3);
        assert!(
            recover_single_btf(&blob)
                .unwrap_err()
                .to_string()
                .contains("conflicting LOADING_MODULE values")
        );
    }

    fn push_member(types: &mut Vec<u8>, name: u32, type_id: u32, byte_offset: u32) {
        push_u32(types, name);
        push_u32(types, type_id);
        push_u32(types, byte_offset * 8);
    }

    fn build_sidecar_btf() -> Vec<u8> {
        let mut strings = Strings::new();
        let ulong = strings.add("unsigned long");
        let uint = strings.add("unsigned int");
        let thread_info = strings.add("thread_info");
        let flags = strings.add("flags");
        let mm_struct = strings.add("mm_struct");
        let pgd = strings.add("pgd");
        let cred = strings.add("cred");
        let cred_fields = [
            "usage",
            "uid",
            "gid",
            "suid",
            "sgid",
            "euid",
            "egid",
            "fsuid",
            "fsgid",
            "cap_inheritable",
            "cap_permitted",
            "cap_effective",
            "cap_bset",
            "cap_ambient",
            "security",
        ];
        let cred_names = cred_fields.map(|name| strings.add(name));
        let task_security_struct = strings.add("task_security_struct");
        let sid = strings.add("sid");
        let task_anon = strings.add("task_anon");
        let mm = strings.add("mm");
        let task_struct = strings.add("task_struct");
        let tasks = strings.add("tasks");
        let pid = strings.add("pid");
        let tgid = strings.add("tgid");
        let comm = strings.add("comm");
        let cred_name = strings.add("cred");
        let real_cred = strings.add("real_cred");
        let thread_info_member = strings.add("thread_info");

        let mut types = Vec::new();
        // type 1: unsigned long (8)
        push_type(&mut types, ulong, BTF_KIND_INT, 0, 8);
        push_u32(&mut types, 64);
        // type 2: unsigned int (4)
        push_type(&mut types, uint, BTF_KIND_INT, 0, 4);
        push_u32(&mut types, 32);
        // type 3: struct thread_info
        push_type(&mut types, thread_info, BTF_KIND_STRUCT, 1, 24);
        push_member(&mut types, flags, 2, 0);
        // type 4: struct mm_struct
        push_type(&mut types, mm_struct, BTF_KIND_STRUCT, 1, 64);
        push_member(&mut types, pgd, 1, 8);
        // type 5: struct cred
        push_type(
            &mut types,
            cred,
            BTF_KIND_STRUCT,
            u16::try_from(cred_names.len()).unwrap(),
            128,
        );
        let cred_offsets = [0u32, 4, 8, 12, 16, 20, 24, 28, 32, 40, 48, 56, 64, 72, 80];
        for (index, name) in cred_names.iter().enumerate() {
            let type_id = if (9..=13).contains(&index) { 1 } else { 2 };
            push_member(&mut types, *name, type_id, cred_offsets[index]);
        }
        // type 6: struct task_security_struct (sid at offset 8)
        push_type(&mut types, task_security_struct, BTF_KIND_STRUCT, 1, 32);
        push_member(&mut types, sid, 2, 8);
        // type 7: anonymous helper struct containing mm at offset 0
        push_type(&mut types, task_anon, BTF_KIND_STRUCT, 1, 16);
        push_member(&mut types, mm, 1, 0);
        // type 8: struct task_struct with an anonymous member at offset 40
        push_type(&mut types, task_struct, BTF_KIND_STRUCT, 8, 96);
        push_member(&mut types, tasks, 1, 0);
        push_member(&mut types, pid, 2, 8);
        push_member(&mut types, tgid, 2, 12);
        push_member(&mut types, comm, 2, 16);
        push_member(&mut types, 0, 7, 40);
        push_member(&mut types, cred_name, 1, 48);
        push_member(&mut types, real_cred, 1, 56);
        push_member(&mut types, thread_info_member, 3, 64);

        let mut output = Vec::new();
        output.extend_from_slice(&BTF_MAGIC.to_le_bytes());
        output.push(BTF_VERSION);
        output.push(0);
        push_u32(&mut output, BTF_HEADER_SIZE as u32);
        push_u32(&mut output, 0);
        push_u32(&mut output, u32::try_from(types.len()).unwrap());
        push_u32(&mut output, u32::try_from(types.len()).unwrap());
        push_u32(&mut output, u32::try_from(strings.data.len()).unwrap());
        output.extend_from_slice(&types);
        output.extend_from_slice(&strings.data);
        output
    }

    #[cfg(feature = "sidecar")]
    #[test]
    fn extracts_sidecar_layout_and_roundtrips_profile() {
        let blob = build_sidecar_btf();
        let btf = recover_single_btf(&blob).unwrap();
        let layout = btf.sidecar.expect("sidecar layout");
        assert_eq!(layout.task_size, 96);
        assert_eq!(layout.task_tasks, 0);
        assert_eq!(layout.task_pid, 8);
        assert_eq!(layout.task_tgid, 12);
        assert_eq!(layout.task_comm, 16);
        assert_eq!(layout.task_mm, 40);
        assert_eq!(layout.task_cred, 48);
        assert_eq!(layout.task_real_cred, 56);
        assert_eq!(layout.task_thread_info, 64);
        assert_eq!(layout.task_thread_info_flags, 64);
        assert_eq!(layout.mm_pgd, 8);
        assert_eq!(layout.cred_usage, 0);
        assert_eq!(layout.cred_uid, 4);
        assert_eq!(layout.cred_fsgid, 32);
        assert_eq!(layout.cred_cap_inheritable, 40);
        assert_eq!(layout.cred_cap_ambient, 72);
        assert_eq!(layout.cred_security, 80);
        assert_eq!(layout.selinux_sid, 8);
        assert_eq!(layout.selinux_kind, SIDECAR_SELINUX_TASK);

        let profile = SidecarKernelProfile::from_layout(&layout);
        profile.validate().unwrap();
        let bytes = profile.to_bytes();
        assert_eq!(bytes.len(), 256);
        assert_eq!(&bytes[..4], &SIDECAR_PROFILE_MAGIC.to_le_bytes());
        let parsed = SidecarKernelProfile::from_bytes(&bytes).unwrap();
        assert_eq!(parsed.task_size, 96);
        assert_eq!(parsed.cred_uid, 4);
        assert_eq!(parsed.selinux_sid, 8);
        assert_eq!(parsed.to_bytes(), bytes);

        let mut tampered = bytes;
        tampered[20] ^= 0x01;
        assert!(SidecarKernelProfile::from_bytes(&tampered).is_err());
    }
}
