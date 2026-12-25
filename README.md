# Inkvault

Inkvault is an offline-first Android web-novel reader, downloader, and Android TTS audiobook player built with Kotlin, Jetpack Compose, and Room.

## Key Features
- **Offline Library & Downloader**: Save chapters from built-in site engines (WTR-Lab, TomatoMTL, WuxiaBox, NovelBin, NovelFull, FreeWebNovel, RoyalRoad, FanMTL, NovelHi, and custom JSON site add-ons) or import local EPUB/TXT books.
- **Native Android TTS Listening**: Continuous background narration with Android's built-in voices, per-novel speed/pitch/voice presets, Smart MTL/LitRPG speech cleaner, spoken pronunciation dictionary, Up Next audio queue, sleep timer, and listening history jump-back.
- **Reader Tools**: Scroll and page-turn modes, custom fonts/themes/margins, per-novel glossaries, regex/plain text replacement rules with undoable revision history, bookmarks, and an offline Character & Term Tracker.
- **Encrypted Two-Phone Sync**: End-to-end encrypted sync of reading positions, read flags, bookmarks, rules, queues, and resumable chapter-text bundles across devices via Cloudflare Workers KV (`sync-server/`) or a shared folder.
- **Full Offline Backups**: Non-destructive ZIP backups covering novels, chapters, covers, reading positions, TTS presets, pronunciation rules, settings, and custom site add-ons.

## Building & Testing

Requires Android SDK and Gradle 9.x (or Android Studio).

```bash
# Run Android unit tests
gradle :app:testDebugUnitTest

# Test the Cloudflare Worker sync service
node sync-server/test.mjs
```

Releases are built, tested, R8-shrunk, and signed automatically via GitHub Actions on pushes to `main`.
To deploy sync-server updates to Cloudflare Workers, run `./sync-server/deploy.sh`.
