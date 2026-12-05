import { classifyContentType, classifyUrl, isManifestKind } from './classify';
import { addManifest } from './store';
import type { CandidateSource } from './types';

const MAX_TEXT = 2 * 1024 * 1024;

/** The browser's fetch, captured before we wrap it, for our own requests (so they are not recorded as page traffic). */
export const nativeFetch: typeof fetch = window.fetch.bind(window);

function handle(
  reqUrl: string,
  finalUrl: string,
  contentType: string | null,
  source: CandidateSource,
  getText: () => Promise<string | null>,
): void {
  const kind = classifyUrl(finalUrl) ?? classifyUrl(reqUrl) ?? classifyContentType(contentType);
  if (!isManifestKind(kind)) return;
  if (kind === 'dash') {
    addManifest(finalUrl, kind, source);
    return;
  }
  getText()
    .then((t) => addManifest(finalUrl, kind, source, t ?? undefined))
    .catch(() => addManifest(finalUrl, kind, source));
}

function urlOf(input: RequestInfo | URL): string {
  if (typeof input === 'string') return new URL(input, location.href).href;
  if (input instanceof URL) return input.href;
  return input.url;
}

/** Wrap fetch and XHR so we see manifest requests made by in-page players. Must run before the player loads. */
export function installNetworkHooks(): void {
  const origFetch = window.fetch;
  if (origFetch) {
    window.fetch = function (this: unknown, input: RequestInfo | URL, init?: RequestInit) {
      const p = origFetch.call(this ?? window, input, init);
      try {
        const reqUrl = urlOf(input);
        p.then(
          (res) => {
            if (!res.ok) return;
            handle(reqUrl, res.url || reqUrl, res.headers.get('content-type'), 'fetch', () => res.clone().text());
          },
          () => {},
        );
      } catch {
        /* never break the page */
      }
      return p;
    } as typeof fetch;
  }

  const XHR = XMLHttpRequest.prototype;
  const origOpen = XHR.open;
  const origSend = XHR.send;
  const urls = new WeakMap<XMLHttpRequest, string>();

  XHR.open = function (this: XMLHttpRequest, method: string, url: string | URL, ...rest: unknown[]) {
    try {
      urls.set(this, new URL(String(url), location.href).href);
    } catch {
      /* ignore */
    }
    return (origOpen as (...a: unknown[]) => void).call(this, method, url, ...rest);
  } as typeof XHR.open;

  XHR.send = function (this: XMLHttpRequest, body?: Document | XMLHttpRequestBodyInit | null) {
    const reqUrl = urls.get(this);
    if (reqUrl) {
      this.addEventListener('load', () => {
        try {
          if (this.status < 200 || this.status >= 300) return;
          handle(reqUrl, this.responseURL || reqUrl, this.getResponseHeader('content-type'), 'xhr', async () => {
            const rt = this.responseType;
            if (rt === '' || rt === 'text') return this.responseText;
            if (rt === 'arraybuffer' && this.response && this.response.byteLength < MAX_TEXT) {
              return new TextDecoder().decode(this.response as ArrayBuffer);
            }
            return null;
          });
        } catch {
          /* ignore */
        }
      });
    }
    return origSend.call(this, body);
  };
}

/** Pick up manifests that were requested before we were injected (bookmarklet) or that the hooks missed. */
export function watchResourceTiming(): void {
  const consider = (name: string) => {
    const kind = classifyUrl(name);
    if (isManifestKind(kind)) addManifest(name, kind, 'resource');
  };
  try {
    for (const e of performance.getEntriesByType('resource')) consider(e.name);
    new PerformanceObserver((list) => {
      for (const e of list.getEntries()) consider(e.name);
    }).observe({ type: 'resource', buffered: false });
  } catch {
    /* ignore */
  }
}
