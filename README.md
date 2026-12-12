# ACast (`ua.pp.chds.acast`)

Adds a **Cast** button to the corner of web videos and plays them on **Chromecast / Google TV**. The Android app also plays on DLNA TVs and on any screen with a browser.

Status: **proof of concept**. It finds the stream URL, checks whether the TV can fetch it, and sends it to Google's Default Media Receiver. When the TV can't fetch it, the Android app passes the stream on over the Wi-Fi, without re-encoding; the extension and bookmarklet can't. It comes in three forms:

| | Where | How it casts |
|---|---|---|
| **Android app** | Android phones | Its own browser (Share a page → ACast, or type an address) with the same Cast buttons; Google's native Cast SDK, so no site can block it |
| **Bookmarklet** | Chrome on Android (and desktop) | No install; on Android it hands the stream to the app, or to the ACast cast page if the app isn't installed |
| **Chrome extension** | Desktop Chrome | Cast buttons on every page; the web Cast SDK, with the cast page as a fallback |

## Install

**Android app:** download `ua.pp.chds.acast-<version>.apk` from the repository's **Releases** and install it. Then either share a page to **ACast** from Chrome (Share → Cast with ACast) or type an address in the app. If a DLNA (UPnP) TV is on the same Wi-Fi, the app asks where to play; **Menu → Where to play** picks one in advance. **Menu → Desktop site** switches between a site's desktop and mobile versions. Shared links that are themselves streams (`.m3u8`, `.mpd`, `.mp4`) go straight to a Cast panel.

**Another screen (TV browser, computer, tablet):** open https://jncchds.github.io/ACast/tv.html on it, then in the Android app choose **Menu → Play on another screen** and scan the QR code, or type the app's number on the page. Both devices must be on the same Wi-Fi. A screen left open reconnects when the app opens.

**Bookmarklet:** open https://jncchds.github.io/ACast/bookmarklet.html and follow the steps.

**Chrome extension:**
1. Download `ua.pp.chds.acast-extension-<version>.zip` from the repository's **Releases** and unzip it.
2. Open `chrome://extensions`, turn on **Developer mode**, click **Load unpacked**, and pick the unzipped folder.
3. Use a Chromecast or Google TV on the same Wi-Fi as the laptop.

## Testing in the wild

- Each video gets a cast button in its top-right corner. Its color is ACast's prediction of whether the TV can fetch the stream on its own:
  - **white:** should work
  - **yellow:** CORS-locked to the site, or needs the site's cookies/Referer, so the TV will be refused (stays white in the Android app, which then plays through the phone)
  - **grey:** no stream found yet; start playback first

  Hover the button for details.
- If a site blocks Google's Cast library (Content Security Policy), ACast offers to open the **ACast cast page** on GitHub Pages and cast from there. The request travels in the URL `#fragment`, which is never sent to a server.
- While the TV plays, a panel at the bottom of the page has pause, seek, subtitles, mute and stop. If you hide it, the cast button brings it back.
- Log each site in [COMPAT.md](COMPAT.md). After casting, run `await __ua_pp_chds_acast.report()` in DevTools on that page, or copy the `[ACast] compat row` line from the console.
- `await __ua_pp_chds_acast.candidates()` shows what every video on the page would cast and why.

## How it works

| Piece | File | Job |
|---|---|---|
| Network hooks | `core/hooks.ts` | Wraps `fetch`/XHR in the page and reads Resource Timing to catch HLS (`.m3u8`) and DASH (`.mpd`) manifests, because MediaSource players only expose a `blob:` URL |
| Store | `core/store.ts` | Remembers manifests per frame, drops variant playlists that a master already lists, and picks the URL for a given `<video>`. If one frame has several MediaSource players, the user picks once |
| Check | `core/diagnose.ts` | Fetches the stream the way the TV will (opaque origin, no cookies, no Referer) from a sandboxed iframe, including the first quality level, its key and one segment, then retries with the site's cookies to explain a failure |
| Overlay | `core/overlay.ts` | Cast buttons and toasts in a closed Shadow DOM, positioned over each video (works in fullscreen) |
| Sender | `core/sender.ts` | Injects the Cast Web Sender SDK, opens the device picker, detects the HLS segment format, and sends `LOAD` with the current time, title and poster |
| Controls | `core/remote.ts`, `core/controls.ts` | Follows and drives the TV through the Cast session; the panel is shared by the overlay and the cast page. The Android app uses its own media notification instead |
| Fallback | `core/fallback.ts`, `docs/src/cast-page.ts` | The cast page on GitHub Pages, for sites that block the SDK |
| Hosts | `core/hosts/` | Where a cast goes: `web` (Cast Web SDK), `android` (the app, via a `WebMessageListener` bridge), `bookmarklet` (app intent on Android, web SDK elsewhere) |
| Extension | `extension/` | MV3: `page.js` runs in the page (MAIN world); `background.js` sniffs manifests with `webRequest` and relays them through `isolated.js` |
| Android app | `android/` | Kotlin. WebView with the core injected into every frame at document start, `shouldInterceptRequest` sniffing, native Cast SDK with media notification, Share target and `acast://cast` hand-off. Pages can only cast within 5 s of the user touching them |
| DLNA | `android/…/Dlna*.kt` | `DlnaProtocol.kt` finds TVs (SSDP) and sends AVTransport commands, `Dlna.kt` follows playback; `PlayerBar.kt` is the control bar, shared with other screens |
| Relay | `android/…/Relay.kt`, `Manifests.kt`, `HttpServer.kt` | The phone's web server on port 8765. Fetches a stream with the browser's headers and cookies and rewrites HLS/DASH manifests so every part comes through the phone. Only addresses signed for the current video are fetched. For DLNA TVs, HLS is sent as one continuous file |
| Relay, app side | `android/…/PhoneRelay.kt`, `RelayService.kt` | Remembers request headers, decides when the relay is needed, keeps the phone awake while something plays |
| Receiver page | `android/js/receiver.*`, `android/…/WebScreens.kt` | Served by the phone to other screens; plays with hls.js or dash.js. Commands go over an event stream, state comes back by POST |
| Pairing | `docs/tv.html`, `docs/src/tv-page.ts`, `android/…/Pairing.kt` | Leads a screen from GitHub Pages to the phone without a server, see below |
| Bookmarklet | `docs/src/loader.js`, `docs/src/bookmarklet.ts` | Loads `acast.js` from the site; if the page blocks it, a built-in scan finds the stream and hands it over directly |

**Pairing without a server.** The TV page is a static https page: it can't search the Wi-Fi, and nothing can connect to it, except over WebRTC. Its QR code holds the port and credentials of a waiting WebRTC connection. The phone sends that port one signed connectivity check (a STUN packet) whose *priority* field is the phone's IPv4 address and whose source port is its web server's port. Browsers hide the address of an unknown peer but show both of those in `getStats()`, so the page knows where to go and opens `http://<phone>:8765/`. The page's own address is hidden from the phone too, so the packet goes to every address on the network. The typed number is the same address in digits.

Videos in iframes hand the cast request to the top page, which asks for one confirming click (the device picker needs a user click in the top frame).

## Develop

```bash
npm install
npm run build        # build/extension, build/site (GitHub Pages), build/android-assets (app's page script and receiver page)
npm run serve        # local test server on http://localhost:8080
```

- `http://localhost:8080/docs/test.html`: MP4, HLS (TS and fMP4), DASH and iframe cases. Without the extension the page loads the built page script itself.
- `http://localhost:8080/docs/fixtures.html`: the same stream served CORS-open, site-locked and cookie-protected, to check the prediction.
- Add `?csp` to either URL to imitate a site that blocks the Cast library, which triggers the fallback.

Android app (after `npm run build`; needs JDK 21 and the Android SDK):

```bash
cd android
./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

Test the hand-off without a page: `adb shell am start -a android.intent.action.VIEW -d "acast://cast" --es req '{"url":"https://test-streams.mux.dev/x36xhzz/x36xhzz.m3u8","kind":"hls","title":"Test"}'`.

Build settings (environment variables): `ACAST_VERSION` (default: the `VERSION` file) and `ACAST_SITE_URL` (default: the GitHub Pages URL inside Actions, `http://localhost:8080/build/site` locally).

## CI and releases

| Workflow | Trigger | Result |
|---|---|---|
| `ci.yml` | push to `main`, pull requests | typecheck, build; the extension and a debug APK uploaded as workflow artifacts |
| `release.yml` | push to a `release/X.Y.Z` branch (must match `VERSION`; pushing again replaces the assets and notes) | GitHub Release `vX.Y.Z` with `ua.pp.chds.acast-X.Y.Z.apk` and `ua.pp.chds.acast-extension-X.Y.Z.zip` |
| `pages.yml` | push to `main` | `build/site` deployed to https://jncchds.github.io/ACast/ |

To release, check that `VERSION` and the top section of `RELEASE_NOTES.md` are right on `main`, then run `git push origin main:release/X.Y.Z`. That section becomes the release's notes.

Android signing uses the same secrets as your other apps: `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD` (also the key password) and `ANDROID_KEY_ALIAS`. Without them the release APK is signed with a debug key and named `-debug-signed`.

One-time setup: **Settings → Pages → Source: GitHub Actions** (already done for jncchds/ACast). For a custom domain, set the repository variable `ACAST_SITE_URL`.

## Known limits
- Extension and bookmarklet: streams the check marks yellow won't play, because a browser can't serve files to the TV. Sending them from desktop Chrome to the receiver page would need a server to introduce the two browsers.
- Relay: sites that sign every request in their own script, or that build the playlist in the page (`blob:`), don't work. Neither does DRM. Traffic between phone and TV is plain http on the local network.
- Other screens: pairing by QR code needs a browser with WebRTC, a network that lets devices talk to each other (guest Wi-Fi often doesn't), and a screen whose firewall lets the packet in; typing the number avoids the WebRTC part. `<track>` subtitles are not shown yet.
- The check samples one quality level and one segment. It can't verify plain MP4 files that block cross-site reads ("probably OK"), and Chrome's local-network protection makes it unreliable for streams on `localhost` or the LAN.
- Subtitles: the panel lists those inside the HLS/DASH manifest and WebVTT files from `<track>` elements. Subtitles a player loads with its own script are not picked up, the files need CORS, and an MP4 without CORS is sent without subtitles because it would stop playing. The Android app does not send `<track>` subtitles yet.
- DLNA TVs (Android app only): HLS is joined into one MPEG-TS or MP4 file when sound and picture come together; otherwise, and for DASH, the TV has to support the format itself. The color of the cast button is about Chromecast, not DLNA. There are no subtitles and no notification for DLNA yet.
- DRM streams (Netflix and similar) are out of scope.
- Chrome Web Store policy on injecting a remote SDK into pages still needs checking before publishing there. Releases are for loading unpacked.
