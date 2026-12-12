import { diagnose, isBlocked } from '../diagnose';
import { addManifest } from '../store';
import { probeHlsFormat } from '../sender';
import type { CastRequest } from '../types';
import type { CastHost } from './types';

/**
 * Inside the ACast Android app's WebView. The app registers a WebMessageListener named `ACastNative`
 * in every frame; casting happens natively (Google Cast SDK), so no site can block it.
 *
 * Messages page → app:  {type:'hello'} | {type:'cast', id, req}
 * Messages app → page:  {type:'result', id, ok, message} | {type:'manifest', url, kind}
 */
interface NativePort {
  postMessage(message: string): void;
  onmessage: ((ev: MessageEvent) => void) | null;
}

const port = (window as unknown as { ACastNative?: NativePort }).ACastNative;
const pending = new Map<number, { resolve: (s: string) => void; reject: (e: Error) => void }>();
let seq = 0;

if (port) {
  port.onmessage = (ev: MessageEvent) => {
    let m: { type?: string; id?: number; ok?: boolean; message?: string; url?: string; kind?: string };
    try {
      m = JSON.parse(String(ev.data));
    } catch {
      return;
    }
    if (m.type === 'result' && typeof m.id === 'number') {
      const p = pending.get(m.id);
      if (!p) return;
      pending.delete(m.id);
      if (m.ok) p.resolve(m.message ?? 'Casting');
      else p.reject(new Error(m.message ?? 'Cast failed.'));
    } else if (m.type === 'manifest' && typeof m.url === 'string' && (m.kind === 'hls' || m.kind === 'dash')) {
      addManifest(m.url, m.kind, 'webRequest');
    }
  };
  port.postMessage(JSON.stringify({ type: 'hello' }));
}

export const androidHost: CastHost = {
  castsInAnyFrame: true,
  relays: true,
  async cast(req: CastRequest) {
    if (!port) throw new Error('ACast app bridge is missing.');
    // The native side has no page context, so resolve the HLS segment format here (best effort).
    if (req.kind === 'hls' && !req.hlsSegmentFormat) req = { ...req, hlsSegmentFormat: await probeHlsFormat(req.url) };
    // Usually known already from coloring the button. If not, let the app find out.
    const diagnosis = await Promise.race([diagnose(req.url, req.kind), new Promise<null>((r) => setTimeout(r, 3000, null))]);
    if (diagnosis) req = { ...req, relay: isBlocked(diagnosis) };
    const id = ++seq;
    return new Promise<string>((resolve, reject) => {
      pending.set(id, { resolve, reject });
      port.postMessage(JSON.stringify({ type: 'cast', id, req }));
      // The device picker can be dismissed without any callback; don't leave the button spinning forever.
      setTimeout(() => {
        if (pending.delete(id)) reject(new Error('Cancelled.'));
      }, 120000);
    });
  },
};
