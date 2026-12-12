import { webRemote } from '../remote';
import { castMedia, loadCastSdk } from '../sender';
import type { CastHost } from './types';

/** Casts with Google's Cast Web Sender SDK injected into the page (desktop Chrome extension). */
export const webHost: CastHost = {
  remote: webRemote,
  prepare() {
    if (window === window.top) loadCastSdk().catch(() => {});
  },
  async cast(req, onPlayback) {
    return `Casting to ${await castMedia(req, onPlayback)}`;
  },
};
