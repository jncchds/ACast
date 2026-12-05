/** Find <video> elements, including ones inside open shadow roots, and report new ones. */
export function watchVideos(onVideo: (v: HTMLVideoElement) => void): void {
  const seen = new WeakSet<HTMLVideoElement>();

  const scan = (root: Document | ShadowRoot | Element) => {
    for (const v of root.querySelectorAll('video')) {
      if (!seen.has(v)) {
        seen.add(v);
        onVideo(v);
      }
    }
    // Walk open shadow roots (web-component players).
    for (const el of root.querySelectorAll('*')) {
      if (el.shadowRoot) scan(el.shadowRoot);
    }
  };

  const start = () => {
    scan(document);
    new MutationObserver((records) => {
      for (const r of records) {
        for (const n of r.addedNodes) {
          if (n instanceof HTMLVideoElement) {
            if (!seen.has(n)) {
              seen.add(n);
              onVideo(n);
            }
          } else if (n instanceof Element && n.firstElementChild) {
            scan(n);
          }
        }
      }
    }).observe(document.documentElement, { childList: true, subtree: true });
    // Shadow roots attached later are not visible to the observer; rescan occasionally.
    setInterval(() => scan(document), 2000);
  };

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start, { once: true });
  else start();
}
