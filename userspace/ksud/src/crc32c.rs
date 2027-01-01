// SPDX-License-Identifier: GPL-2.0-only

//! CRC32C (Castagnoli) helpers shared by the boot capsule and the boot ledger.

const CRC32C_POLY: u32 = 0x82f6_3b78;

const fn make_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut index = 0;
    while index < 256 {
        let mut crc = index as u32;
        let mut bit = 0;
        while bit < 8 {
            if crc & 1 != 0 {
                crc = (crc >> 1) ^ CRC32C_POLY;
            } else {
                crc >>= 1;
            }
            bit += 1;
        }
        table[index] = crc;
        index += 1;
    }
    table
}

const CRC32C_TABLE: [u32; 256] = make_table();

/// Feeds `data` into a running (pre-final-xor) CRC32C state.
pub fn crc32c_update(state: u32, data: &[u8]) -> u32 {
    let mut crc = state;
    for &byte in data {
        let index = ((crc as u8) ^ byte) as usize;
        crc = (crc >> 8) ^ CRC32C_TABLE[index];
    }
    crc
}

/// Computes the CRC32C (Castagnoli) checksum of a byte slice.
pub fn crc32c(data: &[u8]) -> u32 {
    !crc32c_update(!0, data)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn matches_standard_check_vector() {
        assert_eq!(crc32c(b"123456789"), 0xe306_9283);
        assert_eq!(crc32c(b""), 0);
    }

    #[test]
    fn incremental_update_matches_one_shot() {
        let data = b"YuSU boot capsule integrity payload";
        let combined = !crc32c_update(crc32c_update(!0, &data[..11]), &data[11..]);
        assert_eq!(combined, crc32c(data));

        let mut tampered = data.to_vec();
        tampered[3] ^= 0x80;
        assert_ne!(crc32c(&tampered), crc32c(data));
    }
}
