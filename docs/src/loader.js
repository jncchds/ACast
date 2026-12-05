// Source of the bookmarklet itself (build.mjs minifies it into a javascript: URL).
// It loads acast.js from the ACast site. If the page's security policy blocks that script, it falls back to a
// tiny built-in scan for the stream URL and hands it to the ACast app (Android) or the ACast cast page.
(() => {
  const SITE = __ACAST_SITE_URL__;
  const d = document;
  if (window.__ua_pp_chds_acast) return;
  const fallback = () => {
    const fromVideo = [...d.querySelectorAll('video')].map((v) => v.currentSrc || v.src).find((u) => /^https?:/i.test(u));
    const manifests = performance
      .getEntriesByType('resource')
      .map((e) => e.name)
      .filter((n) => /\.(m3u8|mpd)(\?|#|$)/i.test(n));
    const url = fromVideo || manifests.find((n) => /\.mpd/i.test(n)) || manifests[0];
    if (!url) {
      alert('ACast: no video stream found on this page. Start the video and try again.');
      return;
    }
    const kind = /\.mpd(\?|#|$)/i.test(url) ? 'dash' : /\.m3u8?(\?|#|$)/i.test(url) ? 'hls' : 'progressive';
    const req = {
      url,
      kind,
      contentType: kind === 'hls' ? 'application/x-mpegurl' : kind === 'dash' ? 'application/dash+xml' : 'video/mp4',
      currentTime: 0,
      isLive: false,
      title: d.title || location.hostname,
      pageUrl: location.origin,
    };
    const json = encodeURIComponent(JSON.stringify(req));
    const page = `${SITE}/cast.html#${json}`;
    location.href = /Android/i.test(navigator.userAgent)
      ? `intent://cast#Intent;scheme=acast;package=ua.pp.chds.acast;S.req=${json};S.browser_fallback_url=${encodeURIComponent(page)};end`
      : page;
  };
  const s = d.createElement('script');
  s.src = `${SITE}/acast.js`;
  s.onerror = fallback;
  (d.head || d.documentElement).appendChild(s);
})();
