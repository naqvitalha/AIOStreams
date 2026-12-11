import assert from 'node:assert/strict';
import test from 'node:test';
import type { Thumbnail } from './engine';
import { snapGridTarget, thumbnailFeed, type Open } from './thumbnails';

type Emit = (thumbnail: Thumbnail | null) => void;

function mockNative() {
  let emit: Emit = () => {};
  const calls: {
    want: [number, number | undefined][];
    wantRow: [number[], boolean][];
    keep: number[][];
    prepare: (number | undefined)[];
    stopped: number;
  } = { want: [], wantRow: [], keep: [], prepare: [], stopped: 0 };

  const open: Open = (onThumbnail) => {
    emit = onThumbnail;
    return {
      want(ms, showingMs) {
        calls.want.push([ms, showingMs]);
      },
      wantRow(positionsMs, fetch) {
        calls.wantRow.push([positionsMs, fetch]);
      },
      keep(positionsMs) {
        calls.keep.push(positionsMs);
      },
      prepare(playheadMs) {
        calls.prepare.push(playheadMs);
      },
      stop() {
        calls.stopped += 1;
      },
    };
  };

  return { open, calls, emit: (t: Thumbnail | null) => emit(t) };
}

test('snapGridTarget aligns to clean stepMs multiples and clamps cleanly at 0 and EOF', () => {
  const step = 10_000;
  // Stepping forward from fractional playhead 14:23.45 -> 14:30
  assert.equal(snapGridTarget(null, 863_450, step, 1, 7_200_000), 870_000);
  // Stepping backward from 14:23.45 -> 14:20
  assert.equal(snapGridTarget(null, 863_450, -step, 1, 7_200_000), 860_000);
  // Exact-on-grid playhead 14:30 with lastToMs=null steps cleanly +10s -> 14:40 and -10s -> 14:20
  assert.equal(snapGridTarget(null, 870_000, step, 1, 7_200_000), 880_000);
  assert.equal(snapGridTarget(null, 870_000, -step, 1, 7_200_000), 860_000);
  // Already on grid 14:30 stepping +20s -> 14:50
  assert.equal(snapGridTarget(870_000, 863_450, step, 2, 7_200_000), 890_000);
  // Clamp at 0
  assert.equal(snapGridTarget(null, 4_000, -step, 1, 7_200_000), 0);
  // Ragged EOF 2:00:34.5 clamps to clean grid 2:00:30, NOT 2:00:34.5
  assert.equal(snapGridTarget(7_220_000, 0, step, 3, 7_234_500), 7_230_000);
  // Short clip < stepMs clamps cleanly to 0
  assert.equal(snapGridTarget(null, 2_000, step, 1, 7_500), 0);
});

test('pre-filled 30s cache batch populates row() immediately and survives closing the strip', () => {
  const m = mockNative();
  const feed = thumbnailFeed(m.open);

  m.emit({ positionMs: 60_000, requestMs: 60_000, kind: 'cache', src: '/thumbnail/abc/60000.jpg' });
  m.emit({ positionMs: 90_000, requestMs: 90_000, kind: 'cache', src: '/thumbnail/abc/90000.jpg' });

  assert.equal(feed.row()?.get(60_000)?.src, '/thumbnail/abc/60000.jpg');
  assert.equal(feed.row()?.get(90_000)?.src, '/thumbnail/abc/90000.jpg');

  // Closing the strip clears native urgent work ([], false) but keeps row() warm for reopen
  feed.wantRow(null);
  assert.deepEqual(m.calls.wantRow.at(-1), [[], false]);
  assert.equal(feed.row()?.get(60_000)?.src, '/thumbnail/abc/60000.jpg');
  feed.stop();
});

test('wantRow sends only missing positions center-out and distinguishes sliding (fetch=false) vs stopped (fetch=true)', () => {
  const m = mockNative();
  const feed = thumbnailFeed(m.open);

  m.emit({ positionMs: 60_000, requestMs: 60_000, kind: 'cache', src: '/thumbnail/abc/60000.jpg' });
  const tiles = [40_000, 50_000, 60_000, 70_000, 80_000];

  // Sliding: fetch=false, center-out order, skips 60_000 already in row()
  feed.wantRow(tiles, 60_000, false);
  assert.deepEqual(m.calls.wantRow.at(-1), [[50_000, 70_000, 40_000, 80_000], false]);

  // Stopped: fetch=true
  feed.wantRow(tiles, 60_000, true);
  assert.deepEqual(m.calls.wantRow.at(-1), [[50_000, 70_000, 40_000, 80_000], true]);

  // Receiving parallel row results updates row() directly by requestMs
  m.emit({ positionMs: 69_200, requestMs: 70_000, kind: 'row', src: '/thumbnail/abc/69200.jpg' });
  assert.equal(feed.row()?.get(70_000)?.src, '/thumbnail/abc/69200.jpg');
  feed.stop();
});

test('row, cache, and kept responses never hijack seek-bar current() preview and continuous drag works', () => {
  const m = mockNative();
  const feed = thumbnailFeed(m.open);

  feed.want(30_000);
  // Simulate second throttled ask after pointer moved
  feed.want(120_000);
  // Reply for 30_000 arrives while pointer moved to 120_000 within 80ms throttle window -> shows immediately!
  m.emit({ positionMs: 29_500, requestMs: 30_000, kind: 'seek', src: '/thumbnail/abc/29500.jpg' });
  assert.equal(feed.current()?.src, '/thumbnail/abc/29500.jpg');

  // Row, cache, and kept responses must NOT overwrite current()
  m.emit({ positionMs: 70_000, requestMs: 70_000, kind: 'row', src: '/thumbnail/abc/70000.jpg' });
  m.emit({ positionMs: 90_000, requestMs: 90_000, kind: 'cache', src: '/thumbnail/abc/90000.jpg' });
  m.emit({ positionMs: 150_000, requestMs: 150_000, kind: 'kept', src: '/thumbnail/abc/150000.jpg' });
  assert.equal(feed.current()?.src, '/thumbnail/abc/29500.jpg');

  // Never asked seek reply (unknown requestMs) is ignored
  m.emit({ positionMs: 5_000, requestMs: 5_000, kind: 'seek', src: '/thumbnail/abc/5000.jpg' });
  assert.equal(feed.current()?.src, '/thumbnail/abc/29500.jpg');
  feed.stop();
});

test('keep() preserves fractional chapter keys across keep([]) during buffering', () => {
  const m = mockNative();
  const feed = thumbnailFeed(m.open);

  const chapterStart = 123_456.78;
  feed.keep([chapterStart, 240_000], 100_000);
  assert.deepEqual(m.calls.keep.at(-1), [123_457, 240_000]);

  // Buffering / drawer close calls keep([]) while reply is still in flight
  feed.keep([]);

  m.emit({
    positionMs: 123_000,
    requestMs: 123_457,
    kind: 'kept',
    src: '/thumbnail/abc/123000.jpg',
  });
  const pic = feed.kept()?.get(chapterStart);
  assert.equal(pic?.src, '/thumbnail/abc/123000.jpg');
  assert.equal(pic?.positionMs, 123_000);
  feed.stop();
});

test('unavailable (null) disables feed cleanly and forwards prepare(playheadMs)', () => {
  const m = mockNative();
  const feed = thumbnailFeed(m.open);

  feed.prepare(45_678.9);
  assert.deepEqual(m.calls.prepare, [45_679]);

  m.emit(null);
  assert.equal(feed.row(), null);
  assert.equal(feed.kept(), null);
  assert.equal(feed.current(), null);

  const prevCount = m.calls.wantRow.length;
  feed.wantRow([0, 10_000], 0, true);
  assert.equal(m.calls.wantRow.length, prevCount);
  feed.stop();
});

test('backwards-compatible desktop engine (no wantRow/keep/kind) still works serially', () => {
  let emit: Emit = () => {};
  const wanted: number[] = [];
  const open: Open = (onThumbnail) => {
    emit = onThumbnail;
    return {
      want(ms) {
        wanted.push(ms);
      },
      prepare() {},
      stop() {},
    };
  };
  const feed = thumbnailFeed(open);
  feed.wantRow([10_000, 20_000], 10_000, true);
  assert.deepEqual(wanted, [10_000]);

  emit({ positionMs: 9_800, src: '/thumbnail/1-9800.jpg' });
  assert.equal(feed.row()?.get(10_000)?.src, '/thumbnail/1-9800.jpg');
  assert.deepEqual(wanted, [10_000, 20_000]);
  feed.stop();
});
