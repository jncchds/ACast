import { inspectHls } from './classify';
import { nativeFetch } from './hooks';
import type { CastRequest, HlsSegmentFormat } from './types';

const SDK_URL = 'https://www.gstatic.com/cv/js/sender/v1/cast_sender.js?loadCastFramework=1';

type CastWindow = Window & {
  __onGCastApiAvailable?: (available: boolean, reason?: string) => void;
  cast?: typeof cast;
  chrome?: typeof chrome;
};

/** The page did not let us load the Cast SDK (usually its Content Security Policy). */
export class SdkBlockedError extends Error {}

let sdkPromise: Promise<void> | null = null;
let configured = false;

function sdkReady(w: CastWindow): boolean {
  return !!(w.cast?.framework && w.chrome?.cast?.media);
}

/** Inject Google's Cast Web Sender SDK into the page (idempotent). */
export function loadCastSdk(): Promise<void> {
  if (sdkPromise) return sdkPromise;
  const w = window as CastWindow;
  sdkPromise = new Promise<void>((resolve, reject) => {
    if (sdkReady(w)) return resolve();
    const prev = w.__onGCastApiAvailable;
    w.__onGCastApiAvailable = (available, reason) => {
      try {
        prev?.(available, reason);
      } catch {
        /* page's own handler */
      }
      if (available) resolve();
      else reject(new Error(`Cast is not available in this browser${reason ? ` (${reason})` : ''}.`));
    };
    const s = document.createElement('script');
    s.src = SDK_URL;
    s.async = true;
    s.onerror = () => reject(new SdkBlockedError('This site blocks the Cast library.'));
    (document.head || document.documentElement).appendChild(s);
    setTimeout(() => reject(new SdkBlockedError('Timed out loading the Cast library.')), 15000);
  });
  sdkPromise.catch(() => {
    sdkPromise = null;
  });
  return sdkPromise;
}

function context(): cast.framework.CastContext {
  const ctx = cast.framework.CastContext.getInstance();
  if (!configured) {
    ctx.setOptions({
      receiverApplicationId: chrome.cast.media.DEFAULT_MEDIA_RECEIVER_APP_ID,
      autoJoinPolicy: chrome.cast.AutoJoinPolicy.ORIGIN_SCOPED,
    });
    configured = true;
  }
  return ctx;
}

export function hasSession(): boolean {
  try {
    return sdkReady(window as CastWindow) && !!context().getCurrentSession();
  } catch {
    return false;
  }
}

async function fetchText(url: string): Promise<string | null> {
  try {
    const r = await nativeFetch(url, { credentials: 'include' });
    return r.ok ? await r.text() : null;
  } catch {
    return null;
  }
}

/** For HLS the receiver must be told whether segments are MPEG-TS or fMP4. Best effort. */
export async function probeHlsFormat(url: string): Promise<HlsSegmentFormat | undefined> {
  const text = await fetchText(url);
  if (!text) return undefined;
  const info = inspectHls(text, url);
  if (!info) return undefined;
  if (!info.isMaster) return info.segmentFormat;
  const first = info.variants[0];
  if (!first) return undefined;
  const vText = await fetchText(first);
  return vText ? inspectHls(vText, first)?.segmentFormat : undefined;
}

/**
 * Start a session if needed and load the media on the receiver.
 * Must be called from a user gesture when no session exists yet.
 */
export async function castMedia(req: CastRequest): Promise<string> {
  await loadCastSdk();
  const ctx = context();
  if (!ctx.getCurrentSession()) {
    try {
      const err = await ctx.requestSession();
      if (err) throw err;
    } catch (e) {
      if (e === chrome.cast.ErrorCode.CANCEL || (e as { code?: string })?.code === 'cancel') {
        throw new Error('Cancelled.');
      }
      if (ctx.getCastState() === cast.framework.CastState.NO_DEVICES_AVAILABLE) {
        throw new Error('No Chromecast or Google TV found on this network.');
      }
      throw new Error(`Could not connect to a Cast device: ${describe(e)}`);
    }
  }
  const session = ctx.getCurrentSession();
  if (!session) throw new Error('No Cast session.');

  // Probe only after the session exists, so the click's user activation is spent on requestSession().
  const segFormat = req.kind === 'hls' ? req.hlsSegmentFormat ?? (await probeHlsFormat(req.url)) : undefined;

  const info = new chrome.cast.media.MediaInfo(req.url, req.contentType);
  info.streamType = req.isLive ? chrome.cast.media.StreamType.LIVE : chrome.cast.media.StreamType.BUFFERED;
  const media = info as chrome.cast.media.MediaInfo & Record<string, unknown>;
  const cm = chrome.cast.media as unknown as Record<string, Record<string, string> | undefined>;
  if (segFormat === 'fmp4') {
    media.hlsSegmentFormat = cm.HlsSegmentFormat?.FMP4 ?? 'fmp4';
    media.hlsVideoSegmentFormat = cm.HlsVideoSegmentFormat?.FMP4 ?? 'fmp4';
  } else if (segFormat === 'aac') {
    media.hlsSegmentFormat = cm.HlsSegmentFormat?.AAC ?? 'aac';
  } else if (segFormat === 'ts') {
    media.hlsSegmentFormat = cm.HlsSegmentFormat?.TS ?? 'ts';
    media.hlsVideoSegmentFormat = cm.HlsVideoSegmentFormat?.MPEG2_TS ?? 'mpeg2_ts';
  }

  const meta = new chrome.cast.media.GenericMediaMetadata();
  meta.title = req.title;
  if (req.poster) meta.images = [new chrome.cast.Image(req.poster)];
  info.metadata = meta;

  const load = new chrome.cast.media.LoadRequest(info);
  load.autoplay = true;
  if (!req.isLive && req.currentTime > 1) load.currentTime = req.currentTime;

  try {
    const err = await session.loadMedia(load);
    if (err) throw err;
  } catch (e) {
    throw new Error(`The TV could not load this stream: ${describe(e)}`);
  }
  return session.getCastDevice().friendlyName;
}

function describe(e: unknown): string {
  if (typeof e === 'string') return e;
  if (e && typeof e === 'object') {
    const o = e as { code?: string; description?: string; message?: string };
    return [o.code, o.description ?? o.message].filter(Boolean).join(': ') || JSON.stringify(e);
  }
  return String(e);
}
