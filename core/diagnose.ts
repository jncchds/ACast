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
  head?: string;
  error?: string;
}

const PROBE_TIMEOUT = 8000;

const SANDBOX_SRC = `<!doctype html><script>
addEventListener('message', async (e) => {
  const { id, url, readBody } = e.data || {};
  const ac = new AbortController();
  let r;
  try {
    const res = await fetch(url, { credentials: 'omit', referrerPolicy: 'no-referrer', cache: 'no-store', signal: ac.signal });
    r = { id, status: res.status, head: readBody ? (await res.text()).slice(0, 256) : '' };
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
    const head = readBody ? (await res.text()).slice(0, 256) : '';
    ac.abort();
    return { status: res.status, head };
  } catch (e) {
    return { error: (e as Error)?.name || String(e) };
  } finally {
    clearTimeout(timer);
  }
}

function looksLike(kind: MediaKind, head: string | undefined): boolean {
  if (kind === 'progressive') return true;
  const h = (head ?? '').trimStart();
  return kind === 'hls' ? h.startsWith('#EXTM3U') : /<MPD[\s>]/i.test(h) || h.startsWith('<?xml');
}

const good = (kind: MediaKind, r: ProbeResult | null) =>
  !!r && r.status !== undefined && r.status >= 200 && r.status < 300 && looksLike(kind, r.head);

async function run(url: string, kind: MediaKind): Promise<Diagnosis> {
  const readBody = kind !== 'progressive';
  let tv = await sandboxProbe(url, readBody);
  const approximate = tv === null;
  // Without the sandbox, the best stand-in is the page itself without cookies/Referer (same origin, so CORS is not tested).
  tv ??= await pageProbe(url, false, readBody);

  if (good(kind, tv)) {
    return { verdict: 'ok', detail: 'The TV should be able to load this stream directly.', approximate };
  }

  if (tv.error) {
    // Cross-site read failed: CORS or network.
    if (kind === 'progressive') {
      return {
        verdict: 'unverified',
        detail: 'The file is not readable cross-site, but the TV plays plain files without CORS, so it may still work.',
        approximate,
      };
    }
    const anon = await pageProbe(url, false, readBody);
    if (good(kind, anon)) {
      return { verdict: 'cors-locked', detail: 'The server only lets this site read the stream (CORS). The TV will be refused.', approximate };
    }
    const creds = await pageProbe(url, true, readBody);
    if (good(kind, creds)) {
      return { verdict: 'needs-auth', detail: 'The stream needs this site’s cookies or Referer and is CORS-locked. The TV will be refused.', approximate };
    }
    return { verdict: 'error', detail: `The stream could not be fetched (${creds.error ?? `HTTP ${creds.status}`}).`, approximate };
  }

  // Reachable cross-site but refused (401/403/…) or not a manifest (e.g. an HTML login page).
  const creds = await pageProbe(url, true, readBody);
  if (good(kind, creds)) {
    return {
      verdict: 'needs-auth',
      detail: `Without cookies/Referer the server answers HTTP ${tv.status}; with them it works. The TV will be refused.`,
      approximate,
    };
  }
  return { verdict: 'error', detail: `The server answers HTTP ${creds.status ?? tv.status} even for this page.`, approximate };
}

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
