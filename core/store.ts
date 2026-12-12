import { classifyUrl, contentTypeFor, dashDuration, inspectHls } from './classify';
import type { Candidate, CandidateSource, CastRequest, MediaKind, Subtitle } from './types';

/**
 * Per-frame registry of manifest URLs seen on the network.
 * Players that use MediaSource expose only a `blob:` URL on the <video>,
 * so the real stream URL has to be recovered from here.
 */
const manifests = new Map<string, Candidate>();
/** Variant playlist → its master. Variants are never offered on their own. */
const parentOf = new Map<string, string>();
const listeners = new Set<() => void>();

export function onStoreChange(fn: () => void): void {
  listeners.add(fn);
}

function emit(): void {
  for (const fn of listeners) fn();
}

export function addManifest(url: string, kind: 'hls' | 'dash', source: CandidateSource, text?: string): void {
  if (!/^https?:/i.test(url)) return;
  const existing = manifests.get(url);
  const c: Candidate = existing ?? { url, kind, source, seenAt: Date.now() };
  c.seenAt = Date.now();

  if (kind === 'dash') {
    c.isMaster = true;
    if (text) c.duration = dashDuration(text);
  }
  if (kind === 'hls' && text) {
    const info = inspectHls(text, url);
    if (!info) return; // not actually a playlist
    c.isMaster = info.isMaster;
    if (info.segmentFormat) c.hlsSegmentFormat = info.segmentFormat;
    if (info.duration !== undefined) c.duration = info.duration;
    for (const v of info.variants) {
      parentOf.set(v, url);
      const known = manifests.get(v)?.duration;
      if (known !== undefined) c.duration ??= known;
    }
  }
  manifests.set(url, c);
  // A master playlist has no length of its own: take it from the first variant we see.
  const parent = manifests.get(parentOf.get(url) ?? '');
  if (parent && c.duration !== undefined) parent.duration ??= c.duration;
  emit();
}

/** Top-level manifests in this frame, best first: master playlists / DASH, then HLS media playlists; newest first. */
export function manifestList(): Candidate[] {
  const list = [...manifests.values()].filter((c) => !parentOf.has(c.url));
  const rank = (c: Candidate) => (c.isMaster === true ? 2 : c.isMaster === undefined ? 1 : 0);
  return list.sort((a, b) => rank(b) - rank(a) || b.seenAt - a.seenAt);
}

/** Streams the user picked for a MediaSource video when matching by length left more than one. */
const chosen = new Map<HTMLVideoElement, Candidate>();

export function choose(video: HTMLVideoElement, c: Candidate): void {
  chosen.set(video, c);
}

export function hasChoice(video: HTMLVideoElement): boolean {
  return chosen.has(video);
}

function elementSrc(video: HTMLVideoElement): string {
  return video.currentSrc || video.src || video.querySelector('source')?.src || '';
}

/** true when the element plays through MediaSource (blob: URL), i.e. its real stream URL must be sniffed. */
export function usesMse(video: HTMLVideoElement): boolean {
  return !/^https?:/i.test(elementSrc(video));
}

const sameLength = (a: number, b: number) => Math.abs(a - b) <= Math.max(1.5, b * 0.02);

/**
 * Sniffed manifests that could feed this MediaSource video, best first. A MediaSource can't tell us its
 * source URL, so we match by length: on-demand streams by duration, live players to live manifests.
 * Streams the user already assigned to another player are left out.
 */
export function optionsFor(video: HTMLVideoElement): Candidate[] {
  for (const v of chosen.keys()) if (!v.isConnected) chosen.delete(v);
  const taken = new Set([...chosen].filter(([v]) => v !== video).map(([, c]) => c.url));
  const list = manifestList().filter((c) => !taken.has(c.url));
  const d = video.duration;
  let matching: Candidate[] = [];
  if (d === Infinity) matching = list.filter((c) => c.duration === undefined);
  else if (d > 0) matching = list.filter((c) => c.duration !== undefined && sameLength(c.duration, d));
  return matching.length ? matching : list;
}

/** Pick the URL to cast for a given <video>. */
export function candidateFor(video: HTMLVideoElement): Candidate | null {
  const src = elementSrc(video);
  if (/^https?:/i.test(src)) {
    const kind: MediaKind = classifyUrl(src) ?? 'progressive';
    const known = manifests.get(src);
    return known ?? { url: src, kind, source: 'element', seenAt: Date.now() };
  }
  // blob: (MediaSource) or no src yet → fall back to sniffed manifests.
  return chosen.get(video) ?? optionsFor(video)[0] ?? null;
}

/** WebVTT files declared with `<track>`. Subtitles inside an HLS/DASH manifest are found by the TV itself. */
function subtitlesOf(video: HTMLVideoElement): Subtitle[] | undefined {
  const list = [...video.querySelectorAll('track')]
    .filter((t) => (t.kind === 'subtitles' || t.kind === 'captions') && /^https?:/i.test(t.src))
    .slice(0, 20)
    .map((t) => ({
      url: t.src,
      label: t.label || t.srclang || 'Subtitles',
      language: t.srclang || undefined,
      active: t.track.mode === 'showing' || undefined,
    }));
  return list.length ? list : undefined;
}

export function buildRequest(video: HTMLVideoElement, c: Candidate): CastRequest {
  const isLive = video.duration === Infinity;
  return {
    url: c.url,
    kind: c.kind,
    contentType: contentTypeFor(c.kind, c.url),
    hlsSegmentFormat: c.hlsSegmentFormat,
    currentTime: isLive || !isFinite(video.currentTime) ? 0 : video.currentTime,
    isLive,
    title: document.title || location.hostname,
    poster: video.poster || undefined,
    subtitles: subtitlesOf(video),
    pageUrl: location.origin,
  };
}
