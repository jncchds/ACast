import { isManifestKind } from './classify';
import { watchVideos } from './detect';
import { GLOBAL_FLAG, MSG_TAG } from './ids';
import { installNetworkHooks, watchResourceTiming } from './hooks';
import { createOverlay, type Overlay } from './overlay';
import { castMedia, loadCastSdk } from './sender';
import {
  addManifest,
  buildRequest,
  candidateFor,
  choose,
  hasChoice,
  manifestList,
  onStoreChange,
  usesMse,
} from './store';
import type { BridgeMessage, Candidate, CastRequest, MediaKind } from './types';

function shortLabel(url: string, kind: MediaKind): string {
  try {
    const u = new URL(url);
    const parts = u.pathname.split('/').filter(Boolean);
    return `${kind.toUpperCase()} · ${u.hostname.replace(/^www\./, '')}/…/${parts.slice(-2).join('/')}`;
  } catch {
    return url;
  }
}

/**
 * Page-world entry point. Runs in every frame (extension: MAIN world at document_start;
 * bookmarklet: top frame only, late). Casting always happens in the top frame, because
 * the Cast SDK and its device picker are not reliable inside cross-origin iframes.
 */
export function start(): void {
  const w = window as unknown as Record<string, unknown>;
  if (w[GLOBAL_FLAG]) return;

  const isTop = window === window.top;
  installNetworkHooks();
  watchResourceTiming();

  let overlay: Overlay | null = null;
  const videos = new Set<HTMLVideoElement>();

  // Read-only debug handle: `__ua_pp_chds_acast.candidates()` in DevTools shows what each video would cast.
  w[GLOBAL_FLAG] = Object.freeze({
    candidates: () => [...videos].map((v) => ({ video: v, candidate: candidateFor(v) })),
  });

  const updateStates = () => {
    if (!overlay) return;
    for (const v of videos) {
      const c = candidateFor(v);
      overlay.setState(v, c ? 'ready' : 'unknown', c ? `Cast to TV: ${c.url}` : 'No stream URL found yet — start playback, then try again');
    }
  };

  const castHere = async (req: CastRequest, video?: HTMLVideoElement) => {
    const ov = ensureOverlay();
    if (video) ov.setState(video, 'busy');
    try {
      const device = await castMedia(req);
      if (video) {
        ov.setState(video, 'casting', `Casting to ${device}`);
        video.pause();
      }
      ov.toast(`Casting to ${device}`);
    } catch (e) {
      if (video) ov.setState(video, 'error', (e as Error).message);
      if ((e as Error).message !== 'Cancelled.') ov.toast((e as Error).message, undefined, 8000);
      else if (video) updateStates();
    }
  };

  const onCast = (video: HTMLVideoElement) => {
    const ov = ensureOverlay();
    const c = candidateFor(video);
    if (!c) {
      ov.toast('No stream URL found yet. Start the video, then press Cast again.');
      return;
    }

    // Several MediaSource players in one frame: we can't tell which manifest feeds which, so ask once.
    const options = manifestList();
    const mseCount = [...videos].filter((v) => v.isConnected && usesMse(v)).length;
    if (usesMse(video) && !hasChoice(video) && mseCount > 1 && options.length > 1) {
      ov.toast(
        'This page has several streams. Which one is this player?',
        options.slice(0, 6).map((o) => ({
          label: shortLabel(o.url, o.kind),
          title: o.url,
          onClick: () => {
            choose(video, o);
            updateStates();
            send(video, o);
          },
        })),
        30000,
      );
      return;
    }
    send(video, c);
  };

  const send = (video: HTMLVideoElement, c: Candidate) => {
    const req = buildRequest(video, c);
    if (isTop) {
      void castHere(req, video);
    } else {
      // Hand over to the top frame; it shows a confirm toast so the click there opens the picker.
      const msg: BridgeMessage = { tag: MSG_TAG, type: 'cast-request', req };
      window.top?.postMessage(msg, '*');
      video.pause();
    }
  };

  function ensureOverlay(): Overlay {
    overlay ??= createOverlay(onCast, () => {
      if (isTop) loadCastSdk().catch(() => {});
    });
    return overlay;
  }

  watchVideos((v) => {
    videos.add(v);
    ensureOverlay().attach(v);
    updateStates();
    v.addEventListener('loadedmetadata', updateStates);
  });
  onStoreChange(updateStates);

  addEventListener('message', (ev: MessageEvent) => {
    const m = ev.data as BridgeMessage | undefined;
    if (!m || m.tag !== MSG_TAG) return;
    if (m.type === 'manifest' && ev.source === window && isManifestKind(m.kind)) {
      // From our extension's isolated-world script (webRequest sniffing).
      addManifest(m.url, m.kind, 'webRequest');
    } else if (m.type === 'cast-request' && isTop && m.req && typeof m.req.url === 'string') {
      const ov = ensureOverlay();
      loadCastSdk().catch(() => {});
      ov.toast(`Cast “${m.req.title}” from an embedded player?`, { label: 'Cast', onClick: () => void castHere(m.req) }, 20000);
    }
  });
}
