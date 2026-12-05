# ACast (`ua.pp.chds.acast`)

Adds a **Cast** button to the corner of web videos and plays them on **Chromecast / Google TV**, without a proxy.

Status: **proof of concept (Tier 0)**. A desktop Chrome extension finds the stream URL, checks whether the TV can fetch it, and sends it to Google's Default Media Receiver.

## Install (from a release)

1. Download `ua.pp.chds.acast-extension-<version>.zip` from the repository's **Releases** and unzip it.
2. Open `chrome://extensions`, turn on **Developer mode**, click **Load unpacked**, and pick the unzipped folder.
3. Use a Chromecast or Google TV on the same Wi-Fi as the laptop.

## Testing in the wild

- Each video gets a cast button in its top-right corner. Its color is ACast's prediction of whether the TV can fetch the stream on its own:
  - **white:** should work
  - **yellow:** CORS-locked to the site, or needs the site's cookies/Referer, so the TV will be refused
  - **grey:** no stream found yet; start playback first

  Hover the button for details.
- If a site blocks Google's Cast library (Content Security Policy), ACast offers to open the **ACast cast page** on GitHub Pages and cast from there. The request travels in the URL `#fragment`, which is never sent to a server.
- Log each site in [COMPAT.md](COMPAT.md). After casting, run `await __ua_pp_chds_acast.report()` in DevTools on that page, or copy the `[ACast] compat row` line from the console.
- `await __ua_pp_chds_acast.candidates()` shows what every video on the page would cast and why.

## How it works

| Piece | File | Job |
|---|---|---|
| Network hooks | `core/hooks.ts` | Wraps `fetch`/XHR in the page and reads Resource Timing to catch HLS (`.m3u8`) and DASH (`.mpd`) manifests, because MediaSource players only expose a `blob:` URL |
| Store | `core/store.ts` | Remembers manifests per frame, drops variant playlists that a master already lists, and picks the URL for a given `<video>`. If one frame has several MediaSource players, the user picks once |
| Check | `core/diagnose.ts` | Fetches the stream the way the TV will (opaque origin, no cookies, no Referer) from a sandboxed iframe, then retries with the site's cookies to explain a failure |
| Overlay | `core/overlay.ts` | Cast buttons and toasts in a closed Shadow DOM, positioned over each video (works in fullscreen) |
| Sender | `core/sender.ts` | Injects the Cast Web Sender SDK, opens the device picker, detects the HLS segment format, and sends `LOAD` with the current time, title and poster |
| Fallback | `core/fallback.ts`, `docs/src/cast-page.ts` | The cast page on GitHub Pages, for sites that block the SDK |
| Extension | `extension/` | MV3: `page.js` runs in the page (MAIN world); `background.js` sniffs manifests with `webRequest` and relays them through `isolated.js` |

Videos in iframes hand the cast request to the top page, which asks for one confirming click (the device picker needs a user click in the top frame).

## Develop

```bash
npm install
npm run build        # build/extension (unpacked extension) and build/site (GitHub Pages)
npm run serve        # local test server on http://localhost:8080
```

- `http://localhost:8080/docs/test.html?dev`: MP4, HLS (TS and fMP4), DASH and iframe cases, without installing the extension. `?dev` loads the built page script directly; drop it when the extension is installed.
- `http://localhost:8080/docs/fixtures.html?dev`: the same stream served CORS-open, site-locked and cookie-protected, to check the prediction.
- Add `&csp` to either URL to imitate a site that blocks the Cast library, which triggers the fallback.

Build settings (environment variables): `ACAST_VERSION` (default: `package.json`) and `ACAST_SITE_URL` (default: the GitHub Pages URL inside Actions, `http://localhost:8080/build/site` locally).

## CI and releases

| Workflow | Trigger | Result |
|---|---|---|
| `ci.yml` | push to `main`, pull requests | typecheck, build, extension uploaded as a workflow artifact |
| `release.yml` | push to a `release/X.Y.Z` branch (version taken from the branch name; pushing again replaces the assets) | GitHub Release `vX.Y.Z` with `ua.pp.chds.acast-extension-X.Y.Z.zip` |
| `pages.yml` | push to `main` | `build/site` deployed to https://jncchds.github.io/ACast/ |

One-time setup: **Settings → Pages → Source: GitHub Actions**. For a custom domain, set the repository variable `ACAST_SITE_URL`.

## Known limits of Tier 0
- Streams the check marks yellow won't play: the TV can't send the site's cookies or Referer, and the server must allow cross-site reads (CORS). The plan is Tier 2, a WebRTC relay from the sender device, still with no proxy.
- The check tests the manifest only, not the segments (usually the same CDN). It can't verify plain MP4 files that block cross-site reads ("probably OK"), and Chrome's local-network protection makes it unreliable for streams on `localhost` or the LAN.
- DRM streams (Netflix and similar) are out of scope.
- Chrome Web Store policy on injecting a remote SDK into pages still needs checking before publishing there. Releases are for loading unpacked.
