// SPDX-License-Identifier: GPL-2.0-only

//! Dual-slot atomic startup ledger with precise quarantine.
//!
//! Mirrors the reference design's two-slot commit (generation + CRC32C +
//! write/sync_all/rename/dir-sync) and isolates only the single suspect module
//! or kernel feature after two consecutive boots that did not reach
//! `boot-completed`.

use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use anyhow::{Context, Result, bail};

use crate::crc32c::crc32c;

const LEDGER_MAGIC: &[u8; 8] = b"KSULEDG1";
const LEDGER_VERSION: u32 = 1;
const LEDGER_HEADER_SIZE: usize = 28;
const MAX_LEDGER_PAYLOAD: usize = 512 * 1024;
const SLOT_NAMES: [&str; 2] = ["ledger.slot0", "ledger.slot1"];
const QUARANTINE_REASON: &str = "auto-quarantined after 2 consecutive boots without boot-completed";
const FAILURE_THRESHOLD: u32 = 2;

static TEMP_COUNTER: AtomicU64 = AtomicU64::new(0);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SuspectKind {
    Module,
    Feature,
}

impl SuspectKind {
    const fn to_byte(self) -> u8 {
        match self {
            Self::Module => 1,
            Self::Feature => 2,
        }
    }

    const fn from_byte(byte: u8) -> Option<Self> {
        match byte {
            1 => Some(Self::Module),
            2 => Some(Self::Feature),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Suspect {
    pub kind: SuspectKind,
    pub id: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Quarantined {
    pub kind: SuspectKind,
    pub id: String,
    pub reason: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Ledger {
    pub generation: u64,
    pub boot_stable: bool,
    pub pending_suspect: Option<Suspect>,
    pub pending_failures: u32,
    pub quarantined: Vec<Quarantined>,
}

impl Default for Ledger {
    fn default() -> Self {
        Self {
            generation: 0,
            boot_stable: true,
            pending_suspect: None,
            pending_failures: 0,
            quarantined: Vec::new(),
        }
    }
}

fn put_u16(out: &mut Vec<u8>, value: usize) -> Result<()> {
    let value = u16::try_from(value).context("ledger string too long")?;
    out.extend_from_slice(&value.to_le_bytes());
    Ok(())
}

fn put_string(out: &mut Vec<u8>, value: &str) -> Result<()> {
    put_u16(out, value.len())?;
    out.extend_from_slice(value.as_bytes());
    Ok(())
}

fn take_u16(data: &[u8], pos: &mut usize) -> Result<u16> {
    let end = pos.checked_add(2).context("ledger offset overflow")?;
    let slice = data
        .get(*pos..end)
        .context("truncated ledger string length")?;
    *pos = end;
    Ok(u16::from_le_bytes([slice[0], slice[1]]))
}

fn take_u32(data: &[u8], pos: &mut usize) -> Result<u32> {
    let end = pos.checked_add(4).context("ledger offset overflow")?;
    let slice = data.get(*pos..end).context("truncated ledger u32")?;
    *pos = end;
    Ok(u32::from_le_bytes([slice[0], slice[1], slice[2], slice[3]]))
}

fn take_string(data: &[u8], pos: &mut usize) -> Result<String> {
    let len = usize::from(take_u16(data, pos)?);
    let end = pos.checked_add(len).context("ledger string overflow")?;
    let slice = data.get(*pos..end).context("truncated ledger string")?;
    *pos = end;
    String::from_utf8(slice.to_vec()).context("ledger string is not UTF-8")
}

fn encode_payload(ledger: &Ledger) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    out.push(u8::from(ledger.boot_stable));
    if let Some(suspect) = &ledger.pending_suspect {
        out.push(suspect.kind.to_byte());
        put_string(&mut out, &suspect.id)?;
    } else {
        out.push(0);
        put_u16(&mut out, 0)?;
    }
    out.extend_from_slice(&ledger.pending_failures.to_le_bytes());
    let count = u32::try_from(ledger.quarantined.len()).context("too many quarantine entries")?;
    out.extend_from_slice(&count.to_le_bytes());
    for entry in &ledger.quarantined {
        out.push(entry.kind.to_byte());
        put_string(&mut out, &entry.id)?;
        put_string(&mut out, &entry.reason)?;
    }
    Ok(out)
}

fn decode_payload(data: &[u8]) -> Result<Ledger> {
    if data.is_empty() {
        bail!("empty ledger payload");
    }
    let mut pos = 0;
    let boot_stable = match data[pos] {
        0 => false,
        1 => true,
        other => bail!("invalid boot_stable byte {other}"),
    };
    pos += 1;
    let kind_byte = *data.get(pos).context("truncated pending_suspect kind")?;
    pos += 1;
    let pending_id = take_string(data, &mut pos)?;
    let pending_suspect = if let Some(kind) = SuspectKind::from_byte(kind_byte) {
        Some(Suspect {
            kind,
            id: pending_id,
        })
    } else {
        if kind_byte != 0 {
            bail!("invalid pending_suspect kind {kind_byte}");
        }
        None
    };
    let pending_failures = take_u32(data, &mut pos)?;
    let count = take_u32(data, &mut pos)?;
    if count as usize > 4096 {
        bail!("ledger quarantine table is too large");
    }
    let mut quarantined = Vec::with_capacity(count as usize);
    for _ in 0..count {
        let kind_byte = *data.get(pos).context("truncated quarantined kind")?;
        pos += 1;
        let kind = SuspectKind::from_byte(kind_byte)
            .with_context(|| format!("invalid quarantined kind {kind_byte}"))?;
        let id = take_string(data, &mut pos)?;
        let reason = take_string(data, &mut pos)?;
        quarantined.push(Quarantined { kind, id, reason });
    }
    if pos != data.len() {
        bail!("trailing bytes in ledger payload");
    }
    Ok(Ledger {
        generation: 0,
        boot_stable,
        pending_suspect,
        pending_failures,
        quarantined,
    })
}

fn encode_slot(generation: u64, payload: &[u8]) -> Result<Vec<u8>> {
    if payload.len() > MAX_LEDGER_PAYLOAD {
        bail!("ledger payload too large");
    }
    let payload_len = u32::try_from(payload.len()).context("ledger payload length overflow")?;
    let mut out = Vec::with_capacity(LEDGER_HEADER_SIZE + payload.len());
    out.extend_from_slice(LEDGER_MAGIC);
    out.extend_from_slice(&LEDGER_VERSION.to_le_bytes());
    out.extend_from_slice(&generation.to_le_bytes());
    out.extend_from_slice(&payload_len.to_le_bytes());
    out.extend_from_slice(&crc32c(payload).to_le_bytes());
    out.extend_from_slice(payload);
    Ok(out)
}

fn decode_slot(data: &[u8]) -> Result<Ledger> {
    if data.len() < LEDGER_HEADER_SIZE {
        bail!("ledger slot is truncated");
    }
    if &data[..8] != LEDGER_MAGIC {
        bail!("bad ledger magic");
    }
    let version = u32::from_le_bytes(data[8..12].try_into()?);
    if version != LEDGER_VERSION {
        bail!("unsupported ledger version {version}");
    }
    let generation = u64::from_le_bytes(data[12..20].try_into()?);
    let payload_len = u32::from_le_bytes(data[20..24].try_into()?) as usize;
    let expected_crc = u32::from_le_bytes(data[24..28].try_into()?);
    if payload_len > MAX_LEDGER_PAYLOAD || data.len() != LEDGER_HEADER_SIZE + payload_len {
        bail!("ledger slot length mismatch");
    }
    let payload = &data[LEDGER_HEADER_SIZE..];
    let actual_crc = crc32c(payload);
    if actual_crc != expected_crc {
        bail!("ledger CRC32C mismatch: expected 0x{expected_crc:08x}, got 0x{actual_crc:08x}");
    }
    let mut ledger = decode_payload(payload)?;
    ledger.generation = generation;
    Ok(ledger)
}

fn sync_dir(dir: &Path) {
    if let Ok(handle) = File::open(dir) {
        let _ = handle.sync_all();
    }
}

fn write_slot_file(path: &Path, data: &[u8]) -> Result<()> {
    let parent = path
        .parent()
        .context("ledger slot has no parent directory")?;
    fs::create_dir_all(parent).with_context(|| format!("cannot create {}", parent.display()))?;
    let sequence = TEMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let tmp_path = parent.join(format!(
        ".{}.tmp.{}.{sequence}",
        path.file_name()
            .and_then(|name| name.to_str())
            .unwrap_or("ledger"),
        std::process::id()
    ));
    let result = (|| -> Result<()> {
        let mut file = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&tmp_path)
            .with_context(|| format!("cannot create {}", tmp_path.display()))?;
        file.write_all(data)
            .with_context(|| format!("cannot write {}", tmp_path.display()))?;
        file.sync_all()
            .with_context(|| format!("cannot sync {}", tmp_path.display()))?;
        drop(file);
        fs::rename(&tmp_path, path).with_context(|| {
            format!("cannot rename {} to {}", tmp_path.display(), path.display())
        })?;
        sync_dir(parent);
        Ok(())
    })();
    if result.is_err() {
        let _ = fs::remove_file(&tmp_path);
    }
    result
}

/// Two-slot ledger store. The newest valid slot (highest generation) wins; a
/// corrupt slot falls back to the other one and new writes alternate slots.
pub struct LedgerStore {
    dir: PathBuf,
    active_slot: Option<usize>,
}

impl LedgerStore {
    pub fn new(dir: impl Into<PathBuf>) -> Self {
        Self {
            dir: dir.into(),
            active_slot: None,
        }
    }

    fn slot_path(&self, index: usize) -> PathBuf {
        self.dir.join(SLOT_NAMES[index])
    }

    pub fn load(&mut self) -> Ledger {
        let mut best: Option<(Ledger, usize)> = None;
        for index in 0..SLOT_NAMES.len() {
            let path = self.slot_path(index);
            let data = match fs::read(&path) {
                Ok(data) => data,
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => continue,
                Err(error) => {
                    log::warn!("quarantine: cannot read {}: {error}", path.display());
                    continue;
                }
            };
            match decode_slot(&data) {
                Ok(ledger) => {
                    if best
                        .as_ref()
                        .is_none_or(|(current, _)| ledger.generation > current.generation)
                    {
                        best = Some((ledger, index));
                    }
                }
                Err(error) => {
                    log::warn!(
                        "quarantine: ignoring corrupt ledger slot {}: {error:#}",
                        path.display()
                    );
                }
            }
        }
        if let Some((ledger, index)) = best {
            self.active_slot = Some(index);
            ledger
        } else {
            self.active_slot = None;
            Ledger::default()
        }
    }

    pub fn save(&mut self, ledger: &mut Ledger) -> Result<()> {
        let next_generation = ledger
            .generation
            .checked_add(1)
            .context("ledger generation overflow")?;
        let target_slot = match self.active_slot {
            Some(0) => 1,
            _ => 0,
        };
        ledger.generation = next_generation;
        let payload = encode_payload(ledger)?;
        let data = encode_slot(next_generation, &payload)?;
        write_slot_file(&self.slot_path(target_slot), &data)?;
        self.active_slot = Some(target_slot);
        Ok(())
    }
}

#[cfg(target_os = "android")]
fn default_ledger_dir() -> PathBuf {
    PathBuf::from(crate::defs::WORKING_DIR)
}

/// Records a newly applied module/feature change as the pending suspect and
/// resets the failure counter and stable flag.
pub fn record_suspect_at(dir: &Path, kind: SuspectKind, id: &str) -> Result<()> {
    let mut store = LedgerStore::new(dir);
    let mut ledger = store.load();
    ledger.pending_suspect = Some(Suspect {
        kind,
        id: id.to_owned(),
    });
    ledger.boot_stable = false;
    ledger.pending_failures = 0;
    store.save(&mut ledger)
}

#[cfg(target_os = "android")]
pub fn record_suspect(kind: SuspectKind, id: &str) {
    let dir = default_ledger_dir();
    if let Err(error) = record_suspect_at(&dir, kind, id) {
        log::warn!("quarantine: cannot record suspect {kind:?}/{id}: {error:#}");
    }
}

/// Marks the boot as stable (boot-completed reached).
pub fn mark_stable_at(dir: &Path) -> Result<()> {
    let mut store = LedgerStore::new(dir);
    let ledger = store.load();
    if ledger.boot_stable && ledger.pending_suspect.is_none() && ledger.pending_failures == 0 {
        return Ok(());
    }
    let mut ledger = ledger;
    ledger.boot_stable = true;
    ledger.pending_suspect = None;
    ledger.pending_failures = 0;
    store.save(&mut ledger)
}

#[cfg(target_os = "android")]
pub fn mark_stable() {
    let dir = default_ledger_dir();
    if let Err(error) = mark_stable_at(&dir) {
        log::warn!("quarantine: cannot commit stable boot: {error:#}");
    }
}

fn quarantine_entry_reason() -> String {
    QUARANTINE_REASON.to_owned()
}

/// Applies the early-boot accounting step:
/// 1. If a suspect is pending and the last boot was not stable, count a failed
///    boot and persist it immediately.
/// 2. Once two consecutive failures are seen, disable only the suspect module
///    (write its `disable` marker) or roll back only the suspect feature, record
///    it in `quarantined`, and clear pending state.
pub fn post_fs_data_step(
    store: &mut LedgerStore,
    modules_dir: &Path,
    modules_update_dir: Option<&Path>,
    mut rollback_feature: impl FnMut(&str) -> Result<()>,
) -> Result<Option<Quarantined>> {
    let mut ledger = store.load();
    if ledger.boot_stable || ledger.pending_suspect.is_none() {
        return Ok(None);
    }
    ledger.pending_failures = ledger.pending_failures.saturating_add(1);
    store.save(&mut ledger)?;

    let suspect = ledger
        .pending_suspect
        .clone()
        .context("pending suspect disappeared")?;
    if ledger.pending_failures < FAILURE_THRESHOLD {
        log::warn!(
            "quarantine: pending suspect {:?}/{} has {} failed boot(s)",
            suspect.kind,
            suspect.id,
            ledger.pending_failures
        );
        return Ok(None);
    }

    match suspect.kind {
        SuspectKind::Module => {
            let mut marked = false;
            for base in [Some(modules_dir), modules_update_dir]
                .into_iter()
                .flatten()
            {
                let suspect_dir = base.join(&suspect.id);
                if !suspect_dir.is_dir() {
                    continue;
                }
                let disable_path = suspect_dir.join("disable");
                fs::write(&disable_path, b"")
                    .with_context(|| format!("cannot write {}", disable_path.display()))?;
                marked = true;
            }
            if !marked {
                log::warn!(
                    "quarantine: suspect module {} is no longer installed",
                    suspect.id
                );
            }
        }
        SuspectKind::Feature => {
            rollback_feature(&suspect.id)
                .with_context(|| format!("cannot roll back suspect feature {}", suspect.id))?;
        }
    }

    let entry = Quarantined {
        kind: suspect.kind,
        id: suspect.id,
        reason: quarantine_entry_reason(),
    };
    ledger.quarantined.push(entry.clone());
    ledger.pending_suspect = None;
    ledger.pending_failures = 0;
    ledger.boot_stable = true;
    store.save(&mut ledger)?;
    Ok(Some(entry))
}

#[cfg(target_os = "android")]
pub fn on_post_fs_data() -> Result<Option<Quarantined>> {
    let dir = default_ledger_dir();
    let mut store = LedgerStore::new(dir);
    post_fs_data_step(
        &mut store,
        Path::new(crate::defs::MODULE_DIR),
        Some(Path::new(crate::defs::MODULE_UPDATE_DIR)),
        crate::feature::quarantine_rollback,
    )
}

/// Removes a quarantine entry (and its generated disable marker / pending
/// suspect) so the user can retry after fixing the module or feature.
pub fn clear_entry_at(
    dir: &Path,
    modules_dir: Option<&Path>,
    modules_update_dir: Option<&Path>,
    id: &str,
) -> Result<usize> {
    let mut store = LedgerStore::new(dir);
    let mut ledger = store.load();
    let mut removed = 0usize;
    let entries = std::mem::take(&mut ledger.quarantined);
    for entry in entries {
        if entry.id == id {
            removed += 1;
            if entry.kind == SuspectKind::Module {
                for base in [modules_dir, modules_update_dir].into_iter().flatten() {
                    let disable_path = base.join(&entry.id).join("disable");
                    if disable_path.is_file() {
                        fs::remove_file(&disable_path)
                            .with_context(|| format!("cannot remove {}", disable_path.display()))?;
                    }
                }
            }
        } else {
            ledger.quarantined.push(entry);
        }
    }
    if ledger
        .pending_suspect
        .as_ref()
        .is_some_and(|suspect| suspect.id == id)
    {
        ledger.pending_suspect = None;
        ledger.pending_failures = 0;
        removed += 1;
    }
    if removed != 0 {
        store.save(&mut ledger)?;
    }
    Ok(removed)
}

#[cfg(target_os = "android")]
pub fn load_system_ledger() -> Ledger {
    let mut store = LedgerStore::new(default_ledger_dir());
    store.load()
}

#[cfg(target_os = "android")]
pub fn clear_entry(id: &str) -> Result<usize> {
    clear_entry_at(
        &default_ledger_dir(),
        Some(Path::new(crate::defs::MODULE_DIR)),
        Some(Path::new(crate::defs::MODULE_UPDATE_DIR)),
        id,
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "yusu-quarantine-{tag}-{}-{}",
            std::process::id(),
            TEMP_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[test]
    fn dual_slot_corruption_falls_back_to_previous_generation() {
        let dir = temp_dir("slots");
        let mut store = LedgerStore::new(&dir);
        let mut ledger = store.load();
        assert!(ledger.boot_stable);
        store.save(&mut ledger).unwrap(); // generation 1 -> slot0
        assert_eq!(ledger.generation, 1);
        record_suspect_at(&dir, SuspectKind::Module, "mod-a").unwrap(); // generation 2 -> slot1
        let mut store = LedgerStore::new(&dir);
        let latest = store.load();
        assert_eq!(latest.generation, 2);
        assert_eq!(latest.pending_suspect.unwrap().id, "mod-a");
        assert!(!latest.boot_stable);

        // Corrupt the newest slot; the older generation must remain usable.
        let latest_path = dir.join(SLOT_NAMES[1]);
        let mut bytes = fs::read(&latest_path).unwrap();
        bytes[LEDGER_HEADER_SIZE] ^= 0xff;
        fs::write(&latest_path, &bytes).unwrap();

        let mut fallback_store = LedgerStore::new(&dir);
        let fallback = fallback_store.load();
        assert_eq!(fallback.generation, 1);
        assert!(fallback.boot_stable);
        assert!(fallback.pending_suspect.is_none());

        // Next save must not overwrite the only valid slot.
        let mut recovered = fallback;
        fallback_store.save(&mut recovered).unwrap();
        assert_eq!(recovered.generation, 2);
        let reread = LedgerStore::new(&dir).load();
        assert_eq!(reread.generation, 2);
        assert!(reread.boot_stable);

        // Corrupt both slots -> fresh default ledger.
        for name in SLOT_NAMES {
            fs::write(dir.join(name), b"garbage").unwrap();
        }
        let fresh = LedgerStore::new(&dir).load();
        assert_eq!(fresh.generation, 0);
        assert!(fresh.boot_stable);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn rejects_tampered_payload_crc() {
        let payload = encode_payload(&Ledger::default()).unwrap();
        let mut slot = encode_slot(7, &payload).unwrap();
        assert_eq!(decode_slot(&slot).unwrap().generation, 7);
        let last = slot.len() - 1;
        slot[last] ^= 0x01;
        assert!(decode_slot(&slot).is_err());
    }

    #[test]
    fn consecutive_failures_quarantine_only_suspect_module() {
        let dir = temp_dir("module");
        let modules_dir = dir.join("modules");
        fs::create_dir_all(modules_dir.join("bad-module")).unwrap();
        fs::create_dir_all(modules_dir.join("good-module")).unwrap();
        record_suspect_at(&dir, SuspectKind::Module, "bad-module").unwrap();

        let mut store = LedgerStore::new(&dir);
        let first = post_fs_data_step(&mut store, &modules_dir, None, |_| Ok(())).unwrap();
        assert!(first.is_none());
        let ledger = LedgerStore::new(&dir).load();
        assert_eq!(ledger.pending_failures, 1);
        assert!(!ledger.boot_stable);
        assert!(!modules_dir.join("bad-module/disable").exists());

        let second = post_fs_data_step(&mut store, &modules_dir, None, |_| Ok(())).unwrap();
        let entry = second.expect("second failed boot quarantines the suspect");
        assert_eq!(entry.kind, SuspectKind::Module);
        assert_eq!(entry.id, "bad-module");
        assert!(modules_dir.join("bad-module/disable").exists());
        assert!(!modules_dir.join("good-module/disable").exists());

        let ledger = LedgerStore::new(&dir).load();
        assert!(ledger.pending_suspect.is_none());
        assert_eq!(ledger.pending_failures, 0);
        assert!(ledger.boot_stable);
        assert_eq!(ledger.quarantined.len(), 1);
        assert_eq!(ledger.quarantined[0].id, "bad-module");

        // Next boot is normal and does not count another failure.
        let third = post_fs_data_step(&mut store, &modules_dir, None, |_| Ok(())).unwrap();
        assert!(third.is_none());
        assert_eq!(LedgerStore::new(&dir).load().pending_failures, 0);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn consecutive_failures_roll_back_only_suspect_feature() {
        let dir = temp_dir("feature");
        let modules_dir = dir.join("modules");
        record_suspect_at(&dir, SuspectKind::Feature, "selinux_hide").unwrap();
        let mut store = LedgerStore::new(&dir);
        let mut rolled_back = Vec::new();
        let mut rollback = |id: &str| {
            rolled_back.push(id.to_owned());
            Ok(())
        };
        assert!(
            post_fs_data_step(&mut store, &modules_dir, None, &mut rollback)
                .unwrap()
                .is_none()
        );
        let entry = post_fs_data_step(&mut store, &modules_dir, None, &mut rollback)
            .unwrap()
            .unwrap();
        assert_eq!(entry.kind, SuspectKind::Feature);
        assert_eq!(entry.id, "selinux_hide");
        assert_eq!(rolled_back, vec!["selinux_hide".to_owned()]);
        let ledger = LedgerStore::new(&dir).load();
        assert!(ledger.boot_stable);
        assert_eq!(ledger.quarantined.len(), 1);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn boot_completed_commits_stable_and_clears_pending() {
        let dir = temp_dir("stable");
        record_suspect_at(&dir, SuspectKind::Module, "new-module").unwrap();
        assert!(!LedgerStore::new(&dir).load().boot_stable);
        mark_stable_at(&dir).unwrap();
        let ledger = LedgerStore::new(&dir).load();
        assert!(ledger.boot_stable);
        assert!(ledger.pending_suspect.is_none());
        assert_eq!(ledger.pending_failures, 0);
        assert_eq!(ledger.generation, 2);

        // No pending suspect: boot stage is a no-op.
        let mut store = LedgerStore::new(&dir);
        assert!(
            post_fs_data_step(&mut store, &dir.join("modules"), None, |_| Ok(()))
                .unwrap()
                .is_none()
        );
        assert_eq!(LedgerStore::new(&dir).load().pending_failures, 0);
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn clear_entry_removes_disable_marker_and_quarantine() {
        let dir = temp_dir("clear");
        let modules_dir = dir.join("modules");
        fs::create_dir_all(modules_dir.join("bad-module")).unwrap();
        record_suspect_at(&dir, SuspectKind::Module, "bad-module").unwrap();
        let mut store = LedgerStore::new(&dir);
        post_fs_data_step(&mut store, &modules_dir, None, |_| Ok(())).unwrap();
        post_fs_data_step(&mut store, &modules_dir, None, |_| Ok(())).unwrap();
        assert!(modules_dir.join("bad-module/disable").exists());
        assert_eq!(
            clear_entry_at(&dir, Some(&modules_dir), None, "bad-module").unwrap(),
            1
        );
        assert!(!modules_dir.join("bad-module/disable").exists());
        assert!(LedgerStore::new(&dir).load().quarantined.is_empty());
        let _ = fs::remove_dir_all(&dir);
    }
}
