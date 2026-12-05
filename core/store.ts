import { classifyUrl, contentTypeFor, inspectHls } from './classify';
import type { Candidate, CandidateSource, CastRequest, MediaKind } from './types';

/**
 * Per-frame registry of manifest URLs seen on the network.
 * Players that use MediaSource expose only a `blob:` URL on the <video>,
 * so the real stream URL has to be recovered from here.
 */
const manifests = new Map<string, Candidate>();
/** Variant playlists referenced by a known master: never offered on their own. */
const children = new Set<string>();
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

  if (kind === 'dash') c.isMaster = true;
  if (kind === 'hls' && text) {
    const info = inspectHls(text, url);
    if (!info) return; // not actually a playlist
    c.isMaster = info.isMaster;
    if (info.segmentFormat) c.hlsSegmentFormat = info.segmentFormat;
    for (const v of info.variants) children.add(v);
  }
  manifests.set(url, c);
  emit();
}

/** Top-level manifests in this frame, best first: master playlists / DASH, then HLS media playlists; newest first. */
export function manifestList(): Candidate[] {
  const list = [...manifests.values()].filter((c) => !children.has(c.url));
  const rank = (c: Candidate) => (c.isMaster === true ? 2 : c.isMaster === undefined ? 1 : 0);
  return list.sort((a, b) => rank(b) - rank(a) || b.seenAt - a.seenAt);
}

/** Streams the user picked for a MediaSource video when the page has several (we can't tell them apart). */
const chosen = new WeakMap<HTMLVideoElement, Candidate>();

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

/** Pick the URL to cast for a given <video>. */
export function candidateFor(video: HTMLVideoElement): Candidate | null {
  const src = elementSrc(video);
  if (/^https?:/i.test(src)) {
    const kind: MediaKind = classifyUrl(src) ?? 'progressive';
    const known = manifests.get(src);
    return known ?? { url: src, kind, source: 'element', seenAt: Date.now() };
  }
  // blob: (MediaSource) or no src yet → fall back to sniffed manifests.
  return chosen.get(video) ?? manifestList()[0] ?? null;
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
    pageUrl: location.origin,
  };
}
