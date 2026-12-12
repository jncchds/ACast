import { dashPart, inspectHls } from './classify';
import { nativeFetch } from './hooks';
import type { MediaKind } from './types';

/**
 * Predicts whether the TV can fetch a stream on its own.
 *
 * The Chromecast fetches the URL itself: no cookies, no Referer, and (for HLS/DASH, which the receiver
 * loads with XHR) a cross-site Origin. We imitate that from a sandboxed iframe, whose origin is opaque
 * ("null"), then retry from the page with the site's cookies to tell *why* it failed.
 */
export type Verdict =
  /** The TV should be able to fetch it as-is (Tier 0). */
  | 'ok'
  /** Progressive file the probe could not read cross-site; the TV's <video> doesn't need CORS, so it may still work. */
  | 'unverified'
  /** Only the site's own origin may read it (CORS). Needs the Tier 2 relay. */
  | 'cors-locked'
  /** Needs the site's cookies or Referer. Needs the Tier 2 relay. */
  | 'needs-auth'
  /** Unreachable or broken even for the page. */
  | 'error';

export interface Diagnosis {
  verdict: Verdict;
  detail: string;
  /** true when the sandbox probe could not run (page CSP), so the cross-site check used the page's own origin. */
  approximate: boolean;
}

interface ProbeResult {
  status?: number;
  body?: string;
  error?: string;
}

const PROBE_TIMEOUT = 8000;
/** Enough of a manifest to find its first segment. */
const MAX_BODY = 1024 * 1024;

const SANDBOX_SRC = `<!doctype html><script>
addEventListener('message', async (e) => {
  const { id, url, readBody } = e.data || {};
  const ac = new AbortController();
  let r;
  try {
    const res = await fetch(url, { credentials: 'omit', referrerPolicy: 'no-referrer', cache: 'no-store', signal: ac.signal });
    r = { id, status: res.status, body: readBody ? (await res.text()).slice(0, ${MAX_BODY}) : '' };
    ac.abort();
  } catch (err) {
    r = { id, error: String(err && err.name || err) };
  }
  e.source.postMessage(r, '*');
});
parent.postMessage({ acastProbeReady: true }, '*');
<\/script>`;

let sandbox: Promise<HTMLIFrameElement | null> | null = null;
let seq = 0;

function getSandbox(): Promise<HTMLIFrameElement | null> {
  sandbox ??= new Promise((resolve) => {
    const f = document.createElement('iframe');
    f.setAttribute('sandbox', 'allow-scripts');
    f.setAttribute('aria-hidden', 'true');
    f.style.cssText = 'position:fixed;width:0;height:0;border:0;visibility:hidden';
    f.srcdoc = SANDBOX_SRC;
    const timer = setTimeout(() => {
      removeEventListener('message', onReady);
      f.remove();
      resolve(null); // blocked by CSP (inline script / frame-src)
    }, 3000);
    const onReady = (ev: MessageEvent) => {
      if (ev.source === f.contentWindow && ev.data?.acastProbeReady) {
        clearTimeout(timer);
        removeEventListener('message', onReady);
        resolve(f);
      }
    };
    addEventListener('message', onReady);
    (document.body || document.documentElement).appendChild(f);
  });
  return sandbox;
}

async function sandboxProbe(url: string, readBody: boolean): Promise<ProbeResult | null> {
  const f = await getSandbox();
  if (!f?.contentWindow) return null;
  const id = ++seq;
  return new Promise((resolve) => {
    const timer = setTimeout(() => {
      removeEventListener('message', onMsg);
      resolve({ error: 'timeout' });
    }, PROBE_TIMEOUT);
    const onMsg = (ev: MessageEvent) => {
      if (ev.source !== f.contentWindow || ev.data?.id !== id) return;
      clearTimeout(timer);
      removeEventListener('message', onMsg);
      resolve(ev.data as ProbeResult);
    };
    addEventListener('message', onMsg);
    f.contentWindow!.postMessage({ id, url, readBody }, '*');
  });
}

async function pageProbe(url: string, withCredentials: boolean, readBody: boolean): Promise<ProbeResult> {
  const ac = new AbortController();
  const timer = setTimeout(() => ac.abort(), PROBE_TIMEOUT);
  try {
    const res = await nativeFetch(url, {
      credentials: withCredentials ? 'include' : 'omit',
      referrerPolicy: withCredentials ? 'strict-origin-when-cross-origin' : 'no-referrer',
      cache: 'no-store',
      signal: ac.signal,
    });
    const body = readBody ? (await res.text()).slice(0, MAX_BODY) : '';
    ac.abort();
    return { status: res.status, body };
  } catch (e) {
    return { error: (e as Error)?.name || String(e) };
  } finally {
    clearTimeout(timer);
  }
}

/** What we fetch: a manifest, a file that belongs to one, or a plain video file. */
type Target = MediaKind | 'part';

function looksLike(target: Target, body: string | undefined): boolean {
  if (target === 'progressive' || target === 'part') return true;
  const b = (body ?? '').trimStart();
  return target === 'hls' ? b.startsWith('#EXTM3U') : /<MPD[\s>]/i.test(b.slice(0, 4096)) || b.startsWith('<?xml');
}

const good = (target: Target, r: ProbeResult | null) =>
  !!r && r.status !== undefined && r.status >= 200 && r.status < 300 && looksLike(target, r.body);

/** Can the TV fetch this one URL? `body` is the manifest text when it can. */
async function check(url: string, target: Target): Promise<Diagnosis & { body?: string }> {
  const readBody = target === 'hls' || target === 'dash';
  let tv = await sandboxProbe(url, readBody);
  const approximate = tv === null;
  // Without the sandbox, the best stand-in is the page itself without cookies/Referer (same origin, so CORS is not tested).
  tv ??= await pageProbe(url, false, readBody);

  if (good(target, tv)) {
    return { verdict: 'ok', detail: 'The TV should be able to load this stream directly.', approximate, body: tv.body };
  }

  if (tv.error) {
    // Cross-site read failed: CORS or network.
    if (target === 'progressive') {
      return {
        verdict: 'unverified',
        detail: 'The file is not readable cross-site, but the TV plays plain files without CORS, so it may still work.',
        approximate,
      };
    }
    const anon = await pageProbe(url, false, readBody);
    if (good(target, anon)) {
      return { verdict: 'cors-locked', detail: 'The server only lets this site read the stream (CORS). The TV will be refused.', approximate };
    }
    const creds = await pageProbe(url, true, readBody);
    if (good(target, creds)) {
      return { verdict: 'needs-auth', detail: 'The stream needs this site’s cookies or Referer and is CORS-locked. The TV will be refused.', approximate };
    }
    return { verdict: 'error', detail: `The stream could not be fetched (${creds.error ?? `HTTP ${creds.status}`}).`, approximate };
  }

  // Reachable cross-site but refused (401/403/…) or not a manifest (e.g. an HTML login page).
  const creds = await pageProbe(url, true, readBody);
  if (good(target, creds)) {
    return {
      verdict: 'needs-auth',
      detail: `Without cookies/Referer the server answers HTTP ${tv.status}; with them it works. The TV will be refused.`,
      approximate,
    };
  }
  return { verdict: 'error', detail: `The server answers HTTP ${creds.status ?? tv.status} even for this page.`, approximate };
}

async function run(url: string, kind: MediaKind): Promise<Diagnosis> {
  const { body, ...manifest } = await check(url, kind);
  if (manifest.verdict !== 'ok' || kind === 'progressive') return manifest;

  // The manifest is fine; its quality levels and segments may live elsewhere or be protected separately.
  let parts: string[] = [];
  if (kind === 'dash') {
    const part = dashPart(body ?? '', url);
    if (part) parts = [part];
  } else {
    let info = inspectHls(body ?? '', url);
    const variant = info?.isMaster ? info.variants[0] : undefined;
    if (variant) {
      const { body: text, ...v } = await check(variant, 'hls');
      if (v.verdict === 'cors-locked' || v.verdict === 'needs-auth') return inside(v, 'a playlist inside it is not');
      info = text ? inspectHls(text, variant) : null;
    }
    parts = info?.parts ?? [];
  }
  for (const d of await Promise.all(parts.map((p) => check(p, 'part')))) {
    if (d.verdict === 'cors-locked' || d.verdict === 'needs-auth') return inside(d, 'its video segments are not');
    // 'error': not even this page can fetch it (expired, single-use link, …), so it says nothing about the TV.
  }
  return manifest;
}

const inside = (d: Diagnosis, what: string): Diagnosis => ({ ...d, detail: `The main playlist is open, but ${what}. ${d.detail}` });

/** Can the TV read this subtitle file? It needs CORS, like a manifest. */
export async function subtitleReadable(url: string): Promise<boolean> {
  const r = (await sandboxProbe(url, true)) ?? (await pageProbe(url, false, true));
  return r.status !== undefined && r.status >= 200 && r.status < 300 && /^\uFEFF?WEBVTT/.test(r.body ?? '');
}

/** The TV will probably be refused. */
export const isBlocked = (d: Diagnosis) => d.verdict === 'cors-locked' || d.verdict === 'needs-auth' || d.verdict === 'error';

const cache = new Map<string, Promise<Diagnosis>>();

/** Diagnose once per URL. */
export function diagnose(url: string, kind: MediaKind): Promise<Diagnosis> {
  let p = cache.get(url);
  if (!p) {
    p = run(url, kind).catch((e) => ({ verdict: 'error' as const, detail: String(e), approximate: true }));
    cache.set(url, p);
  }
  return p;
}

export const VERDICT_LABEL: Record<Verdict, string> = {
  ok: 'TV can fetch it',
  unverified: 'probably OK (not verifiable)',
  'cors-locked': 'CORS-locked to this site',
  'needs-auth': 'needs cookies/Referer',
  error: 'unreachable',
};
