import { appIntentUrl } from '../fallback';
import type { CastHost } from './types';
import { webHost } from './web';

const isAndroid = /Android/i.test(navigator.userAgent);

/**
 * Bookmarklet: on Android, hand the stream to the ACast app (native Cast SDK). If the app is not
 * installed, Chrome follows the intent's fallback URL to the ACast cast page instead.
 * Elsewhere, cast with the web SDK like the extension does.
 */
export const bookmarkletHost: CastHost = {
  prepare() {
    if (!isAndroid) webHost.prepare?.();
  },
  async cast(req) {
    if (!isAndroid) return webHost.cast(req);
    location.href = appIntentUrl(req);
    return 'Opening ACast…';
  },
};
