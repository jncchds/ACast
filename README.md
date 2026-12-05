# ACast (`ua.pp.chds.acast`)

Adds a **Cast** button to the corner of web videos and plays them on **Chromecast / Google TV**, without a proxy.

Status: **milestone 1 (Tier 0)**. A desktop Chrome extension finds the stream URL and sends it to Google's Default Media Receiver.

## How it works

| Piece | File | Job |
|---|---|---|
| Network hooks | `core/hooks.ts` | Wraps `fetch`/XHR in the page and reads Resource Timing to catch HLS (`.m3u8`) and DASH (`.mpd`) manifests, because MediaSource players only expose a `blob:` URL |
| Store | `core/store.ts` | Remembers manifests per frame, drops variant playlists that a master already lists, and picks the URL for a given `<video>` |
| Overlay | `core/overlay.ts` | Cast buttons and toasts in a closed Shadow DOM, positioned over each video (works in fullscreen) |
| Sender | `core/sender.ts` | Injects the Cast Web Sender SDK, opens the device picker, detects the HLS segment format (TS/fMP4/AAC), and sends `LOAD` with the current time, title and poster |
| Extension | `extension/` | MV3: `page.js` runs in the page (MAIN world); `background.js` sniffs manifests with `webRequest` and relays them through `isolated.js` |

Videos in iframes hand the cast request to the top page, which asks for one confirming click (the device picker needs a user click in the top frame). When one frame has several MediaSource players, ACast can't tell which manifest feeds which player, so it asks once and remembers the answer.

## Build and run

```bash
npm install
npm run build        # or: npm run watch
```

Load `extension/` as an unpacked extension (`chrome://extensions` → Developer mode → Load unpacked).

Test page without installing the extension: `npm run serve`, then open http://localhost:8080/docs/test.html?dev. This loads the built page script directly.

Debugging: in DevTools on any page, `__ua_pp_chds_acast.candidates()` lists what each video would cast.

## Known limits of Tier 0
- The TV fetches the stream itself. Streams that need cookies, a Referer header or a site-specific `Origin` fail. HLS/DASH also needs CORS headers that allow the receiver. Planned fixes: Tier 1 (custom receiver on GitHub Pages) and Tier 2 (WebRTC relay from the sender, still with no proxy).
- Pages whose Content Security Policy blocks `www.gstatic.com` can't load the Cast SDK.
- DRM streams (Netflix and similar) are out of scope.
- Chrome Web Store policy on injecting a remote SDK into pages still needs checking before publishing.
