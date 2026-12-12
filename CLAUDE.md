# ACast

Cast button for web videos: Chrome extension, Android app and bookmarklet. `README.md` has the architecture, build and test steps.

## Versioning and release notes

`VERSION` at the repo root is the single source of truth (extension manifest, page scripts and Android app read it). `RELEASE_NOTES.md` has one `## vX.Y.Z — YYYY-MM-DD` section per version, newest first. With every commit that changes what users get:

1. `git fetch`, then check whether `origin/release/<VERSION>` exists, i.e. the version is already released.
2. If it does, bump `VERSION` and add a section on top: the next patch for fixes and small changes, the next minor for a major feature.
3. If it doesn't, add to the existing top section; never bump a version nobody has seen.
4. Set the top section's date to today. One short, user-facing line per change, prefixed `feat:` or `fix:`.

Changes to CI, docs or the build alone need no bump and no note.

Releasing (only when the user asks): `git push origin main:release/X.Y.Z`. The workflow stops if the branch doesn't match `VERSION` or the version has no notes.
