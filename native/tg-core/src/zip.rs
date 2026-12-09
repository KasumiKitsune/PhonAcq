use crate::model::ZipEntryInput;
use crate::CoreError;
use std::sync::OnceLock;

fn crc32_table() -> &'static [u32; 256] {
    static TABLE: OnceLock<[u32; 256]> = OnceLock::new();
    TABLE.get_or_init(|| {
        let mut t = [0u32; 256];
        for (i, slot) in t.iter_mut().enumerate() {
            let mut c = i as u32;
            for _ in 0..8 {
                c = if (c & 1) != 0 {
                    0xEDB8_8320 ^ (c >> 1)
                } else {
                    c >> 1
                };
            }
            *slot = c;
        }
        t
    })
}

/// Standard IEEE 802.3 CRC-32.
pub fn crc32(bytes: &[u8]) -> u32 {
    let table = crc32_table();
    let mut c = 0xFFFF_FFFFu32;
    for &b in bytes {
        c = table[((c ^ (b as u32)) & 0xFF) as usize] ^ (c >> 8);
    }
    c ^ 0xFFFF_FFFF
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Zip32Layout {
    count: u16,
    cd_offset: u32,
    cd_size: u32,
    total_size: usize,
}

fn validate_zip32_layout<I>(
    entry_count: usize,
    entry_sizes: I,
) -> Result<(Zip32Layout, Vec<(u16, u32, u32)>), CoreError>
where
    I: IntoIterator<Item = (usize, usize)>,
{
    let count = u16::try_from(entry_count).map_err(|_| {
        CoreError::Serialize(format!(
            "ZIP32 entry count limit exceeded: {entry_count} > {}",
            u16::MAX
        ))
    })?;

    let mut per_entry = Vec::with_capacity(entry_count);
    let mut local_size: usize = 0;
    let mut cd_size: usize = 0;

    for (name_len_raw, data_len_raw) in entry_sizes {
        let name_len = u16::try_from(name_len_raw).map_err(|_| {
            CoreError::Serialize(format!(
                "ZIP32 filename length limit exceeded: {name_len_raw} > {}",
                u16::MAX
            ))
        })?;
        let data_len = u32::try_from(data_len_raw).map_err(|_| {
            CoreError::Serialize(format!(
                "ZIP32 file size limit exceeded: {data_len_raw} > {}",
                u32::MAX
            ))
        })?;
        let offset = u32::try_from(local_size).map_err(|_| {
            CoreError::Serialize("ZIP32 local file header offset exceeds 4 GiB".into())
        })?;

        let entry_local_size = 30usize
            .checked_add(name_len_raw)
            .and_then(|v| v.checked_add(data_len_raw))
            .ok_or_else(|| CoreError::Serialize("ZIP32 local entry size overflow".into()))?;
        local_size = local_size
            .checked_add(entry_local_size)
            .ok_or_else(|| CoreError::Serialize("ZIP32 archive local section size overflow".into()))?;

        let entry_cd_size = 46usize
            .checked_add(name_len_raw)
            .ok_or_else(|| CoreError::Serialize("ZIP32 central directory entry size overflow".into()))?;
        cd_size = cd_size
            .checked_add(entry_cd_size)
            .ok_or_else(|| CoreError::Serialize("ZIP32 central directory size overflow".into()))?;

        per_entry.push((name_len, data_len, offset));
    }

    let cd_offset = u32::try_from(local_size).map_err(|_| {
        CoreError::Serialize("ZIP32 central directory offset exceeds 4 GiB".into())
    })?;
    let cd_size_u32 = u32::try_from(cd_size).map_err(|_| {
        CoreError::Serialize("ZIP32 central directory size exceeds 4 GiB".into())
    })?;
    let total_size = local_size
        .checked_add(cd_size)
        .and_then(|v| v.checked_add(22))
        .ok_or_else(|| CoreError::Serialize("ZIP32 total archive size overflow".into()))?;

    Ok((
        Zip32Layout {
            count,
            cd_offset,
            cd_size: cd_size_u32,
            total_size,
        },
        per_entry,
    ))
}

/// Checked pure-Rust PKWARE ZIP32 archive builder (STORE method 0, UTF-8 EFS flag 0x0800).
/// Returns `Err(CoreError::Serialize(_))` if any ZIP32 limit (entry count, filename length,
/// entry size, or 4 GiB offsets/sizes) is exceeded.
pub fn try_build_zip_store(entries: &[ZipEntryInput]) -> Result<Vec<u8>, CoreError> {
    // Fixed deterministic DOS timestamp (2025-01-01 00:00:00) for reproducible archive output
    let dos_time: u16 = 0;
    let dos_date: u16 = ((2025 - 1980) << 9) | (1 << 5) | 1;

    let (layout, per_entry) = validate_zip32_layout(
        entries.len(),
        entries.iter().map(|e| (e.name.len(), e.data.len())),
    )?;

    struct Prepared<'a> {
        name_bytes: &'a [u8],
        name_len: u16,
        data: &'a [u8],
        data_len: u32,
        crc: u32,
        offset: u32,
    }

    let mut prepared = Vec::with_capacity(entries.len());
    for (ent, (name_len, data_len, offset)) in entries.iter().zip(per_entry) {
        let name_bytes = ent.name.as_bytes();
        let data = ent.data.as_slice();
        prepared.push(Prepared {
            name_bytes,
            name_len,
            data,
            data_len,
            crc: crc32(data),
            offset,
        });
    }

    let mut out = Vec::with_capacity(layout.total_size);

    // Local File Headers + File Data
    for item in &prepared {
        out.extend_from_slice(&0x0403_4B50u32.to_le_bytes());
        out.extend_from_slice(&20u16.to_le_bytes());
        out.extend_from_slice(&0x0800u16.to_le_bytes()); // UTF-8 filename flag
        out.extend_from_slice(&0u16.to_le_bytes()); // STORE method 0
        out.extend_from_slice(&dos_time.to_le_bytes());
        out.extend_from_slice(&dos_date.to_le_bytes());
        out.extend_from_slice(&item.crc.to_le_bytes());
        out.extend_from_slice(&item.data_len.to_le_bytes());
        out.extend_from_slice(&item.data_len.to_le_bytes());
        out.extend_from_slice(&item.name_len.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(item.name_bytes);
        out.extend_from_slice(item.data);
    }

    // Central Directory Headers
    for item in &prepared {
        out.extend_from_slice(&0x0201_4B50u32.to_le_bytes());
        out.extend_from_slice(&20u16.to_le_bytes());
        out.extend_from_slice(&20u16.to_le_bytes());
        out.extend_from_slice(&0x0800u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&dos_time.to_le_bytes());
        out.extend_from_slice(&dos_date.to_le_bytes());
        out.extend_from_slice(&item.crc.to_le_bytes());
        out.extend_from_slice(&item.data_len.to_le_bytes());
        out.extend_from_slice(&item.data_len.to_le_bytes());
        out.extend_from_slice(&item.name_len.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(&item.offset.to_le_bytes());
        out.extend_from_slice(item.name_bytes);
    }

    // End of Central Directory Record
    out.extend_from_slice(&0x0605_4B50u32.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&layout.count.to_le_bytes());
    out.extend_from_slice(&layout.count.to_le_bytes());
    out.extend_from_slice(&layout.cd_size.to_le_bytes());
    out.extend_from_slice(&layout.cd_offset.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());

    Ok(out)
}

/// Pure-Rust PKWARE ZIP archive builder (STORE method 0, UTF-8 EFS flag 0x0800).
/// Panics if ZIP32 archive limits are exceeded; prefer [`try_build_zip_store`] for fallible callers.
pub fn build_zip_store(entries: &[ZipEntryInput]) -> Vec<u8> {
    try_build_zip_store(entries).expect("ZIP32 archive limit exceeded")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_valid_zip32_archive() {
        let entries = vec![
            ZipEntryInput {
                name: "hello.txt".to_string(),
                data: b"hello world".to_vec(),
            },
            ZipEntryInput {
                name: "sub/data.bin".to_string(),
                data: vec![1, 2, 3, 4],
            },
        ];
        let bytes = try_build_zip_store(&entries).expect("should build valid zip");
        assert_eq!(&bytes[0..4], &0x0403_4B50u32.to_le_bytes());
        let eocd_start = bytes.len() - 22;
        assert_eq!(&bytes[eocd_start..eocd_start + 4], &0x0605_4B50u32.to_le_bytes());
        assert_eq!(bytes, build_zip_store(&entries));
    }

    #[test]
    fn rejects_overlong_filename() {
        let entries = vec![ZipEntryInput {
            name: "a".repeat(65_536),
            data: vec![],
        }];
        let err = try_build_zip_store(&entries).expect_err("65536-byte filename must fail");
        assert!(matches!(err, CoreError::Serialize(_)));
    }

    #[test]
    fn rejects_excessive_entry_count() {
        let entries: Vec<ZipEntryInput> = (0..65_536)
            .map(|_| ZipEntryInput {
                name: "f".to_string(),
                data: Vec::new(),
            })
            .collect();
        let err = try_build_zip_store(&entries).expect_err("65536 entries must fail");
        assert!(matches!(err, CoreError::Serialize(_)));
    }

    #[test]
    fn rejects_zip32_offset_and_size_overflow() {
        // Two 2.5 GiB entries exceed 4 GiB central directory offset on 64-bit targets.
        #[cfg(target_pointer_width = "64")]
        {
            let big = 2_500_000_000usize;
            let err = validate_zip32_layout(2, [(4, big), (4, big)])
                .expect_err("total local size > 4 GiB must fail");
            assert!(matches!(err, CoreError::Serialize(_)));

            let over_4g = (u32::MAX as usize) + 1;
            let err2 = validate_zip32_layout(1, [(4, over_4g)])
                .expect_err("single file > 4 GiB must fail");
            assert!(matches!(err2, CoreError::Serialize(_)));
        }

        // Unconditional usize overflow check via checked_add
        let err3 = validate_zip32_layout(2, [(10, usize::MAX), (10, 1)])
            .expect_err("usize overflow must fail");
        assert!(matches!(err3, CoreError::Serialize(_)));
    }
}
