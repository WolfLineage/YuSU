// SPDX-License-Identifier: GPL-2.0-only

//! Offline boot.img v3/v4 patching for temporary `fastboot boot` sidecar tests.

#![allow(dead_code)]

use std::fmt::Write as _;
use std::fs;
use std::io::Read;

use anyhow::{Context, Result, ensure};

use crate::crc32c::{crc32c, crc32c_update};
use crate::lkm_image::{SIDECAR_ANCHORS_MAGIC, SidecarKaslrAnchors};
use crate::lkm_image_btf::{SIDECAR_PROFILE_MAGIC, SidecarKernelProfile};
use crate::sidecar_fdt::SidecarLayoutPlan;

pub const SIDECAR_MANIFEST_MAGIC: u32 = 0x4e41_4d53;
pub const SIDECAR_MANIFEST_VERSION: u32 = 1;
pub const SIDECAR_MANIFEST_SIZE: usize = 512;
pub const SIDECAR_MANIFEST_FLAG_FAILOVER: u32 = 1;
pub const SIDECAR_OUTER_META_MAGIC: u32 = 0x534f_4d54;
pub const SIDECAR_OUTER_META_VERSION: u32 = 1;
pub const SIDECAR_OUTER_META_OFFSET: usize = 0x40;
pub const SIDECAR_OUTER_ENTRY_OFFSET: usize = 0x80;
pub const SIDECAR_ARM64_IMAGE_MAGIC: u32 = 0x644d_5241;
pub const SIDECAR_OUTER_MAX_SIZE: usize = 0x1_0000;
pub const SIDECAR_INNER_MAX_SIZE: usize = 0x10_0000;
pub const SIDECAR_DTB_MAX_SIZE: usize = 2 * 1024 * 1024;
const BOOT_IMAGE_HEADER_SIZE: usize = 4096;
const BOOT_HEADER_MIN_SIZE: u32 = 1580;
const BOOT_HEADER_V4_SIZE: u32 = 1584;
const BOOT_MAGIC: &[u8; 8] = b"ANDROID!";

const OUTER_FIRMWARE: &[u8] = include_bytes!("../../../sidecar/build/sidecar_outer.bin");
const INNER_FIRMWARE: &[u8] = include_bytes!("../../../sidecar/build/sidecar_inner.bin");

#[derive(Debug)]
pub struct PatchParams<'a> {
    pub boot_image: &'a [u8],
    pub profile: &'a SidecarKernelProfile,
    pub anchors: &'a SidecarKaslrAnchors,
    pub auth_key: &'a [u8; 32],
    pub plan: &'a SidecarLayoutPlan,
    pub dtb: &'a [u8],
    pub authorized_uid: u32,
    pub failover: bool,
}

#[derive(Clone, Debug)]
pub struct PatchReport {
    pub patched: Vec<u8>,
    pub version: u32,
    pub entry_offset: u32,
    pub original_instruction: u32,
    pub trampoline_instruction: u32,
    pub append_offset: u32,
    pub outer_offset: u32,
    pub inner_offset: u32,
    pub manifest_offset: u32,
    pub manifest: [u8; SIDECAR_MANIFEST_SIZE],
    pub key_hex: String,
}

const fn align_up_usize(value: usize, alignment: usize) -> usize {
    (value + alignment - 1) & !(alignment - 1)
}

fn read_u32_le(data: &[u8], offset: usize) -> Result<u32> {
    let bytes = data
        .get(offset..offset + 4)
        .context("truncated little-endian u32")?;
    Ok(u32::from_le_bytes([bytes[0], bytes[1], bytes[2], bytes[3]]))
}

fn write_u32_le(data: &mut [u8], offset: usize, value: u32) -> Result<()> {
    let target = data
        .get_mut(offset..offset + 4)
        .context("truncated little-endian u32 target")?;
    target.copy_from_slice(&value.to_le_bytes());
    Ok(())
}

/// Result of parsing the kernel blob of a boot image.
#[derive(Clone, Debug)]
pub struct BootImageInfo {
    pub version: u32,
    pub kernel: Vec<u8>,
    pub tail: Vec<u8>,
}

/// Parses boot image header v3/v4 and returns the kernel blob and post-kernel tail.
pub fn parse_boot_image(boot: &[u8]) -> Result<BootImageInfo> {
    ensure!(
        boot.len() >= BOOT_IMAGE_HEADER_SIZE + 8,
        "boot image too small ({} bytes)",
        boot.len()
    );
    ensure!(&boot[..8] == BOOT_MAGIC, "invalid Android boot image magic");
    let kernel_size = read_u32_le(boot, 8)? as usize;
    let header_size = read_u32_le(boot, 0x14)?;
    let version = read_u32_le(boot, 0x28)?;
    ensure!(
        version == 3 || version == 4,
        "unsupported boot header version {version}"
    );
    ensure!(
        header_size >= BOOT_HEADER_MIN_SIZE,
        "boot header size {header_size} too small"
    );
    if version == 4 {
        ensure!(
            header_size >= BOOT_HEADER_V4_SIZE,
            "boot v4 header size {header_size} too small"
        );
    }
    ensure!(
        header_size as usize <= BOOT_IMAGE_HEADER_SIZE,
        "boot header size {header_size} exceeds page"
    );
    let kernel_end = BOOT_IMAGE_HEADER_SIZE
        .checked_add(kernel_size)
        .context("boot image kernel size overflow")?;
    ensure!(
        kernel_end <= boot.len(),
        "boot image kernel ({kernel_size} bytes) exceeds file"
    );
    let aligned_kernel_end = BOOT_IMAGE_HEADER_SIZE
        .checked_add(align_up_usize(kernel_size.max(1), 4096))
        .context("boot image kernel alignment overflow")?;
    ensure!(
        aligned_kernel_end <= boot.len(),
        "boot image padded kernel exceeds file"
    );
    Ok(BootImageInfo {
        version,
        kernel: boot[BOOT_IMAGE_HEADER_SIZE..kernel_end].to_vec(),
        tail: boot[aligned_kernel_end..].to_vec(),
    })
}

/// Extracts the kernel blob from a boot image v3/v4.
pub fn extract_kernel_from_boot_image(boot: &[u8]) -> Result<Vec<u8>> {
    Ok(parse_boot_image(boot)?.kernel)
}

/// Encodes an unconditional ARM64 `B` instruction from `source` to `target`.
pub fn encode_branch_offset(delta_bytes: i64) -> Result<u32> {
    ensure!(
        delta_bytes % 4 == 0,
        "ARM64 branch target delta {delta_bytes} is not 4-byte aligned"
    );
    ensure!(
        (-(1i64 << 27)..(1i64 << 27)).contains(&delta_bytes),
        "ARM64 branch target delta {delta_bytes} is out of ±128 MiB range"
    );
    let imm26 = ((delta_bytes >> 2) as i32) as u32 & 0x03ff_ffff;
    Ok(0x1400_0000 | imm26)
}

/// Decodes an unconditional ARM64 `B` instruction to its byte delta.
pub fn decode_branch_offset(word: u32) -> Result<i64> {
    ensure!(
        word & 0xfc00_0000 == 0x1400_0000,
        "instruction 0x{word:08x} is not an unconditional ARM64 B"
    );
    let imm26 = (word & 0x03ff_ffff) as i32;
    let signed = (imm26 << 6) >> 6;
    Ok(i64::from(signed) * 4)
}

/// Patches the kernel entry instruction at `entry_offset` to branch to
/// `target_offset` within the kernel blob, returning the original instruction.
pub fn encode_entry_trampoline(
    kernel: &mut [u8],
    entry_offset: usize,
    target_offset: usize,
) -> Result<u32> {
    ensure!(
        entry_offset == 0 || entry_offset == 4,
        "kernel entry offset must be 0 or 4, got {entry_offset}"
    );
    ensure!(
        target_offset.is_multiple_of(4),
        "trampoline target offset must be 4-byte aligned"
    );
    ensure!(
        entry_offset + 4 <= kernel.len() && target_offset + 4 <= kernel.len(),
        "trampoline offsets outside kernel"
    );
    let original = read_u32_le(kernel, entry_offset)?;
    let delta = i64::try_from(target_offset)? - i64::try_from(entry_offset)?;
    let branch = encode_branch_offset(delta)?;
    write_u32_le(kernel, entry_offset, branch)?;
    Ok(original)
}

/// Restores the original instruction at the kernel entry offset.
pub fn restore_entry_trampoline(
    kernel: &mut [u8],
    entry_offset: usize,
    original_instruction: u32,
) -> Result<()> {
    ensure!(
        entry_offset == 0 || entry_offset == 4,
        "kernel entry offset must be 0 or 4"
    );
    write_u32_le(kernel, entry_offset, original_instruction)
}

fn validate_firmware(outer: &[u8], inner: &[u8]) -> Result<()> {
    for (name, blob, max_size) in [
        ("outer", outer, SIDECAR_OUTER_MAX_SIZE),
        ("inner", inner, SIDECAR_INNER_MAX_SIZE),
    ] {
        ensure!(
            blob.len() >= 0x40 && blob.len() <= max_size,
            "sidecar {name} firmware size {} invalid (max {max_size})",
            blob.len()
        );
        let magic = read_u32_le(blob, 0x38)?;
        ensure!(
            magic == SIDECAR_ARM64_IMAGE_MAGIC,
            "sidecar {name} firmware has invalid ARM64 Image magic 0x{magic:08x}"
        );
        let image_size =
            u64::from_le_bytes(blob[0x10..0x18].try_into().expect("arm64 image_size field"));
        ensure!(
            image_size > 0 && image_size as usize <= max_size,
            "sidecar {name} firmware image_size {image_size} invalid"
        );
    }
    Ok(())
}

/// Builds the 512-byte sidecar manifest shared with the C bootloader/resident.
#[allow(clippy::too_many_arguments)]
pub fn build_manifest(
    profile: &SidecarKernelProfile,
    anchors: &SidecarKaslrAnchors,
    auth_key: &[u8; 32],
    plan: &SidecarLayoutPlan,
    inner_size: usize,
    inner_crc32c: u32,
    outer_size: usize,
    outer_crc32c: u32,
    dtb_size: usize,
    dtb_crc32c: u32,
    authorized_uid: u32,
    failover: bool,
) -> Result<[u8; SIDECAR_MANIFEST_SIZE]> {
    ensure!(
        outer_size <= SIDECAR_OUTER_MAX_SIZE && inner_size <= SIDECAR_INNER_MAX_SIZE,
        "firmware exceeds manifest limits"
    );
    ensure!(
        auth_key.iter().any(|byte| *byte != 0),
        "sidecar auth key must be non-zero"
    );
    let profile_bytes = profile.to_bytes();
    let anchors_bytes = anchors.to_bytes();
    let mut manifest = [0u8; SIDECAR_MANIFEST_SIZE];
    manifest[0..4].copy_from_slice(&SIDECAR_MANIFEST_MAGIC.to_le_bytes());
    manifest[4..8].copy_from_slice(&SIDECAR_MANIFEST_VERSION.to_le_bytes());
    manifest[8..12].copy_from_slice(&(SIDECAR_MANIFEST_SIZE as u32).to_le_bytes());
    let flags = if failover {
        SIDECAR_MANIFEST_FLAG_FAILOVER
    } else {
        0
    };
    manifest[12..16].copy_from_slice(&flags.to_le_bytes());
    manifest[16..24].copy_from_slice(&plan.reserved_base.to_le_bytes());
    manifest[24..32].copy_from_slice(&plan.reserved_size.to_le_bytes());
    manifest[32..40].copy_from_slice(&plan.dtb_addr.to_le_bytes());
    manifest[40..44].copy_from_slice(&authorized_uid.to_le_bytes());
    manifest[44..48].copy_from_slice(&(inner_size as u32).to_le_bytes());
    manifest[48..52].copy_from_slice(&inner_crc32c.to_le_bytes());
    manifest[52..56].copy_from_slice(&(outer_size as u32).to_le_bytes());
    manifest[56..60].copy_from_slice(&outer_crc32c.to_le_bytes());
    manifest[60..64].copy_from_slice(&0x40u32.to_le_bytes());
    manifest[64..68].copy_from_slice(&(dtb_size as u32).to_le_bytes());
    manifest[68..72].copy_from_slice(&dtb_crc32c.to_le_bytes());
    manifest[80..336].copy_from_slice(&profile_bytes);
    manifest[336..464].copy_from_slice(&anchors_bytes);
    manifest[464..496].copy_from_slice(auth_key);
    let mut state = !0u32;
    state = crc32c_update(state, &manifest[..496]);
    state = crc32c_update(state, &manifest[500..]);
    manifest[496..500].copy_from_slice(&(!state).to_le_bytes());
    Ok(manifest)
}

/// Patches a boot image v3/v4 kernel blob with sidecar firmware, manifest, and
/// a branch trampoline at offset 0 or 4. Returns the patched boot image.
pub fn patch_boot_image(params: &PatchParams<'_>) -> Result<PatchReport> {
    let boot = parse_boot_image(params.boot_image)?;
    let outer = OUTER_FIRMWARE;
    let inner = INNER_FIRMWARE;
    validate_firmware(outer, inner)?;
    ensure!(
        params.dtb.len() <= SIDECAR_DTB_MAX_SIZE,
        "DTB image too large for sidecar relocation area"
    );
    ensure!(
        params.plan.reserved_size >= 4 * 1024 * 1024
            && params.plan.reserved_size <= 6 * 1024 * 1024
            && params.plan.reserved_size.is_multiple_of(2 * 1024 * 1024),
        "sidecar reservation must be 4..=6 MiB and 2 MiB aligned"
    );
    ensure!(
        params.plan.reserved_base.is_multiple_of(2 * 1024 * 1024),
        "sidecar reservation base must be 2 MiB aligned"
    );
    ensure!(
        params.plan.dtb_addr == params.plan.reserved_base + 2 * 1024 * 1024,
        "sidecar DTB address must equal reserved_base + 2 MiB"
    );
    ensure!(
        params.profile.magic == SIDECAR_PROFILE_MAGIC
            && params.profile.version == 1
            && params.profile.size == 256,
        "invalid sidecar kernel profile header"
    );
    ensure!(
        params.anchors.magic == SIDECAR_ANCHORS_MAGIC
            && params.anchors.version == 1
            && params.anchors.size == 128,
        "invalid sidecar KASLR anchors header"
    );
    ensure!(
        boot.kernel.len() >= 0x40,
        "kernel too small to contain an ARM64 Image header"
    );
    ensure!(
        read_u32_le(&boot.kernel, 0x38)? == SIDECAR_ARM64_IMAGE_MAGIC,
        "kernel blob missing ARM64 Image magic"
    );
    let entry_offset = if boot.kernel.len() >= 2 && &boot.kernel[..2] == b"MZ" {
        4usize
    } else {
        0usize
    };
    let target_offset = align_up_usize(boot.kernel.len(), 4096);
    let append_offset = u32::try_from(target_offset).context("kernel blob exceeds 4 GiB")?;
    let original_instruction = read_u32_le(&boot.kernel, entry_offset)?;
    let outer_offset = target_offset;
    let inner_offset = align_up_usize(outer_offset + outer.len(), 4096);
    let manifest_offset = align_up_usize(inner_offset + inner.len(), 16);
    let total_kernel = manifest_offset + SIDECAR_MANIFEST_SIZE;
    let mut kernel_blob = vec![0u8; total_kernel];
    kernel_blob[..boot.kernel.len()].copy_from_slice(&boot.kernel);
    let encoded_original = encode_entry_trampoline(
        &mut kernel_blob,
        entry_offset,
        outer_offset + SIDECAR_OUTER_ENTRY_OFFSET,
    )?;
    ensure!(
        encoded_original == original_instruction,
        "kernel entry instruction changed unexpectedly"
    );
    let trampoline_instruction = read_u32_le(&kernel_blob, entry_offset)?;
    let expected_delta =
        i64::try_from(outer_offset + SIDECAR_OUTER_ENTRY_OFFSET)? - i64::try_from(entry_offset)?;
    ensure!(
        decode_branch_offset(trampoline_instruction)? == expected_delta,
        "trampoline encoding mismatch"
    );

    // Patch outer metadata with kernel-relative offsets.
    let mut outer_patched = outer.to_vec();
    let meta = &mut outer_patched[SIDECAR_OUTER_META_OFFSET..SIDECAR_OUTER_META_OFFSET + 32];
    meta[0..4].copy_from_slice(&SIDECAR_OUTER_META_MAGIC.to_le_bytes());
    meta[4..8].copy_from_slice(&SIDECAR_OUTER_META_VERSION.to_le_bytes());
    meta[8..12].copy_from_slice(&append_offset.to_le_bytes());
    meta[12..16].copy_from_slice(&(entry_offset as u32).to_le_bytes());
    meta[16..20].copy_from_slice(&original_instruction.to_le_bytes());
    meta[20..24].copy_from_slice(&(u32::try_from(inner_offset)?).to_le_bytes());
    meta[24..28].copy_from_slice(&(u32::try_from(manifest_offset)?).to_le_bytes());
    meta[28..32].copy_from_slice(&u32::from(params.failover).to_le_bytes());
    let outer_crc = crc32c(&outer_patched);
    let inner_crc = crc32c(inner);
    let dtb_crc = crc32c(params.dtb);
    let manifest = build_manifest(
        params.profile,
        params.anchors,
        params.auth_key,
        params.plan,
        inner.len(),
        inner_crc,
        outer_patched.len(),
        outer_crc,
        params.dtb.len(),
        dtb_crc,
        params.authorized_uid,
        params.failover,
    )?;
    kernel_blob[outer_offset..outer_offset + outer_patched.len()].copy_from_slice(&outer_patched);
    kernel_blob[inner_offset..inner_offset + inner.len()].copy_from_slice(inner);
    kernel_blob[manifest_offset..manifest_offset + SIDECAR_MANIFEST_SIZE]
        .copy_from_slice(&manifest);

    let mut patched = Vec::with_capacity(
        BOOT_IMAGE_HEADER_SIZE + align_up_usize(kernel_blob.len(), 4096) + boot.tail.len(),
    );
    patched.extend_from_slice(&params.boot_image[..BOOT_IMAGE_HEADER_SIZE]);
    write_u32_le(&mut patched, 8, u32::try_from(kernel_blob.len())?)?;
    patched.extend_from_slice(&kernel_blob);
    let pad = align_up_usize(kernel_blob.len(), 4096) - kernel_blob.len();
    patched.resize(patched.len() + pad, 0);
    patched.extend_from_slice(&boot.tail);
    let mut key_hex = String::with_capacity(64);
    for byte in params.auth_key {
        let _ = write!(key_hex, "{byte:02x}");
    }
    Ok(PatchReport {
        patched,
        version: boot.version,
        entry_offset: entry_offset as u32,
        original_instruction,
        trampoline_instruction: read_u32_le(&kernel_blob, entry_offset)?,
        append_offset,
        outer_offset: outer_offset as u32,
        inner_offset: inner_offset as u32,
        manifest_offset: manifest_offset as u32,
        manifest,
        key_hex,
    })
}

/// Generates a random 32-byte auth key from `/dev/urandom`.
pub fn random_auth_key() -> Result<[u8; 32]> {
    let mut file = fs::File::open("/dev/urandom").context("failed to open /dev/urandom")?;
    let mut key = [0u8; 32];
    file.read_exact(&mut key)
        .context("failed to read 32 random bytes")?;
    ensure!(
        key.iter().any(|byte| *byte != 0),
        "random key was all zeros"
    );
    Ok(key)
}

/// Encodes bytes as lowercase hex.
pub fn to_hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        let _ = write!(out, "{byte:02x}");
    }
    out
}

/// Rejects anything but writing an image file; flashing a partition is never
/// performed by this module.
pub fn describe_flash_safety(output_path: &str) -> String {
    format!("patched image written to {output_path}; test only with: fastboot boot {output_path}")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_profile() -> SidecarKernelProfile {
        SidecarKernelProfile {
            magic: SIDECAR_PROFILE_MAGIC,
            version: 1,
            size: 256,
            flags: 0,
            task_size: 0x1000,
            task_tasks: 0x100,
            task_pid: 0x200,
            task_tgid: 0x204,
            task_comm: 0x300,
            task_comm_size: 16,
            task_mm: 0x400,
            task_cred: 0x408,
            task_real_cred: 0x410,
            task_thread_info: 0x418,
            task_thread_info_flags: 0x420,
            mm_size: 0x300,
            mm_pgd: 0x100,
            cred_size: 0x180,
            cred_usage: 0,
            cred_uid: 4,
            cred_gid: 8,
            cred_suid: 12,
            cred_sgid: 16,
            cred_euid: 20,
            cred_egid: 24,
            cred_fsuid: 28,
            cred_fsgid: 32,
            cred_cap_inheritable: 48,
            cred_cap_permitted: 56,
            cred_cap_effective: 64,
            cred_cap_bset: 72,
            cred_cap_ambient: 80,
            cred_security: 136,
            selinux_sid: 4,
            selinux_kind: 2,
            uid_size: 4,
            cap_size: 8,
            sid_size: 4,
            reserved0: [0; 6],
            checksum: 0,
            reserved: [0; 156],
        }
    }

    fn sample_anchors() -> SidecarKaslrAnchors {
        SidecarKaslrAnchors {
            magic: SIDECAR_ANCHORS_MAGIC,
            version: 1,
            size: 128,
            flags: 0,
            text_addr: 0xffff_8000_0800_0000,
            init_task_addr: 0xffff_8000_0900_0000,
            kimage_voffset_addr: 0xffff_8000_0a00_0000,
            memstart_addr_addr: 0xffff_8000_0b00_0000,
            swapper_pg_dir_addr: 0,
            image_size: 0x200_0000,
            page_offset: crate::lkm_image::SIDECAR_DEFAULT_PAGE_OFFSET,
            reserved0: [0; 2],
            checksum: 0,
            reserved: [0; 36],
        }
    }

    fn sample_plan() -> SidecarLayoutPlan {
        SidecarLayoutPlan {
            reserved_base: 0x9000_0000,
            reserved_size: 4 * 1024 * 1024,
            dtb_addr: 0x9020_0000,
            ram_base: 0x8000_0000,
            ram_size: 0x2000_0000,
        }
    }

    fn make_boot_image(version: u32, kernel: &[u8], tail: &[u8]) -> Vec<u8> {
        let mut header = vec![0u8; BOOT_IMAGE_HEADER_SIZE];
        header[..8].copy_from_slice(BOOT_MAGIC);
        header[8..12].copy_from_slice(&(kernel.len() as u32).to_le_bytes());
        let header_size = if version == 4 {
            BOOT_HEADER_V4_SIZE
        } else {
            BOOT_HEADER_MIN_SIZE + 4
        };
        header[0x14..0x18].copy_from_slice(&header_size.to_le_bytes());
        header[0x28..0x2c].copy_from_slice(&version.to_le_bytes());
        let mut image = header;
        image.extend_from_slice(kernel);
        let aligned = align_up_usize(kernel.len(), 4096);
        image.resize(BOOT_IMAGE_HEADER_SIZE + aligned, 0);
        image.extend_from_slice(tail);
        image
    }

    fn make_kernel(mz: bool) -> Vec<u8> {
        let mut kernel = vec![0u8; 0x3000];
        if mz {
            kernel[0..2].copy_from_slice(b"MZ");
            kernel[4..8].copy_from_slice(&0xd503_201fu32.to_le_bytes());
        } else {
            kernel[0..4].copy_from_slice(&0xd503_201fu32.to_le_bytes());
        }
        kernel[0x10..0x18].copy_from_slice(&0x2000u64.to_le_bytes());
        kernel[0x38..0x3c].copy_from_slice(&SIDECAR_ARM64_IMAGE_MAGIC.to_le_bytes());
        kernel
    }

    #[test]
    fn branch_encoding_roundtrip_and_range() {
        for delta in [0x1000i64, -0x1000, 0x7ff_fffc, -0x800_0000] {
            let word = encode_branch_offset(delta).unwrap();
            assert_eq!(decode_branch_offset(word).unwrap(), delta);
        }
        assert!(encode_branch_offset(2).is_err());
        assert!(encode_branch_offset(1 << 28).is_err());
        assert!(decode_branch_offset(0xd503_201f).is_err());
    }

    #[test]
    fn trampoline_offsets_zero_and_four_restore() {
        for (entry, _original) in [(0usize, 0xd503_201fu32), (4usize, 0xd503_201fu32)] {
            let mut kernel = make_kernel(entry == 4);
            let saved = read_u32_le(&kernel, entry).unwrap();
            let original_word = encode_entry_trampoline(&mut kernel, entry, 0x2800).unwrap();
            assert_eq!(original_word, saved);
            let word = read_u32_le(&kernel, entry).unwrap();
            let target = entry as i64 + decode_branch_offset(word).unwrap();
            assert_eq!(target, 0x2800);
            restore_entry_trampoline(&mut kernel, entry, original_word).unwrap();
            assert_eq!(read_u32_le(&kernel, entry).unwrap(), original_word);
        }
        let mut short = vec![0u8; 8];
        assert!(encode_entry_trampoline(&mut short, 0, 0x10000).is_err());
    }

    #[test]
    fn parses_boot_v3_v4_and_patches_tail() {
        for version in [3u32, 4u32] {
            let kernel = make_kernel(false);
            let tail = vec![0x5au8; 4096];
            let boot = make_boot_image(version, &kernel, &tail);
            let info = parse_boot_image(&boot).unwrap();
            assert_eq!(info.version, version);
            assert_eq!(info.kernel, kernel);
            assert_eq!(info.tail, tail);
        }
        let mut bad = make_boot_image(3, &make_kernel(false), &[]);
        bad[0] = b'X';
        assert!(parse_boot_image(&bad).is_err());
    }

    #[test]
    fn patch_boot_image_embeds_firmware_and_manifest() {
        for (version, mz) in [(3u32, false), (4u32, true)] {
            let kernel = make_kernel(mz);
            let original_word = read_u32_le(&kernel, if mz { 4 } else { 0 }).unwrap();
            let boot = make_boot_image(version, &kernel, b"TAIL");
            let plan = sample_plan();
            let key = [0x42u8; 32];
            let profile = sample_profile();
            let anchors = sample_anchors();
            let dtb = vec![0x11u8; 64];
            let params = PatchParams {
                boot_image: &boot,
                profile: &profile,
                anchors: &anchors,
                auth_key: &key,
                plan: &plan,
                dtb: &dtb,
                authorized_uid: 1000,
                failover: true,
            };
            let report = patch_boot_image(&params).unwrap();
            assert_eq!(report.version, version);
            assert_eq!(report.entry_offset, if mz { 4 } else { 0 });
            assert_eq!(report.original_instruction, original_word);
            let info = parse_boot_image(&report.patched).unwrap();
            assert_eq!(info.tail, b"TAIL");
            // Trampoline jumps to appended outer firmware entry (outer + 0x80).
            let entry_offset = report.entry_offset as usize;
            let word = read_u32_le(&info.kernel, entry_offset).unwrap();
            let target = entry_offset as i64 + decode_branch_offset(word).unwrap();
            assert_eq!(target, i64::from(report.append_offset) + 0x80);
            // Outer firmware bytes and meta are embedded at append_offset.
            let outer = &info.kernel[report.append_offset as usize
                ..report.append_offset as usize + OUTER_FIRMWARE.len()];
            assert_eq!(&outer[..8], &OUTER_FIRMWARE[..8]);
            assert_eq!(
                read_u32_le(outer, SIDECAR_OUTER_META_OFFSET).unwrap(),
                SIDECAR_OUTER_META_MAGIC
            );
            assert_eq!(
                read_u32_le(outer, SIDECAR_OUTER_META_OFFSET + 12).unwrap(),
                report.entry_offset
            );
            let inner_bytes = &info.kernel
                [report.inner_offset as usize..report.inner_offset as usize + INNER_FIRMWARE.len()];
            assert_eq!(inner_bytes, INNER_FIRMWARE);
            let manifest = &report.manifest;
            assert_eq!(read_u32_le(manifest, 0).unwrap(), SIDECAR_MANIFEST_MAGIC);
            assert_eq!(
                read_u32_le(manifest, 12).unwrap(),
                SIDECAR_MANIFEST_FLAG_FAILOVER
            );
            assert_eq!(manifest[464..496], key);
            // Manifest checksum verifies using the same skip rule as the C side.
            let stored = read_u32_le(manifest, 496).unwrap();
            let mut state = !0u32;
            state = crc32c_update(state, &manifest[..496]);
            state = crc32c_update(state, &manifest[500..]);
            assert_eq!(!state, stored);
            // Restoring the entry instruction returns the original kernel word.
            let mut restored = info.kernel.clone();
            restore_entry_trampoline(&mut restored, entry_offset, report.original_instruction)
                .unwrap();
            assert_eq!(read_u32_le(&restored, entry_offset).unwrap(), original_word);
            assert!(describe_flash_safety("out.img").contains("fastboot boot"));
        }
    }

    #[test]
    fn rejects_invalid_inputs() {
        let boot = make_boot_image(3, &make_kernel(false), &[]);
        let profile = sample_profile();
        let anchors = sample_anchors();
        let key = [0x11u8; 32];
        let mut plan = sample_plan();
        let dtb = [];
        let params = PatchParams {
            boot_image: &boot,
            profile: &profile,
            anchors: &anchors,
            auth_key: &key,
            plan: &plan,
            dtb: &dtb,
            authorized_uid: 0,
            failover: true,
        };
        assert!(patch_boot_image(&params).is_ok());
        let plan_bad = SidecarLayoutPlan {
            reserved_base: 0x8000_0001,
            ..sample_plan()
        };
        let bad_plan_params = PatchParams {
            boot_image: &boot,
            profile: &profile,
            anchors: &anchors,
            auth_key: &key,
            plan: &plan_bad,
            dtb: &dtb,
            authorized_uid: 0,
            failover: true,
        };
        assert!(patch_boot_image(&bad_plan_params).is_err());
        let mut bad_key = [0u8; 32];
        let plan_ok = sample_plan();
        let bad_params = PatchParams {
            boot_image: &boot,
            profile: &profile,
            anchors: &anchors,
            auth_key: &bad_key,
            plan: &plan_ok,
            dtb: &dtb,
            authorized_uid: 0,
            failover: true,
        };
        assert!(patch_boot_image(&bad_params).is_err());
        bad_key[0] = 1;
        let manifest = build_manifest(
            &profile,
            &anchors,
            &bad_key,
            &plan_ok,
            INNER_FIRMWARE.len(),
            crc32c(INNER_FIRMWARE),
            OUTER_FIRMWARE.len(),
            crc32c(OUTER_FIRMWARE),
            dtb.len(),
            crc32c(&dtb),
            0,
            true,
        )
        .unwrap();
        assert_eq!(read_u32_le(&manifest, 0).unwrap(), SIDECAR_MANIFEST_MAGIC);
        assert_eq!(to_hex(&[0x0a, 0xff]), "0aff");
        assert!(random_auth_key().unwrap().iter().any(|byte| *byte != 0));
    }
}
