# Inkvault

Inkvault is an offline-first Android web-novel reader, downloader, and Android TTS audiobook player built with Kotlin, Jetpack Compose, and Room.

## Key Features
- **Offline Library & Downloader**: Save chapters from built-in site engines (WTR-Lab, TomatoMTL, WuxiaBox, NovelBin, NovelFull, FreeWebNovel, RoyalRoad, FanMTL, NovelHi, and custom JSON site add-ons) or import local EPUB/TXT books.
- **Native Android TTS Listening**: Continuous background narration with Android's built-in voices, per-novel speed/pitch/voice presets, Smart MTL/LitRPG speech cleaner, spoken pronunciation dictionary, Up Next audio queue, sleep timer, and listening history jump-back.
- **Reader Tools**: Scroll and page-turn modes, custom fonts/themes/margins, per-novel glossaries, regex/plain text replacement rules with undoable revision history, bookmarks, and an offline Character & Term Tracker.
- **Encrypted Two-Phone Sync**: Sign in with a username and password of your choice. End-to-end encrypted sync of reading positions, read flags, bookmarks, rules, queues, and resumable chapter-text bundles across devices via Cloudflare Workers KV (`sync-server/`). Shared-folder sync instead writes readable JSON. Use a private folder. Backup ZIPs are also unencrypted and exclude undo history. Restored add-ons start disabled and existing IDs are preserved.
- **Full Offline Backups**: Non-destructive ZIP backups covering novels, chapters, covers, reading positions, TTS presets, pronunciation rules, settings, and custom site add-ons.

## Building & Testing

Use JDK 21, Android SDK 36.1 and the included Gradle 9.3.1 wrapper. The published APK targets arm64-v8a and uses the .v2 application ID. Local debug builds use the standard Android debug signing key. Updates require the same application ID and signing identity.

```bash
# Run Android unit tests
./gradlew :app:testDebugUnitTest :app:lintDebug

# Test the Cloudflare Worker sync service
node sync-server/test.mjs
```

Releases are built, tested, R8-shrunk, and signed automatically via GitHub Actions on pushes to `main`.
To deploy sync-server updates to Cloudflare Workers, run `./sync-server/deploy.sh`.
