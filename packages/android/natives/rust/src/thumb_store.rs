use std::collections::{HashSet, VecDeque};
use std::fs;
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

/// Progressive storyboard passes: coarse landmarks across the whole movie first, then finer detail.
pub const STORYBOARD_PASSES_MS: &[u64] = &[600_000, 300_000, 60_000, 30_000];
pub const STORYBOARD_SEGMENTS: usize = 3;
pub const MAX_CACHE_BYTES: u64 = 100 * 1024 * 1024;
pub const PRUNE_TARGET_BYTES: u64 = 80 * 1024 * 1024;
pub const SWEEP_EVERY_BYTES: u64 = 4 * 1024 * 1024;

pub const KIND_SEEK: i32 = 0;
pub const KIND_ROW: i32 = 1;
pub const KIND_KEPT: i32 = 2;
pub const KIND_CACHE: i32 = 3;

/// Stable 16-hex content fingerprint so expiring debrid URLs share one disk cache folder.
pub fn fingerprint_parts(
    file_size: u64,
    duration_ms: u64,
    codec: &str,
    private: &[u8],
    dims: Option<[u64; 4]>,
    entries: &[(u64, u64)],
) -> String {
    let mut h: u64 = 0xcbf2_9ce4_8422_2325;
    let mut feed = |bytes: &[u8]| {
        for &b in bytes {
            h ^= b as u64;
            h = h.wrapping_mul(0x0100_0000_01b3);
        }
    };
    feed(&file_size.to_le_bytes());
    feed(&duration_ms.to_le_bytes());
    feed(codec.as_bytes());
    feed(private);
    if let Some(d) = dims {
        for x in d {
            feed(&x.to_le_bytes());
        }
    }
    let n = entries.len();
    feed(&(n as u64).to_le_bytes());
    if n > 0 {
        let mut idxs = Vec::with_capacity(16);
        for i in 0..n.min(8) {
            idxs.push(i);
        }
        for i in [n / 4, n / 2, (n * 3) / 4] {
            idxs.push(i);
        }
        for i in n.saturating_sub(4)..n {
            idxs.push(i);
        }
        for i in idxs {
            let (time_ms, offset) = entries[i];
            feed(&time_ms.to_le_bytes());
            feed(&offset.to_le_bytes());
        }
    }
    format!("{h:016x}")
}

/// Progressive coarse-to-fine storyboard marks (10m -> 5m -> 1m -> 30s), with each pass
/// interleaved across 3 equal movie thirds so all 3 fetchers cover start, middle, and end together.
/// Returns `(keyframe_index, grid_ms)` pairs deduplicated by `keyframe_index`.
pub fn storyboard_order(
    kf_times: &[u64],
    duration_ms: u64,
    _playhead_ms: u64,
) -> VecDeque<(usize, u64)> {
    if kf_times.is_empty() {
        return VecDeque::new();
    }
    let duration = duration_ms.max(*kf_times.last().unwrap_or(&0));
    let mut seen_grid = HashSet::new();
    let mut seen_idx = HashSet::new();
    let mut out = VecDeque::new();

    for &step in STORYBOARD_PASSES_MS {
        let mut pass_marks = Vec::new();
        let mut t = 0u64;
        loop {
            if seen_grid.insert(t) {
                pass_marks.push(t);
            }
            if t >= duration {
                break;
            }
            t = t.saturating_add(step);
            if t > duration {
                break;
            }
        }
        // Split this pass into 3 equal movie segments and interleave round-robin.
        let n = pass_marks.len();
        let seg_len = n.div_ceil(STORYBOARD_SEGMENTS).max(1);
        for offset in 0..seg_len {
            for seg in 0..STORYBOARD_SEGMENTS {
                let pos = seg * seg_len + offset;
                if let Some(&grid_ms) = pass_marks.get(pos) {
                    let idx = kf_times.partition_point(|&k| k <= grid_ms).saturating_sub(1);
                    if seen_idx.insert(idx) {
                        out.push_back((idx, grid_ms));
                    }
                }
            }
        }
    }
    out
}

pub struct DiskCache {
    pub video_id: String,
    pub dir: PathBuf,
}

impl DiskCache {
    pub fn open(root: &Path, video_id: String) -> std::io::Result<(Self, HashSet<u64>)> {
        let dir = root.join(&video_id);
        fs::create_dir_all(&dir)?;
        touch_dir(&dir);
        let mut existing = HashSet::new();
        if let Ok(entries) = fs::read_dir(&dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.extension().and_then(|e| e.to_str()) == Some("jpg")
                    && let Some(ms) = path
                        .file_stem()
                        .and_then(|s| s.to_str())
                        .and_then(|s| s.parse::<u64>().ok())
                {
                    existing.insert(ms);
                }
            }
        }
        Ok((
            DiskCache {
                video_id,
                dir,
            },
            existing,
        ))
    }

    pub fn web_path(&self, kf_ms: u64) -> String {
        format!("/thumbnail/{}/{kf_ms}.jpg", self.video_id)
    }

    /// Atomic POSIX rename in the same directory so WebView never reads a half-written JPEG.
    pub fn write(&self, kf_ms: u64, jpeg: &[u8], tag: u64) -> std::io::Result<String> {
        let final_path = self.dir.join(format!("{kf_ms}.jpg"));
        let tmp_path = self
            .dir
            .join(format!(".{kf_ms}.tmp.{}.{tag}", std::process::id()));
        fs::write(&tmp_path, jpeg)?;
        if let Err(e) = fs::rename(&tmp_path, &final_path) {
            let _ = fs::remove_file(&tmp_path);
            return Err(e);
        }
        Ok(self.web_path(kf_ms))
    }
}

/// Touches a video folder's mtime by creating/removing a tiny marker so re-watched movies stay fresh.
fn touch_dir(dir: &Path) {
    let marker = dir.join(".touch");
    if fs::write(&marker, b"").is_ok() {
        let _ = fs::remove_file(&marker);
    }
}

/// Cleans stray `.tmp` files and evicts whole oldest-watched video folders from `max_bytes` down
/// to `target_bytes`, never deleting `active_video_id`.
pub fn sweep_cache(root: &Path, active_video_id: &str, max_bytes: u64, target_bytes: u64) {
    let Ok(dirs) = fs::read_dir(root) else {
        return;
    };
    let mut folders: Vec<(PathBuf, u64, SystemTime, bool)> = Vec::new();
    let mut total: u64 = 0;
    for dir_entry in dirs.flatten() {
        let dir_path = dir_entry.path();
        if !dir_path.is_dir() {
            continue;
        }
        let is_active = dir_path.file_name().and_then(|s| s.to_str()) == Some(active_video_id);
        let dir_mtime = dir_entry
            .metadata()
            .and_then(|m| m.modified())
            .unwrap_or(SystemTime::UNIX_EPOCH);
        let Ok(entries) = fs::read_dir(&dir_path) else {
            continue;
        };
        let mut size = 0u64;
        let mut newest = dir_mtime;
        let mut count = 0usize;
        for entry in entries.flatten() {
            let path = entry.path();
            if let Some(name) = path.file_name().and_then(|s| s.to_str())
                && name.contains(".tmp")
            {
                // Avoid deleting another thread's active temp write in the current movie.
                if !is_active {
                    let _ = fs::remove_file(&path);
                }
                continue;
            }
            if let Ok(meta) = entry.metadata()
                && meta.is_file()
            {
                count += 1;
                size = size.saturating_add(meta.len());
                if let Ok(m) = meta.modified()
                    && m > newest
                {
                    newest = m;
                }
            }
        }
        if count == 0 && !is_active {
            let _ = fs::remove_dir(&dir_path);
            continue;
        }
        total = total.saturating_add(size);
        folders.push((dir_path, size, newest, is_active));
    }
    if total <= max_bytes {
        return;
    }
    folders.sort_by_key(|(_, _, mtime, _)| *mtime);
    for (dir_path, size, _, is_active) in folders {
        if total <= target_bytes {
            break;
        }
        if is_active {
            continue;
        }
        if fs::remove_dir_all(&dir_path).is_ok() {
            total = total.saturating_sub(size);
        }
    }
}

/// Keep a tiny dummy Duration use so tests compile cleanly with `rustc --test`.
#[allow(dead_code)]
const _KEEP_IMPORT: Duration = Duration::ZERO;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fingerprint_is_16_hex_stable_and_sensitive() {
        let entries = vec![(0, 100), (30_000, 200), (60_000, 300), (90_000, 400)];
        let a = fingerprint_parts(
            5_000_000,
            90_000,
            "V_MPEGH/ISO/HEVC",
            &[1, 2, 3],
            Some([3840, 2160, 3840, 2160]),
            &entries,
        );
        let b = fingerprint_parts(
            5_000_000,
            90_000,
            "V_MPEGH/ISO/HEVC",
            &[1, 2, 3],
            Some([3840, 2160, 3840, 2160]),
            &entries,
        );
        assert_eq!(a, b);
        assert_eq!(a.len(), 16);
        assert!(a.chars().all(|c| c.is_ascii_hexdigit()));
        // Different file size -> different fingerprint
        let c = fingerprint_parts(
            5_000_001,
            90_000,
            "V_MPEGH/ISO/HEVC",
            &[1, 2, 3],
            Some([3840, 2160, 3840, 2160]),
            &entries,
        );
        assert_ne!(a, c);
    }

    #[test]
    fn storyboard_is_progressive_coarse_to_fine_interleaved_in_thirds() {
        // 30-minute movie (1,800s) with keyframes every 10s
        let kfs: Vec<u64> = (0..=1800).step_by(10).map(|s| s * 1000).collect();
        let order: Vec<u64> = storyboard_order(&kfs, 1_800_000, 0)
            .into_iter()
            .map(|(_, grid)| grid)
            .collect();

        // Pass 1 (10m = 600s): marks [0, 600s, 1200s, 1800s] split into 3 thirds -> [0, 1200s, 600s, 1800s]
        assert_eq!(&order[0..4], &[0, 1_200_000, 600_000, 1_800_000]);
        // Pass 2 (5m = 300s): new marks [300s, 900s, 1500s] interleaved 1 per third -> [300s, 900s, 1500s]
        assert_eq!(&order[4..7], &[300_000, 900_000, 1_500_000]);
        // Total unique 30s marks across 30 min = 61 (0:00 .. 30:00 inclusive), no duplicates
        assert_eq!(order.len(), 61);
        let uniq: HashSet<u64> = order.iter().copied().collect();
        assert_eq!(uniq.len(), 61);
    }

    #[test]
    fn storyboard_edge_cases_non_multiple_and_short_clip() {
        // Non-30s-multiple duration (105s) -> 0s (10m pass), 60s (1m pass), 30s & 90s (30s pass)
        let kfs: Vec<u64> = (0..=105).step_by(5).map(|s| s * 1000).collect();
        let order: Vec<u64> = storyboard_order(&kfs, 105_000, 50_000)
            .into_iter()
            .map(|(_, grid)| grid)
            .collect();
        assert_eq!(order, vec![0, 60_000, 30_000, 90_000]);

        // Short clip (< 30s) -> single mark at 0
        let short_kfs = vec![0, 5_000, 10_000];
        let short_order: Vec<u64> = storyboard_order(&short_kfs, 12_000, 5_000)
            .into_iter()
            .map(|(_, grid)| grid)
            .collect();
        assert_eq!(short_order, vec![0]);
    }

    #[test]
    fn disk_cache_atomic_write_and_rescan() {
        let root = std::env::temp_dir().join(format!("aio-store-rw-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let (cache, existing) = DiskCache::open(&root, "0123456789abcdef".into()).unwrap();
        assert!(existing.is_empty());
        let p = cache.write(30_000, b"fakejpeg", 1).unwrap();
        assert_eq!(p, "/thumbnail/0123456789abcdef/30000.jpg");

        let (_, rescanned) = DiskCache::open(&root, "0123456789abcdef".into()).unwrap();
        assert!(rescanned.contains(&30_000));
        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn sweep_cache_evicts_oldest_folders_skips_active_and_cleans_tmp() {
        let root = std::env::temp_dir().join(format!("aio-store-sweep-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let old = root.join("0000000000000001");
        let mid = root.join("0000000000000002");
        let cur = root.join("0000000000000003");
        fs::create_dir_all(&old).unwrap();
        fs::write(old.join("0.jpg"), vec![1u8; 50]).unwrap();
        fs::write(old.join(".0.tmp.1"), b"junk").unwrap();
        std::thread::sleep(Duration::from_millis(25));
        fs::create_dir_all(&mid).unwrap();
        fs::write(mid.join("0.jpg"), vec![2u8; 50]).unwrap();
        let mid_tmp = mid.join(".0.tmp.99");
        fs::write(&mid_tmp, b"stale").unwrap();
        std::thread::sleep(Duration::from_millis(25));
        fs::create_dir_all(&cur).unwrap();
        fs::write(cur.join("0.jpg"), vec![3u8; 50]).unwrap();

        // Total 150 > max 120 -> evicts `old` down to 100 (<= target 100), keeps `mid` and `cur`,
        // and removes stray `.tmp` inside surviving inactive folder `mid`.
        sweep_cache(&root, "0000000000000003", 120, 100);
        assert!(!old.exists());
        assert!(mid.exists());
        assert!(!mid_tmp.exists());
        assert!(cur.exists());

        // Even if total > target, active folder is never evicted
        sweep_cache(&root, "0000000000000003", 40, 10);
        assert!(!mid.exists());
        assert!(cur.exists());
        let _ = fs::remove_dir_all(&root);
    }
}
