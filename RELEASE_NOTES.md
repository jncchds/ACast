# Release Notes

## v0.2.0 — 2026-12-12

- feat: Android: play on DLNA (UPnP) TVs on the same Wi-Fi, with pause, seek and stop. The TV has to support the stream itself: many play MP4 but not HLS/DASH or https links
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
