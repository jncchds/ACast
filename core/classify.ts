import type { HlsSegmentFormat, MediaKind } from './types';

function pathOf(url: string): string | null {
  try {
    return new URL(url, location.href).pathname.toLowerCase();
  } catch {
    return null;
  }
}

/** Classify a URL by its file extension. */
export function classifyUrl(url: string): MediaKind | null {
  const p = pathOf(url);
  if (!p) return null;
  if (p.endsWith('.m3u8') || p.endsWith('.m3u')) return 'hls';
  if (p.endsWith('.mpd')) return 'dash';
  if (/\.(mp4|m4v|webm|mov|mkv|ogv)$/.test(p)) return 'progressive';
  return null;
}

/** Classify a response by its Content-Type header (manifests only). */
export function classifyContentType(ct: string | null | undefined): MediaKind | null {
  if (!ct) return null;
  if (/mpegurl/i.test(ct)) return 'hls';
  if (/dash\+xml/i.test(ct)) return 'dash';
  return null;
}

/** Manifest kinds are the only ones we accept from network sniffing (segments look like progressive files). */
export function isManifestKind(kind: MediaKind | null): kind is 'hls' | 'dash' {
  return kind === 'hls' || kind === 'dash';
}

export function contentTypeFor(kind: MediaKind, url: string): string {
  if (kind === 'hls') return 'application/x-mpegurl';
  if (kind === 'dash') return 'application/dash+xml';
  const p = pathOf(url) ?? '';
  if (p.endsWith('.webm')) return 'video/webm';
  if (p.endsWith('.mov')) return 'video/quicktime';
  if (p.endsWith('.mkv')) return 'video/x-matroska';
  if (p.endsWith('.ogv')) return 'video/ogg';
  return 'video/mp4';
}

export interface HlsInfo {
  isMaster: boolean;
  /** Absolute URLs of variant playlists (master only). */
  variants: string[];
  /** Segment format (media playlists only). */
  segmentFormat?: HlsSegmentFormat;
}

/** Parse just enough of an HLS playlist to know what it is. */
export function inspectHls(text: string, baseUrl: string): HlsInfo | null {
  if (!text.trimStart().startsWith('#EXTM3U')) return null;
  const lines = text.split(/\r?\n/).map((l) => l.trim());
  const abs = (u: string) => {
    try {
      return new URL(u, baseUrl).href;
    } catch {
      return u;
    }
  };

  if (lines.some((l) => l.startsWith('#EXT-X-STREAM-INF'))) {
    const variants: string[] = [];
    for (let i = 0; i < lines.length; i++) {
      if (lines[i].startsWith('#EXT-X-STREAM-INF')) {
        const next = lines.slice(i + 1).find((l) => l && !l.startsWith('#'));
        if (next) variants.push(abs(next));
      }
      // Audio / subtitle renditions referenced by URI="..."
      const m = /^#EXT-X-MEDIA:.*URI="([^"]+)"/.exec(lines[i]);
      if (m) variants.push(abs(m[1]));
    }
    return { isMaster: true, variants };
  }

  let segmentFormat: HlsSegmentFormat = 'ts';
  if (lines.some((l) => l.startsWith('#EXT-X-MAP'))) {
    segmentFormat = 'fmp4';
  } else {
    const firstSeg = lines.find((l) => l && !l.startsWith('#'));
    const p = firstSeg ? pathOf(abs(firstSeg)) ?? '' : '';
    if (/\.(mp4|m4s|m4v|cmfv)$/.test(p)) segmentFormat = 'fmp4';
    else if (/\.(aac|adts)$/.test(p)) segmentFormat = 'aac';
  }
  return { isMaster: false, variants: [], segmentFormat };
}
