# Release Notes

## v0.2.0 — 2026-12-12

- feat: Android: videos a TV can't fetch itself (sign-in cookies, site-locked streams, https or HLS on DLNA TVs) now play through the phone, without re-encoding. The phone has to stay on the Wi-Fi until the video ends
- feat: Android: play on any screen with a browser (TV, computer, tablet): open https://jncchds.github.io/ACast/tv.html there and scan its QR code with the app, or type the number the app shows. Screens left open reconnect by themselves
- feat: Android: Menu → Always play through this phone, for when a TV refuses a stream that looked fine
- feat: Android: play on DLNA (UPnP) TVs on the same Wi-Fi, with pause, seek and stop
- fix: Android: plain http:// pages open
- feat: Android: Menu → Desktop site switches between a site's desktop and mobile versions, and remembers the choice
- fix: Android: tapping the casting notification returns to the page you were on instead of the start page

## v0.1.0 — 2026-12-12

- feat: Chrome extension that adds a Cast button to web videos and plays them on Chromecast / Google TV, without a proxy (HLS, DASH and plain video files)
- feat: the button's color predicts whether the TV can fetch the stream, checking the manifest, a quality level, its key and one segment
- feat: playback controls while the TV plays: pause, seek, subtitles, mute and stop
- feat: subtitles inside HLS/DASH streams and WebVTT files the page declares with `<track>`
- feat: reports whether the TV really started playing, and why not
- feat: cast page for sites that block Google's Cast library
- feat: Android app with its own browser and the same Cast buttons; share a page to it from Chrome
- feat: bookmarklet that needs no install
