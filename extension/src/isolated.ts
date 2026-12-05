// Isolated-world content script: relays manifest URLs sniffed by the service worker into the page world.
import { MSG_TAG } from '../../core/ids';
import type { BridgeMessage } from '../../core/types';

chrome.runtime.onMessage.addListener((msg: { type?: string; url?: string; kind?: 'hls' | 'dash' }) => {
  if (msg?.type !== 'manifest' || !msg.url || !msg.kind) return;
  const out: BridgeMessage = { tag: MSG_TAG, type: 'manifest', url: msg.url, kind: msg.kind };
  window.postMessage(out, location.origin === 'null' ? '*' : location.origin);
});
