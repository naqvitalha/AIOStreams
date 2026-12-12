use std::collections::{HashMap, HashSet, VecDeque};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use aiostreams_container::{Keyframes, Options};
use aiostreams_thumbs::{Settings, Source};
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JLongArray, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jint, jlong};

use crate::thumb_store::{
    DiskCache, KIND_CACHE, KIND_KEPT, KIND_ROW, KIND_SEEK, MAX_CACHE_BYTES, PRUNE_TARGET_BYTES,
    SWEEP_EVERY_BYTES, fingerprint_parts, storyboard_order, sweep_cache,
};

const RETRY: Duration = Duration::from_secs(10);
const FETCHED_HI_CAP: usize = 9;
const FETCHED_BG_CAP: usize = 2;

fn render_settings() -> Settings {
    Settings {
        width: 320,
        workers: 2,
        samples: 2,
        quality: 72,
        keep_decoders: Duration::from_secs(5),
        cache: 0,
        fetches: 3,
    }
}

fn gentle_priority() {
    #[cfg(unix)]
    unsafe {
        unsafe extern "C" {
            fn setpriority(which: i32, who: u32, prio: i32) -> i32;
        }
        // Gently below playback (nice +5) without SCHED_IDLE starvation during active scrubs.
        setpriority(0, 0, 5);
    }
}

enum Event {
    Thumbnail {
        kind: i32,
        request_ms: i64,
        position_ms: u64,
        path: String,
    },
    Unavailable(String),
}

enum Stage {
    Idle(Option<Instant>),
    Opening,
    Open,
    Failed,
}

struct State {
    stage: Stage,
    playhead_ms: u64,
    buffering: bool,
    closed: bool,
    /// P0: latest seek-bar pointer position `(request_ms, showing_ms)`.
    hover: Option<(u64, Option<u64>)>,
    /// P1: active scrub-strip uncached positions in center-out order.
    row: Vec<u64>,
    /// P2: chapter positions nearest playhead first.
    chapters: Vec<u64>,
    /// P3: 30s storyboard `(kf_index, grid_ms)` forward from playhead, then backward.
    storyboard: VecDeque<(usize, u64)>,
    /// Maps a keyframe index to the 30s grid timestamp(s) it covers, so completed P3 frames warm JS.
    storyboard_marks: HashMap<usize, Vec<u64>>,
    busy: HashSet<usize>,
    failed: HashSet<usize>,
    failing: bool,
    fetched_hi: Vec<(usize, Vec<u8>, u64)>,
    fetched_bg: VecDeque<(usize, Vec<u8>, u64)>,
    cached: HashSet<u64>,
    written_since_sweep: u64,
    keyframes: Option<Arc<Keyframes>>,
    disk: Option<Arc<DiskCache>>,
}

struct Shared {
    url: String,
    options: Options,
    cache_root: PathBuf,
    state: Mutex<State>,
    wake: Condvar,
    write_seq: AtomicU64,
    on: Arc<dyn Fn(Event) + Send + Sync>,
}

impl Shared {
    fn emit(&self, event: Event) {
        if !self.state.lock().unwrap().closed {
            (self.on)(event);
        }
    }

    fn emit_all(&self, events: Vec<Event>) {
        if events.is_empty() || self.state.lock().unwrap().closed {
            return;
        }
        for e in events {
            (self.on)(e);
        }
    }

    fn ensure_open(self: &Arc<Self>, s: &mut State) {
        match s.stage {
            Stage::Idle(Some(retry)) if Instant::now() < retry => return,
            Stage::Idle(_) => s.stage = Stage::Opening,
            _ => return,
        }
        let shared = self.clone();
        let spawned = std::thread::Builder::new()
            .name("thumbs-open".into())
            .spawn(move || shared.run_open());
        if let Err(e) = spawned {
            s.stage = Stage::Failed;
            let on = self.on.clone();
            on(Event::Unavailable(e.to_string()));
        }
    }

    fn run_open(self: Arc<Self>) {
        let opened = Source::open(&self.url, self.options.clone());
        let source = match opened {
            Ok(source) => source,
            Err(e) => {
                let transient = e.is_transient();
                let mut s = self.state.lock().unwrap();
                if s.closed {
                    return;
                }
                if transient {
                    s.stage = Stage::Idle(Some(Instant::now() + RETRY));
                    drop(s);
                    log::warn!(
                        target: "thumbnails",
                        "opening failed, retrying in {}s: {e}",
                        RETRY.as_secs()
                    );
                } else {
                    s.stage = Stage::Failed;
                    drop(s);
                    self.emit(Event::Unavailable(e.to_string()));
                }
                return;
            }
        };

        let keyframes = source.keyframes().clone();
        let dims = keyframes
            .track
            .video
            .as_ref()
            .map(|v| [v.width, v.height, v.display_width, v.display_height]);
        let entries: Vec<(u64, u64)> = keyframes
            .entries
            .iter()
            .map(|e| (e.time_ms, e.offset))
            .collect();
        let file_size = keyframes
            .entries
            .last()
            .map_or(0, |e| e.offset.saturating_add(e.size.unwrap_or(0)));
        let video_id = fingerprint_parts(
            file_size,
            keyframes.duration_ms,
            &keyframes.track.codec,
            &keyframes.track.private,
            dims,
            &entries,
        );

        sweep_cache(
            &self.cache_root,
            &video_id,
            MAX_CACHE_BYTES,
            PRUNE_TARGET_BYTES,
        );
        let (disk, existing) = match DiskCache::open(&self.cache_root, video_id) {
            Ok(pair) => pair,
            Err(e) => {
                let mut s = self.state.lock().unwrap();
                s.stage = Stage::Failed;
                drop(s);
                self.emit(Event::Unavailable(e.to_string()));
                return;
            }
        };
        let disk = Arc::new(disk);
        let kf_times: Vec<u64> = keyframes.entries.iter().map(|e| e.time_ms).collect();

        let (initial_events, settings) = {
            let mut s = self.state.lock().unwrap();
            if s.closed {
                return;
            }
            let sb = storyboard_order(&kf_times, keyframes.duration_ms, s.playhead_ms);
            let mut sb_marks: HashMap<usize, Vec<u64>> = HashMap::new();
            let mut events = Vec::new();
            let mut pending_sb = VecDeque::with_capacity(sb.len());
            for (idx, grid_ms) in sb {
                let kf_ms = keyframes.entries[idx].time_ms;
                if existing.contains(&kf_ms) {
                    events.push(Event::Thumbnail {
                        kind: KIND_CACHE,
                        request_ms: grid_ms as i64,
                        position_ms: kf_ms,
                        path: disk.web_path(kf_ms),
                    });
                } else {
                    sb_marks.entry(idx).or_default().push(grid_ms);
                    pending_sb.push_back((idx, grid_ms));
                }
            }
            // Answer any hover / row / chapter asks that arrived while opening.
            if let Some((req_ms, showing)) = s.hover {
                let idx = keyframes.at(req_ms);
                let kf_ms = keyframes.entries[idx].time_ms;
                if existing.contains(&kf_ms) {
                    s.hover = None;
                    if showing != Some(kf_ms) {
                        events.push(Event::Thumbnail {
                            kind: KIND_SEEK,
                            request_ms: req_ms as i64,
                            position_ms: kf_ms,
                            path: disk.web_path(kf_ms),
                        });
                    }
                }
            }
            s.row.retain(|&req_ms| {
                let kf_ms = keyframes.entries[keyframes.at(req_ms)].time_ms;
                if existing.contains(&kf_ms) {
                    events.push(Event::Thumbnail {
                        kind: KIND_ROW,
                        request_ms: req_ms as i64,
                        position_ms: kf_ms,
                        path: disk.web_path(kf_ms),
                    });
                    false
                } else {
                    true
                }
            });
            s.chapters.retain(|&req_ms| {
                let kf_ms = keyframes.entries[keyframes.at(req_ms)].time_ms;
                if existing.contains(&kf_ms) {
                    events.push(Event::Thumbnail {
                        kind: KIND_KEPT,
                        request_ms: req_ms as i64,
                        position_ms: kf_ms,
                        path: disk.web_path(kf_ms),
                    });
                    false
                } else {
                    true
                }
            });

            s.storyboard = pending_sb;
            s.storyboard_marks = sb_marks;
            s.cached = existing;
            s.keyframes = Some(keyframes.clone());
            s.disk = Some(disk.clone());
            s.stage = Stage::Open;
            log::info!(
                target: "thumbnails",
                "opened: {} keyframes, {} cached",
                keyframes.entries.len(),
                s.cached.len()
            );
            (events, render_settings())
        };

        self.emit_all(initial_events);

        // 3 parallel HTTP fetchers (shared across P0/P1 and P2/P3).
        let mut sources: Vec<Source> = (1..settings.fetches).map(|_| source.fork()).collect();
        sources.push(source);
        for (i, mut src) in sources.into_iter().enumerate() {
            let shared = self.clone();
            let kf = keyframes.clone();
            let _ = std::thread::Builder::new()
                .name(format!("thumbs-fetch-{i}"))
                .spawn(move || shared.run_fetcher(&mut src, &kf));
        }

        // 1 FFmpeg decoder (keeps RAM safe on 1.6 GB Fire TV Sticks while 3 HTTP fetchers pipeline ahead).
        {
            let shared = self.clone();
            let kf = keyframes.clone();
            let disk = disk.clone();
            let mut renderer = aiostreams_thumbs::Renderer::new(
                aiostreams_thumbs::codec::Kind::from_codec_id(&kf.track.codec).unwrap(),
                kf.track.video.clone().unwrap(),
                settings.clone(),
            );
            let _ = std::thread::Builder::new()
                .name("thumbs-decode".into())
                .spawn(move || shared.run_decoder(&mut renderer, &kf, &disk, settings.keep_decoders, false));
        }
        self.wake.notify_all();
    }

    fn run_fetcher(&self, source: &mut Source, kf: &Keyframes) {
        loop {
            let (idx, is_hi) = {
                let mut s = self.state.lock().unwrap();
                loop {
                    if s.closed {
                        return;
                    }
                    if let Some(i) = next_hi_fetch(&s, kf) {
                        s.busy.insert(i);
                        break (i, true);
                    }
                    if let Some(i) = next_bg_fetch(&mut s, kf) {
                        s.busy.insert(i);
                        break (i, false);
                    }
                    s = self.wake.wait(s).unwrap();
                }
            };
            let fetch_started = Instant::now();
            let packet = source.packet(idx);
            let fetch_ms = fetch_started.elapsed().as_millis() as u64;
            let mut s = self.state.lock().unwrap();
            match packet {
                Ok(pkt) => {
                    if is_hi {
                        s.fetched_hi.push((idx, pkt, fetch_ms));
                    } else {
                        s.fetched_bg.push_back((idx, pkt, fetch_ms));
                    }
                }
                Err(e) => {
                    s.busy.remove(&idx);
                    s.failed.insert(idx);
                    if s.hover.is_some_and(|(ms, _)| kf.at(ms) == idx) {
                        s.hover = None;
                    }
                    s.row.retain(|&req_ms| kf.at(req_ms) != idx);
                    if !std::mem::replace(&mut s.failing, true) {
                        let ms = kf.entries[idx].time_ms;
                        log::warn!(target: "thumbnails", "fetch failed at {ms} ms: {e}");
                    }
                }
            }
            drop(s);
            self.wake.notify_all();
        }
    }

    fn run_decoder(
        &self,
        renderer: &mut aiostreams_thumbs::Renderer,
        kf: &Keyframes,
        disk: &DiskCache,
        keep: Duration,
        burst_only: bool,
    ) {
        if !burst_only {
            gentle_priority();
        }
        let mut last_used: Option<Instant> = None;
        let mut bg_logged: u64 = 0;
        loop {
            let (idx, packet, fetch_ms, was_hi) = {
                let mut s = self.state.lock().unwrap();
                loop {
                    if s.closed {
                        return;
                    }
                    let dropped = prune_stale_hi(&mut s, kf);
                    if dropped {
                        self.wake.notify_all();
                    }

                    // P0 hover first, then earliest P1 row tile, then (only once urgent queue is empty) P2/P3 bg.
                    let hover_idx = s.hover.map(|(ms, _)| kf.at(ms));
                    let hi_pos = hover_idx
                        .and_then(|h| s.fetched_hi.iter().position(|(i, _, _)| *i == h))
                        .or_else(|| {
                            s.row
                                .iter()
                                .map(|&ms| kf.at(ms))
                                .find_map(|r| s.fetched_hi.iter().position(|(i, _, _)| *i == r))
                        });
                    if let Some(pos) = hi_pos {
                        let (i, pkt, fms) = s.fetched_hi.swap_remove(pos);
                        self.wake.notify_all();
                        break (i, pkt, fms, true);
                    }
                    if !burst_only
                        && s.hover.is_none()
                        && s.row.is_empty()
                        && let Some((i, pkt, fms)) = s.fetched_bg.pop_front()
                    {
                        self.wake.notify_all();
                        break (i, pkt, fms, false);
                    }
                    if let Some(used_at) = last_used {
                        let elapsed = used_at.elapsed();
                        if elapsed >= keep {
                            renderer.release();
                            last_used = None;
                            continue;
                        }
                        let (next, _) = self.wake.wait_timeout(s, keep - elapsed).unwrap();
                        s = next;
                    } else {
                        s = self.wake.wait(s).unwrap();
                    }
                }
            };
            last_used = Some(Instant::now());

            let kf_ms = kf.entries[idx].time_ms;
            let seq = self.write_seq.fetch_add(1, Ordering::Relaxed);
            let decode_started = Instant::now();
            let rendered = renderer
                .render(&packet)
                .map_err(|e| e.to_string())
                .and_then(|jpeg| {
                    let len = jpeg.len() as u64;
                    disk.write(kf_ms, &jpeg, seq)
                        .map(|path| (path, len))
                        .map_err(|e| e.to_string())
                });
            let decode_ms = decode_started.elapsed().as_millis() as u64;
            if rendered.is_ok() {
                if was_hi {
                    log::info!(
                        target: "thumbnails",
                        "hi at={kf_ms}ms fetch={fetch_ms}ms decode={decode_ms}ms"
                    );
                } else {
                    bg_logged += 1;
                    if bg_logged == 1 || bg_logged.is_multiple_of(20) {
                        log::info!(
                            target: "thumbnails",
                            "bg #{bg_logged} at={kf_ms}ms fetch={fetch_ms}ms decode={decode_ms}ms"
                        );
                    }
                }
            }

            let (events, do_sweep) = {
                let mut s = self.state.lock().unwrap();
                s.busy.remove(&idx);
                let (path, _len) = match rendered {
                    Ok((path, len)) => {
                        s.failing = false;
                        s.cached.insert(kf_ms);
                        s.written_since_sweep = s.written_since_sweep.saturating_add(len);
                        (path, len)
                    }
                    Err(e) => {
                        s.failed.insert(idx);
                        if s.hover.is_some_and(|(ms, _)| kf.at(ms) == idx) {
                            s.hover = None;
                        }
                        s.row.retain(|&req_ms| kf.at(req_ms) != idx);
                        if !std::mem::replace(&mut s.failing, true) {
                            log::warn!(target: "thumbnails", "decode failed at {kf_ms} ms: {e}");
                        }
                        drop(s);
                        self.wake.notify_all();
                        continue;
                    }
                };
                let mut events = Vec::new();
                if let Some((req_ms, _)) = s.hover
                    && kf.at(req_ms) == idx
                {
                    s.hover = None;
                    events.push(Event::Thumbnail {
                        kind: KIND_SEEK,
                        request_ms: req_ms as i64,
                        position_ms: kf_ms,
                        path: path.clone(),
                    });
                }
                s.row.retain(|&req_ms| {
                    if kf.at(req_ms) == idx {
                        events.push(Event::Thumbnail {
                            kind: KIND_ROW,
                            request_ms: req_ms as i64,
                            position_ms: kf_ms,
                            path: path.clone(),
                        });
                        false
                    } else {
                        true
                    }
                });
                s.chapters.retain(|&req_ms| {
                    if kf.at(req_ms) == idx {
                        events.push(Event::Thumbnail {
                            kind: KIND_KEPT,
                            request_ms: req_ms as i64,
                            position_ms: kf_ms,
                            path: path.clone(),
                        });
                        false
                    } else {
                        true
                    }
                });
                if let Some(grids) = s.storyboard_marks.remove(&idx) {
                    for grid_ms in grids {
                        events.push(Event::Thumbnail {
                            kind: KIND_CACHE,
                            request_ms: grid_ms as i64,
                            position_ms: kf_ms,
                            path: path.clone(),
                        });
                    }
                }
                let do_sweep = if s.written_since_sweep >= SWEEP_EVERY_BYTES {
                    s.written_since_sweep = 0;
                    true
                } else {
                    false
                };
                (events, do_sweep)
            };

            self.wake.notify_all();
            self.emit_all(events);
            if do_sweep {
                sweep_cache(
                    &self.cache_root,
                    &disk.video_id,
                    MAX_CACHE_BYTES,
                    PRUNE_TARGET_BYTES,
                );
            }
        }
    }
}

fn prune_stale_hi(s: &mut State, kf: &Keyframes) -> bool {
    if s.fetched_hi.is_empty() {
        return false;
    }
    let before = s.fetched_hi.len();
    let hover_idx = s.hover.map(|(ms, _)| kf.at(ms));
    let row_idxs: Vec<usize> = s.row.iter().map(|&ms| kf.at(ms)).collect();
    let busy = &mut s.busy;
    s.fetched_hi.retain(|(i, _, _)| {
        let wanted = hover_idx == Some(*i) || row_idxs.contains(i);
        if !wanted {
            busy.remove(i);
        }
        wanted
    });
    s.fetched_hi.len() < before
}

fn next_hi_fetch(s: &State, kf: &Keyframes) -> Option<usize> {
    if s.fetched_hi.len() >= FETCHED_HI_CAP {
        return None;
    }
    let ready = |idx: usize| {
        let t = kf.entries[idx].time_ms;
        !s.cached.contains(&t) && !s.busy.contains(&idx) && !s.failed.contains(&idx)
    };
    if let Some((ms, _)) = s.hover {
        let i = kf.at(ms);
        if ready(i) {
            return Some(i);
        }
    }
    s.row.iter().map(|&ms| kf.at(ms)).find(|&i| ready(i))
}

fn next_bg_fetch(s: &mut State, kf: &Keyframes) -> Option<usize> {
    if s.buffering
        || s.hover.is_some()
        || !s.row.is_empty()
        || s.fetched_bg.len() >= FETCHED_BG_CAP
    {
        return None;
    }
    let ready = |idx: usize, s: &State| {
        let t = kf.entries[idx].time_ms;
        !s.cached.contains(&t) && !s.busy.contains(&idx) && !s.failed.contains(&idx)
    };
    if let Some(i) = s.chapters.iter().map(|&ms| kf.at(ms)).find(|&i| ready(i, s)) {
        return Some(i);
    }
    // Prune already-cached/failed storyboard marks without discarding temporarily busy P1 marks.
    let cached = &s.cached;
    let failed = &s.failed;
    s.storyboard.retain(|&(idx, _)| {
        let t = kf.entries[idx].time_ms;
        !cached.contains(&t) && !failed.contains(&idx)
    });
    s.storyboard
        .iter()
        .map(|&(idx, _)| idx)
        .find(|&idx| !s.busy.contains(&idx))
}

struct ThumbnailsHandle {
    shared: Arc<Shared>,
}

impl ThumbnailsHandle {
    fn new(
        url: String,
        options: Options,
        cache_root: PathBuf,
        buffering: bool,
        on: impl Fn(Event) + Send + Sync + 'static,
    ) -> Self {
        ThumbnailsHandle {
            shared: Arc::new(Shared {
                url,
                options,
                cache_root,
                state: Mutex::new(State {
                    stage: Stage::Idle(None),
                    playhead_ms: 0,
                    buffering,
                    closed: false,
                    hover: None,
                    row: Vec::new(),
                    chapters: Vec::new(),
                    storyboard: VecDeque::new(),
                    storyboard_marks: HashMap::new(),
                    busy: HashSet::new(),
                    failed: HashSet::new(),
                    failing: false,
                    fetched_hi: Vec::new(),
                    fetched_bg: VecDeque::new(),
                    cached: HashSet::new(),
                    written_since_sweep: 0,
                    keyframes: None,
                    disk: None,
                }),
                wake: Condvar::new(),
                write_seq: AtomicU64::new(0),
                on: Arc::new(on),
            }),
        }
    }

    fn prepare(&self, playhead_ms: u64) {
        let mut s = self.shared.state.lock().unwrap();
        if matches!(s.stage, Stage::Idle(_)) {
            s.playhead_ms = playhead_ms;
        }
        self.shared.ensure_open(&mut s);
    }

    fn want(&self, ms: u64, showing: Option<u64>) {
        let immediate = {
            let mut s = self.shared.state.lock().unwrap();
            s.failed.clear();
            if let (Some(kf), Some(disk)) = (s.keyframes.clone(), s.disk.clone())
                && !kf.entries.is_empty()
            {
                let kf_ms = kf.entries[kf.at(ms)].time_ms;
                if s.cached.contains(&kf_ms) {
                    s.hover = None;
                    prune_stale_hi(&mut s, &kf);
                    if showing == Some(kf_ms) {
                        None
                    } else {
                        Some(Event::Thumbnail {
                            kind: KIND_SEEK,
                            request_ms: ms as i64,
                            position_ms: kf_ms,
                            path: disk.web_path(kf_ms),
                        })
                    }
                } else {
                    s.hover = Some((ms, showing));
                    prune_stale_hi(&mut s, &kf);
                    None
                }
            } else {
                s.playhead_ms = ms;
                s.hover = Some((ms, showing));
                self.shared.ensure_open(&mut s);
                None
            }
        };
        self.shared.wake.notify_all();
        if let Some(e) = immediate {
            self.shared.emit(e);
        }
    }

    fn want_row(&self, positions: Vec<u64>, fetch: bool) {
        let immediate = {
            let mut s = self.shared.state.lock().unwrap();
            s.failed.clear();
            if let (Some(kf), Some(disk)) = (s.keyframes.clone(), s.disk.clone())
                && !kf.entries.is_empty()
            {
                let mut hits = Vec::new();
                let mut missing = Vec::new();
                for pos in positions {
                    let kf_ms = kf.entries[kf.at(pos)].time_ms;
                    if s.cached.contains(&kf_ms) {
                        hits.push(Event::Thumbnail {
                            kind: KIND_ROW,
                            request_ms: pos as i64,
                            position_ms: kf_ms,
                            path: disk.web_path(kf_ms),
                        });
                    } else if fetch {
                        missing.push(pos);
                    }
                }
                s.row = if fetch { missing } else { Vec::new() };
                prune_stale_hi(&mut s, &kf);
                hits
            } else {
                if fetch && !positions.is_empty() {
                    if let Some(&first) = positions.first() {
                        s.playhead_ms = first;
                    }
                    s.row = positions;
                    self.shared.ensure_open(&mut s);
                } else if !fetch {
                    s.row.clear();
                }
                Vec::new()
            }
        };
        self.shared.wake.notify_all();
        self.shared.emit_all(immediate);
    }

    fn keep(&self, positions: Vec<u64>) {
        let immediate = {
            let mut s = self.shared.state.lock().unwrap();
            if let (Some(kf), Some(disk)) = (s.keyframes.clone(), s.disk.clone())
                && !kf.entries.is_empty()
            {
                let mut hits = Vec::new();
                let mut missing = Vec::new();
                for pos in positions {
                    let kf_ms = kf.entries[kf.at(pos)].time_ms;
                    if s.cached.contains(&kf_ms) {
                        hits.push(Event::Thumbnail {
                            kind: KIND_KEPT,
                            request_ms: pos as i64,
                            position_ms: kf_ms,
                            path: disk.web_path(kf_ms),
                        });
                    } else {
                        missing.push(pos);
                    }
                }
                s.chapters = missing;
                hits
            } else {
                s.chapters = positions;
                if !s.chapters.is_empty() {
                    self.shared.ensure_open(&mut s);
                }
                Vec::new()
            }
        };
        self.shared.wake.notify_all();
        self.shared.emit_all(immediate);
    }

    fn set_buffering(&self, buffering: bool) {
        let mut s = self.shared.state.lock().unwrap();
        if s.buffering != buffering {
            s.buffering = buffering;
            drop(s);
            self.shared.wake.notify_all();
        }
    }
}

impl Drop for ThumbnailsHandle {
    fn drop(&mut self) {
        self.shared.state.lock().unwrap().closed = true;
        self.shared.wake.notify_all();
    }
}

fn read_long_array(env: &JNIEnv, arr: &JLongArray) -> Vec<u64> {
    let Ok(len) = env.get_array_length(arr) else {
        return Vec::new();
    };
    let mut raw = vec![0i64; len.max(0) as usize];
    if env.get_long_array_region(arr, 0, &mut raw).is_err() {
        return Vec::new();
    }
    raw.into_iter().map(|v| v.max(0) as u64).collect()
}

/// Backs `Thumbnails.open`.
#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_viren070_aiostreams_natives_Thumbnails_open(
    mut env: JNIEnv,
    _class: JClass,
    url: JString,
    headers: JObjectArray,
    ca_pem: JByteArray,
    cache_dir: JString,
    buffering: jboolean,
    listener: JObject,
) -> jlong {
    let e = |e: jni::errors::Error| e.to_string();
    let opened = (|| -> Result<ThumbnailsHandle, String> {
        let options = Options {
            timeout: Duration::from_secs(10),
            connect_timeout: Duration::from_secs(5),
            ..Options::default()
        };
        let options = crate::http::options(&mut env, &headers, &ca_pem, options)?;
        let url: String = env.get_string(&url).map_err(e)?.into();
        let cache_dir: String = env.get_string(&cache_dir).map_err(e)?.into();
        let vm = env.get_java_vm().map_err(e)?;
        let listener = env.new_global_ref(listener).map_err(e)?;
        let on = move |event: Event| {
            let Ok(mut env) = vm.attach_current_thread_as_daemon() else {
                return;
            };
            let _ = env.with_local_frame(8, |env| -> jni::errors::Result<()> {
                let (kind, req, pos, path, error) = match event {
                    Event::Thumbnail {
                        kind,
                        request_ms,
                        position_ms,
                        path,
                    } => (
                        kind as jint,
                        request_ms as jlong,
                        position_ms as jlong,
                        JObject::from(env.new_string(path)?),
                        JObject::null(),
                    ),
                    Event::Unavailable(reason) => (
                        -1,
                        -1,
                        -1,
                        JObject::null(),
                        JObject::from(env.new_string(reason)?),
                    ),
                };
                let called = env.call_method(
                    &listener,
                    "onThumbnail",
                    "(IJJLjava/lang/String;Ljava/lang/String;)V",
                    &[
                        JValue::Int(kind),
                        JValue::Long(req),
                        JValue::Long(pos),
                        JValue::Object(&path),
                        JValue::Object(&error),
                    ],
                );
                if called.is_err() {
                    env.exception_clear()?;
                }
                Ok(())
            });
        };
        Ok(ThumbnailsHandle::new(
            url,
            options,
            PathBuf::from(cache_dir),
            buffering != 0,
            on,
        ))
    })();
    match opened {
        Ok(thumbnails) => Box::into_raw(Box::new(thumbnails)) as jlong,
        Err(error) => {
            let _ = env.throw_new("java/io/IOException", error);
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_viren070_aiostreams_natives_Thumbnails_prepare(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    playhead_ms: jlong,
) {
    if let Some(h) = unsafe { (handle as *const ThumbnailsHandle).as_ref() } {
        h.prepare(playhead_ms.max(0) as u64);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_viren070_aiostreams_natives_Thumbnails_want(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    position_ms: jlong,
    showing_ms: jlong,
) {
    if let Some(h) = unsafe { (handle as *const ThumbnailsHandle).as_ref() } {
        h.want(position_ms.max(0) as u64, u64::try_from(showing_ms).ok());
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_viren070_aiostreams_natives_Thumbnails_wantRow(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    positions_ms: JLongArray,
    fetch: jboolean,
) {
    if let Some(h) = unsafe { (handle as *const ThumbnailsHandle).as_ref() } {
        h.want_row(read_long_array(&env, &positions_ms), fetch != 0);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_viren070_aiostreams_natives_Thumbnails_keep(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    positions_ms: JLongArray,
) {
    if let Some(h) = unsafe { (handle as *const ThumbnailsHandle).as_ref() } {
        h.keep(read_long_array(&env, &positions_ms));
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_viren070_aiostreams_natives_Thumbnails_setBuffering(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    buffering: jboolean,
) {
    if let Some(h) = unsafe { (handle as *const ThumbnailsHandle).as_ref() } {
        h.set_buffering(buffering != 0);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_io_github_viren070_aiostreams_natives_Thumbnails_close(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if handle != 0 {
        drop(unsafe { Box::from_raw(handle as *mut ThumbnailsHandle) });
    }
}
