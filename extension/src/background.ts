// Service worker: sees every request (including ones from workers the page hooks can't see)
// and forwards HLS/DASH manifest URLs to the frame that made them.
import { classifyContentType, classifyUrl, isManifestKind } from '../../core/classify';

chrome.webRequest.onHeadersReceived.addListener(
  (d) => {
    if (d.tabId < 0 || d.statusCode < 200 || d.statusCode >= 300) return;
    const ct = d.responseHeaders?.find((h) => h.name.toLowerCase() === 'content-type')?.value;
    const kind = classifyUrl(d.url) ?? classifyContentType(ct);
    if (!isManifestKind(kind)) return;
    chrome.tabs
      .sendMessage(d.tabId, { type: 'manifest', url: d.url, kind }, { frameId: d.frameId })
      .catch(() => {});
    return undefined;
  },
  { urls: ['http://*/*', 'https://*/*'], types: ['xmlhttprequest', 'media', 'other'] },
  ['responseHeaders'],
);
