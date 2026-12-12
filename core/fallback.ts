import type { CastRequest, Subtitle } from './types';

/** URL of the ACast cast page on GitHub Pages for this request. The request travels in the #fragment, which is never sent to a server. */
export function castPageUrl(req: CastRequest): string {
  return `${__ACAST_SITE_URL__}/cast.html#${encodeURIComponent(JSON.stringify(req))}`;
}

/** Open the cast page in a new tab. Must run inside a click handler so the popup is allowed. */
export function openCastPage(req: CastRequest): void {
  window.open(castPageUrl(req), '_blank', 'noopener');
}

function parseSubtitles(list: unknown): Subtitle[] | undefined {
  if (!Array.isArray(list)) return undefined;
  return list
    .filter((s) => typeof s?.url === 'string' && /^https?:\/\//i.test(s.url))
    .slice(0, 20)
    .map((s) => ({
      url: s.url,
      label: typeof s.label === 'string' ? s.label.slice(0, 100) : 'Subtitles',
      language: typeof s.language === 'string' ? s.language.slice(0, 35) : undefined,
      active: s.active === true || undefined,
    }));
}

/** Parse and validate a request from the cast page's fragment. */
export function parseCastRequest(hash: string): CastRequest | null {
  try {
    const r = JSON.parse(decodeURIComponent(hash.replace(/^#/, ''))) as Partial<CastRequest>;
    if (typeof r.url !== 'string' || !/^https?:\/\//i.test(r.url)) return null;
    if (r.kind !== 'hls' && r.kind !== 'dash' && r.kind !== 'progressive') return null;
    if (r.poster !== undefined && (typeof r.poster !== 'string' || !/^https?:\/\//i.test(r.poster))) delete r.poster;
    return {
      url: r.url,
      kind: r.kind,
      contentType: typeof r.contentType === 'string' ? r.contentType : 'video/mp4',
      hlsSegmentFormat: r.hlsSegmentFormat === 'ts' || r.hlsSegmentFormat === 'fmp4' || r.hlsSegmentFormat === 'aac' ? r.hlsSegmentFormat : undefined,
      currentTime: Number.isFinite(r.currentTime) ? Number(r.currentTime) : 0,
      isLive: r.isLive === true,
      title: typeof r.title === 'string' ? r.title.slice(0, 300) : 'Video',
      poster: r.poster,
      subtitles: parseSubtitles(r.subtitles),
      pageUrl: typeof r.pageUrl === 'string' ? r.pageUrl : undefined,
    };
  } catch {
    return null;
  }
}

export const ANDROID_PACKAGE = 'ua.pp.chds.acast';

/**
 * Chrome-on-Android intent URL that opens the ACast app with this request, or the ACast cast page
 * if the app is not installed.
 */
export function appIntentUrl(req: CastRequest): string {
  const json = encodeURIComponent(JSON.stringify(req));
  return (
    `intent://cast#Intent;scheme=acast;package=${ANDROID_PACKAGE};` +
    `S.req=${json};S.browser_fallback_url=${encodeURIComponent(castPageUrl(req))};end`
  );
}
