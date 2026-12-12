import { isManifestKind } from './classify';
import { createControls, type Controls } from './controls';
import { watchVideos } from './detect';
import { diagnose, isBlocked, VERDICT_LABEL } from './diagnose';
import { openCastPage } from './fallback';
import { GLOBAL_FLAG, MSG_TAG } from './ids';
import { installNetworkHooks, watchResourceTiming } from './hooks';
import { createOverlay, type Overlay } from './overlay';
import type { TvState } from './remote';
import { recordOutcome, report } from './report';
import type { CastHost } from './hosts/types';
import { webHost } from './hosts/web';
import { SdkBlockedError } from './sender';
import {
  addManifest,
  buildRequest,
  candidateFor,
  choose,
  hasChoice,
  onStoreChange,
  optionsFor,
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
export function start(host: CastHost = webHost): void {
  const w = window as unknown as Record<string, unknown>;
  if (w[GLOBAL_FLAG]) return;

  const isTop = window === window.top;
  installNetworkHooks();
  watchResourceTiming();

  let overlay: Overlay | null = null;
  const videos = new Set<HTMLVideoElement>();

  // Read-only debug handle for DevTools:
  //   __ua_pp_chds_acast.candidates()  what each video would cast, with the TV-reachability diagnosis
  //   await __ua_pp_chds_acast.report() markdown rows for COMPAT.md
  w[GLOBAL_FLAG] = Object.freeze({
    version: __ACAST_VERSION__,
    candidates: () =>
      Promise.all(
        [...videos].map(async (v) => {
          const candidate = candidateFor(v);
          return { video: v, candidate, diagnosis: candidate ? await diagnose(candidate.url, candidate.kind) : null };
        }),
      ),
    report,
  });

  // Controls for what the TV is playing. The Cast session lives in the top frame, so only that one shows them.
  let controls: Controls | null = null;
  let tvUrl: string | null = null;
  let controlsHidden = false;
  /** Streams the TV accepted but failed to play, with the reason; kept on the button until the next try. */
  const failed = new Map<string, string>();

  const showTv = (s: TvState | null) => {
    const url = s?.url ?? null;
    const changed = url !== tvUrl;
    if (changed) {
      tvUrl = url;
      controlsHidden = false;
    }
    if (s && !controls) {
      controls = createControls(host.remote!, () => {
        controlsHidden = true;
        controls?.update(null);
      });
      ensureOverlay().dock(controls.element);
    }
    controls?.update(controlsHidden ? null : s);
    if (changed) updateStates(); // the rest changes every second while playing
  };

  /** Pressing Cast on the video the TV is already playing brings back its controls instead of starting over. */
  const reopenControls = (url: string): boolean => {
    if (!tvUrl || url !== tvUrl) return false;
    controlsHidden = false;
    showTv(host.remote?.state() ?? null);
    return true;
  };

  const updateStates = () => {
    if (!overlay) return;
    for (const v of videos) {
      const c = candidateFor(v);
      if (!c) {
        overlay.setState(v, 'unknown', 'No stream URL found yet — start playback, then try again');
        continue;
      }
      if (c.url === tvUrl) {
        overlay.setState(v, 'casting', 'Playing on the TV. Click for the controls');
        continue;
      }
      const failure = failed.get(c.url);
      if (failure) {
        overlay.setState(v, 'error', failure);
        continue;
      }
      overlay.setState(v, 'ready', `Cast to TV: ${c.url}`);
      void diagnose(c.url, c.kind).then((d) => {
        if (candidateFor(v)?.url !== c.url || c.url === tvUrl || failed.has(c.url)) return; // changed meanwhile
        if (host.relays && isBlocked(d)) {
          overlay?.setState(v, 'ready', `Cast to TV through this phone (${VERDICT_LABEL[d.verdict]})\n${c.url}`);
          return;
        }
        overlay?.setState(v, isBlocked(d) ? 'warn' : 'ready', `Cast to TV (${VERDICT_LABEL[d.verdict]}): ${d.detail}\n${c.url}`);
      });
    }
  };

  const castHere = async (req: CastRequest, video?: HTMLVideoElement) => {
    const ov = ensureOverlay();
    if (video) ov.setState(video, 'busy');
    failed.delete(req.url);
    let playback: { text: string; ok: boolean } | null = null;
    const showPlayback = () => {
      if (!playback) return;
      recordOutcome(req, playback.ok ? 'playing on TV' : `TV: ${playback.text}`);
      if (video) ov.setState(video, playback.ok ? 'casting' : 'error', playback.text);
      ov.toast(playback.text, undefined, playback.ok ? 5000 : 15000);
    };
    let loaded = false;
    try {
      const status = await host.cast(req, (text, ok) => {
        playback = { text, ok };
        if (!ok) failed.set(req.url, text);
        if (loaded) showPlayback(); // otherwise shown right after the "Casting to …" toast below
      });
      loaded = true;
      recordOutcome(req, 'loaded on TV, waiting for playback');
      if (video) {
        ov.setState(video, 'casting', status);
        video.pause();
      }
      ov.toast(status);
      showPlayback();
    } catch (e) {
      const err = e as Error;
      if (err.message === 'Cancelled.') {
        updateStates();
        return;
      }
      if (video) ov.setState(video, 'error', err.message);
      if (err instanceof SdkBlockedError) {
        recordOutcome(req, 'Cast SDK blocked by page');
        ov.toast(
          `${err.message} Cast from the ACast page instead?`,
          { label: 'Open ACast page', onClick: () => openCastPage(req) },
          20000,
        );
        return;
      }
      const d = await diagnose(req.url, req.kind);
      recordOutcome(req, `failed: ${err.message}`);
      ov.toast(isBlocked(d) && !host.relays ? `${err.message} ${d.detail}` : err.message, undefined, 10000);
    }
  };

  const send = (video: HTMLVideoElement, c: Candidate) => {
    const req = buildRequest(video, c);
    if (isTop || host.castsInAnyFrame) {
      void castHere(req, video);
    } else {
      // Hand over to the top frame; it shows a confirm toast so the click there opens the picker.
      const msg: BridgeMessage = { tag: MSG_TAG, type: 'cast-request', req };
      window.top?.postMessage(msg, '*');
      video.pause();
    }
  };

  const onCast = (video: HTMLVideoElement) => {
    const ov = ensureOverlay();
    const c = candidateFor(video);
    if (!c) {
      ov.toast('No stream URL found yet. Start the video, then press Cast again.');
      return;
    }

    if (reopenControls(c.url)) return;

    // Several MediaSource players in one frame and the stream lengths don't tell them apart: ask once.
    const options = optionsFor(video);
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

  function ensureOverlay(): Overlay {
    overlay ??= createOverlay(onCast, () => {
      host.prepare?.();
    });
    return overlay;
  }

  watchVideos((v) => {
    videos.add(v);
    ensureOverlay().attach(v);
    updateStates();
    v.addEventListener('loadedmetadata', updateStates);
    v.addEventListener('durationchange', updateStates);
  });
  onStoreChange(updateStates);
  if (isTop) host.remote?.onChange(showTv);

  addEventListener('message', (ev: MessageEvent) => {
    const m = ev.data as BridgeMessage | undefined;
    if (!m || m.tag !== MSG_TAG) return;
    if (m.type === 'manifest' && ev.source === window && isManifestKind(m.kind)) {
      // From our extension's isolated-world script (webRequest sniffing).
      addManifest(m.url, m.kind, 'webRequest');
    } else if (m.type === 'cast-request' && isTop && m.req && typeof m.req.url === 'string') {
      if (reopenControls(m.req.url)) return;
      const ov = ensureOverlay();
      host.prepare?.();
      ov.toast(`Cast “${m.req.title}” from an embedded player?`, { label: 'Cast', onClick: () => void castHere(m.req) }, 20000);
    }
  });
}
