import { blobAddress, type BlobAddress } from '@/lib/artwork/shrink';
import type { PlayerEngine, Thumbnail } from './engine';

/** The seek bar's picture: the newest answer to the positions it asks for, cleared when it stops asking. */
export interface ThumbnailFeed {
  /** Asks for the keyframe at or before `ms`, or with null, for none. */
  want(ms: number | null): void;
  current(): Thumbnail | null;
  /** Asks for a picture at each of `positions`, nearest `focusMs` first, or with null, for none. */
  wantRow(positions: number[] | null, focusMs?: number, fetch?: boolean): void;
  /** The row's pictures by position, or null when the file has none. */
  row(): ReadonlyMap<number, Thumbnail> | null;
  /** As `wantRow`, but only while nothing else asks, and kept until the feed stops. */
  keep(positions: number[], focusMs?: number): void;
  /** The kept pictures by position, or null when the file has none. */
  kept(): ReadonlyMap<number, Thumbnail> | null;
  subscribe(listener: () => void): () => void;
}

/** Faster pictures don't look smoother, and each costs the app a decode and the page a draw. */
const ASK_MS = 80;
/** How long a row waits on a picture before moving on without it. */
const ROW_WAIT_MS = 5000;
/** Pictures a serial row keeps for positions it no longer shows, for going back. */
const ROW_KEPT = 16;
/** How long an ask may still be answered, after the app drops it for a newer one. */
const ANSWERABLE_MS = 15_000;

export type Open = (
  onThumbnail: (thumbnail: Thumbnail | null) => void
) => ReturnType<NonNullable<PlayerEngine['thumbnails']>>;

interface Ask {
  seek: boolean;
  row: boolean;
  kept: boolean;
  at: number;
}

export const nearestFirst = (positions: number[], focusMs: number) =>
  [...positions].sort((a, b) => Math.abs(a - focusMs) - Math.abs(b - focusMs));

/** Snaps a Fire TV remote scrub step onto clean `stepMs` grid marks and clamps cleanly before EOF. */
export function snapGridTarget(
  lastToMs: number | null,
  baseMs: number,
  deltaMs: number,
  steps: number,
  durationMs: number
): number {
  const stepMs = Math.abs(deltaMs);
  if (!stepMs) {
    const raw = (lastToMs ?? baseMs) + deltaMs * steps;
    return Math.max(0, durationMs ? Math.min(durationMs, raw) : raw);
  }
  const anchor =
    deltaMs > 0
      ? Math.floor(baseMs / stepMs) * stepMs
      : Math.ceil(baseMs / stepMs) * stepMs;
  const maxGrid = durationMs
    ? Math.floor(durationMs / stepMs) * stepMs
    : Infinity;
  const next = (lastToMs ?? anchor) + deltaMs * steps;
  return Math.min(maxGrid, Math.max(0, next));
}

export function thumbnailFeed(
  open: Open
): ThumbnailFeed & { prepare(playheadMs?: number): void; stop(): void } {
  const listeners = new Set<() => void>();
  const notify = () => listeners.forEach((listener) => listener());
  let current: Thumbnail | null = null;
  let wanted: number | null = null;
  let none = false;
  let stopped = false;
  let asked = -Infinity;
  let timer: ReturnType<typeof setTimeout> | undefined;
  /*
   * Legacy serial engines name their keyframe, not the position asked. The smallest open ask
   * at or after it always has that keyframe, whichever ask it answers.
   */
  const asks = new Map<number, Ask>();
  let rowWanted: number[] = [];
  let row = new Map<number, Thumbnail>();
  const rowSkipped = new Set<number>();
  let keptWanted: number[] = [];
  let kept = new Map<number, Thumbnail>();
  const keptDone = new Set<number>();
  const keptSkipped = new Set<number>();
  /** Maps rounded wire ms back to original (possibly fractional) chapter startMs keys. */
  const keptKeys = new Map<number, number[]>();
  /** Monotonic counter for seek requests so continuous drag accepts the latest in-flight reply while dropping older out-of-order ones. */
  let seekSeq = 0;
  let shownSeekSeq = 0;
  const seekOrder = new Map<number, number>();
  const addresses: BlobAddress[] = [];
  let asking: { ms: number; kept: boolean } | null = null;
  let askTimer: ReturnType<typeof setTimeout> | undefined;

  const show = (next: Thumbnail | null) => {
    if (next === current) return;
    current = next;
    notify();
  };
  const setRow = (ms: number, thumbnail: Thumbnail) => {
    if (row.get(ms)?.src === thumbnail.src) return;
    row = new Map(row).set(ms, thumbnail);
    notify();
  };
  const setKept = (wireMs: number, thumbnail: Thumbnail) => {
    const keys = keptKeys.get(wireMs) ?? [wireMs];
    let changed = false;
    const next = new Map(kept);
    for (const k of keys) {
      if (next.get(k)?.src !== thumbnail.src) {
        next.set(k, thumbnail);
        changed = true;
      }
    }
    if (changed) {
      kept = next;
      notify();
    }
  };
  const note = (ms: number, by: keyof Omit<Ask, 'at'>) => {
    const now = performance.now();
    for (const [p, ask] of asks)
      if (now - ask.at > ANSWERABLE_MS) asks.delete(p);
    const ask = asks.get(ms) ?? { seek: false, row: false, kept: false, at: 0 };
    ask[by] = true;
    ask.at = now;
    asks.set(ms, ask);
  };
  const ownerOf = (keyframeMs: number) => {
    let owner: number | undefined;
    let last: number | undefined;
    for (const p of asks.keys()) {
      if (p >= keyframeMs && (owner === undefined || p < owner)) owner = p;
      if (last === undefined || p > last) last = p;
    }
    return owner ?? last;
  };
  const drop = () => {
    clearTimeout(askTimer);
    asking = null;
  };
  // Legacy in-memory servers may evict a copy before the chapter list shows it.
  const hold = async (ms: number, thumbnail: Thumbnail) => {
    if (thumbnail.src.startsWith('/thumbnail/')) return setKept(ms, thumbnail);
    try {
      const res = await fetch(thumbnail.src);
      if (!res.ok) throw new Error(String(res.status));
      const address = await blobAddress(await res.blob());
      if (stopped) return address.revoke();
      addresses.push(address);
      setKept(ms, { ...thumbnail, src: address.src });
    } catch {
      keptDone.delete(ms);
      keptSkipped.add(ms);
    }
  };
  const ask = (ms: number, forKept: boolean) => {
    asking = { ms, kept: forKept };
    askTimer = setTimeout(() => {
      (forKept ? keptSkipped : rowSkipped).add(ms);
      asking = null;
      askNext();
    }, ROW_WAIT_MS);
    note(ms, forKept ? 'kept' : 'row');
    requests.want(ms);
  };
  const askNext = () => {
    if (asking || none || stopped) return;
    if (!requests.wantRow) {
      const forRow = rowWanted.find((p) => !row.has(p) && !rowSkipped.has(p));
      if (forRow !== undefined) return ask(forRow, false);
    }
    if (requests.keep) return;
    // Kept pictures wait, so they never slow down the ones being looked at.
    if (wanted !== null || rowWanted.length) return;
    const toKeep = keptWanted.find(
      (p) => !keptDone.has(p) && !keptSkipped.has(p)
    );
    if (toKeep !== undefined) ask(toKeep, true);
  };

  const requests = open((thumbnail) => {
    if (!thumbnail) {
      none = true;
      drop();
      current = null;
      return notify();
    }
    // Tagged responses from the parallel Android engine route strictly by kind + requestMs.
    if (thumbnail.kind !== undefined && thumbnail.requestMs !== undefined) {
      const req = thumbnail.requestMs;
      if (thumbnail.kind === 'cache' || thumbnail.kind === 'row') {
        setRow(req, thumbnail);
      } else if (thumbnail.kind === 'kept') {
        if (!keptDone.has(req)) {
          keptDone.add(req);
          void hold(req, thumbnail);
        }
      } else if (thumbnail.kind === 'seek') {
        const seq = seekOrder.get(req);
        if (wanted !== null && seq !== undefined && seq >= shownSeekSeq) {
          shownSeekSeq = seq;
          show(thumbnail);
        }
      }
      return;
    }
    const ms = ownerOf(thumbnail.positionMs);
    const owner = ms === undefined ? undefined : asks.get(ms);
    if (ms === undefined || !owner)
      return show(wanted === null ? null : thumbnail);
    asks.delete(ms);
    if (owner.seek) show(wanted === null ? null : thumbnail);
    if (owner.row && rowWanted.length) setRow(ms, thumbnail);
    if (owner.kept && !keptDone.has(ms)) {
      keptDone.add(ms);
      void hold(ms, thumbnail);
    }
    if (asking?.ms === ms) {
      drop();
      askNext();
    }
  });
  return {
    want(ms) {
      wanted = ms === null ? null : Math.round(ms);
      if (wanted === null) {
        show(null);
        return askNext();
      }
      if (asking?.kept) drop();
      if (none || timer) return;
      const send = () => {
        timer = undefined;
        asked = performance.now();
        if (wanted === null) return;
        seekOrder.set(wanted, ++seekSeq);
        note(wanted, 'seek');
        requests.want(wanted, current?.positionMs);
      };
      const wait = asked + ASK_MS - performance.now();
      if (wait <= 0) send();
      else timer = setTimeout(send, wait);
    },
    wantRow(positions, focusMs = 0, fetch = true) {
      if (!positions) {
        rowWanted = [];
        rowSkipped.clear();
        if (requests.wantRow) {
          // Keep cached URL map warm in JS so re-opening the strip is instant.
          if (!none && !stopped) requests.wantRow([], false);
          return;
        }
        if (row.size) row = new Map();
        return askNext();
      }
      const rounded = positions.map((p) => Math.round(p));
      rowWanted = nearestFirst(rounded, Math.round(focusMs));
      if (requests.wantRow) {
        if (!none && !stopped) {
          requests.wantRow(
            rowWanted.filter((p) => !row.has(p)),
            fetch
          );
        }
        return;
      }
      const stale = [...row.keys()].filter((p) => !rounded.includes(p));
      if (stale.length > ROW_KEPT) {
        row = new Map(row);
        for (const p of stale.slice(0, stale.length - ROW_KEPT)) row.delete(p);
      }
      if (asking?.kept) drop();
      askNext();
    },
    row: () => (none ? null : row),
    keep(positions, focusMs = 0) {
      const wire: number[] = [];
      for (const orig of positions) {
        const r = Math.round(orig);
        const list = keptKeys.get(r);
        if (list) {
          if (!list.includes(orig)) list.push(orig);
        } else {
          keptKeys.set(r, [orig]);
        }
        if (!wire.includes(r)) wire.push(r);
      }
      keptWanted = nearestFirst(wire, Math.round(focusMs));
      keptSkipped.clear();
      if (requests.keep) {
        if (!none && !stopped) {
          requests.keep(keptWanted.filter((p) => !keptDone.has(p)));
        }
        return;
      }
      askNext();
    },
    kept: () => (none ? null : kept),
    prepare(playheadMs?: number) {
      if (!none)
        requests.prepare(
          playheadMs === undefined ? undefined : Math.round(playheadMs)
        );
    },
    current: () => current,
    subscribe(listener) {
      listeners.add(listener);
      return () => void listeners.delete(listener);
    },
    stop() {
      stopped = true;
      clearTimeout(timer);
      drop();
      requests.stop();
      for (const address of addresses) address.revoke();
    },
  };
}
