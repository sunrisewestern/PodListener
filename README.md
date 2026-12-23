# PodListener

A podcast player for Android, written in Kotlin with Jetpack Compose. It is built around an **Inbox**, **multiple queues** and **tags**, in the spirit of AntennaPod. It also has a **Wear OS companion app** and supports **Android Auto**.

No account, no tracking, no server: your subscriptions live on your phone, and backups go to a file or your own WebDAV server.

<p align="center">
  <img src="docs/screenshots/subscriptions.png" width="200" alt="Subscriptions grid">
  <img src="docs/screenshots/inbox.png" width="200" alt="Inbox">
  <img src="docs/screenshots/queues.png" width="200" alt="Multiple queues: Up next, Commute and Deep dives">
  <img src="docs/screenshots/player.png" width="200" alt="Full player">
</p>
<p align="center">
  <img src="docs/screenshots/podcast.png" width="200" alt="Podcast page">
  <img src="docs/screenshots/episode.png" width="200" alt="Episode details">
  <img src="docs/screenshots/settings.png" width="200" alt="Playback settings">
</p>

## Download

Get the latest signed APKs from [Releases](https://github.com/sunrisewestern/PodListener/releases/latest):

- `PodListener-<version>.apk`: the phone app (Android 8.0+)
- `PodListener-Wear-<version>.apk`: the watch app (Wear OS 4+), optional

Both APKs are signed with the same key, which the watch needs to talk to the phone.

## Features

### Library
- **Subscribe** by pasting an RSS/Atom feed URL or a podcast's website (PodListener finds the feed in the page). Reads iTunes tags: artwork, duration, show notes.
- **Subscriptions grid** with new-episode badges, a **tag** filter row (All / each tag / Untagged), an error badge on a podcast whose last refresh failed, and a crossed-out sync icon on one with "Keep updated" off.
- **Podcast page**: header, description, episodes with sort and filters (unplayed / in progress / played / downloaded), multi-select, and per-podcast settings (rename, playback speed, skip intro/ending, auto-download, keep updated, notifications).
- **Episode page**: rich show notes with tappable links and tappable timestamps that seek.
- **History** and local **search** across podcasts and episodes. Skipped or finished an episode by mistake? **Put back** returns it from History to the queue it left, unplayed, at the position it had.

### Inbox and queues
- New episodes found by a refresh land in the **Inbox**. Play one, queue it, mark it played or swipe it away.
- **Multiple named queues** (say "Up next", "Commute" and "Deep dives"), shown as chips at the top of the Queue tab with their episode counts; swipe or tap a chip to switch. The Queue tab also shows how much listening time is left in the queue. "Up next" is the default. An episode can be in several queues. Drag to reorder, or long-press an episode and drop it on another queue's chip to move it there. Swipe actions show which queue they act on.
- Playback continues with the next episode **of the queue it started from**. Finished episodes leave the queue, with **Undo** on every "mark played". Skipping an episode or marking it played (on the phone or the watch) keeps its playback position; only finishing it (or marking it unplayed) starts it over.

### Player
- Media3/ExoPlayer in a background service, with a media notification, lock-screen controls, headset buttons, and the **Samsung Now Bar**.
- A mini player on every screen; drag it up like a drawer to open the full player.
- Rewind and fast-forward times you can set, speed presets from 0.75× to 2×, **sleep timer** (by minutes or end of episode), and resume position saved as you listen.
- **Live captions** (experimental, off by default): on-device speech recognition of what's playing, shown on a second page of the full player. Nothing leaves the phone.

### Downloads and refresh
- Downloads in the background with WorkManager, to the phone or the SD card. A download picks up where it was when the connection drops or changes from Wi-Fi to mobile data. Optionally deleted after playing; storage use is shown.
- Background feed refresh every few hours, with conditional requests (ETag / Last-Modified) and new-episode notifications.

### Backup and import
- **OPML** import and export (with tags).
- **Backups** of app settings and of the podcast database, to a file or a **WebDAV** server, by hand or on a schedule, with optional password encryption.
- **Restore from AntennaPod**: subscriptions, tags, per-podcast settings, played episodes and the queue, taken from an AntennaPod database export.

### Beyond the phone
- **Android Auto**: browse your Queue, Inbox, Podcasts and Downloads in the car, search, and voice requests like "play Planet Money on PodListener".
- **Voice assistants** (Gecko on Meta glasses): the media session's `LOAD_QUEUE` command loads a queue by its spoken name ("my queue", "commute"), where you left off, paused until the assistant has finished speaking; `SKIP_EPISODE` answers with what came next, and `PEEK_NEXT` says what will, changing nothing. Only trusted controllers and listed assistants get `LOAD_QUEUE` and `PEEK_NEXT`, since they name your queues and episodes.
- **Wear OS companion**: when the phone is nearby the watch is a remote control. On its own it plays from its own queue, streamed or downloaded to the watch. Position and queue sync both ways. See [docs/WATCH.md](docs/WATCH.md).
- **Home-screen widgets** and **app shortcuts**.
- **App updates** from this repository's releases: Settings → App updates checks GitHub, downloads the new APK (checked against the release's SHA256SUMS.txt) and installs it after you confirm. An optional daily check offers new versions. Updates only install over a build signed with the same key.

## Building

Requirements: Android Studio (or a recent Android SDK), JDK 17+, and Gradle via the wrapper. The Gradle daemon provisions JDK 25 itself (see `gradle/gradle-daemon-jvm.properties`).

```bash
./gradlew :app:assembleDebug          # phone app, debug
./gradlew :wear:assembleDebug         # watch app, debug
./gradlew testDebugUnitTest           # unit tests
./gradlew :app:connectedDebugAndroidTest   # instrumented / Compose UI tests (emulator)
```

Modules:

| Module | What it is |
|---|---|
| `:app` | Phone app: Compose UI, Room database, Media3 playback service, WorkManager jobs, Android Auto, widgets |
| `:wear` | Wear OS app: Wear Compose UI, its own Room database and player, downloads, sync client |
| `:shared` | Phone/watch sync protocol: data classes, Data Layer paths, JSON codec and merge rules |

Tech stack: Kotlin, Jetpack Compose + Material 3, Navigation Compose, Room, DataStore, OkHttp, Media3 (ExoPlayer and MediaLibraryService), WorkManager, Coil, coroutines/Flow, and manual dependency injection.

### Release signing

Release builds are signed only when the keystore is configured in `~/.gradle/gradle.properties` (never in this repository):

```properties
HEALTHANALYZER_STORE_FILE=/path/to/release.jks
HEALTHANALYZER_STORE_PASSWORD=...
HEALTHANALYZER_KEY_ALIAS=...
HEALTHANALYZER_KEY_PASSWORD=...
```

Without it, `./gradlew assembleRelease` produces unsigned APKs.

### Continuous integration and releases

[`.github/workflows/release.yml`](.github/workflows/release.yml) runs the unit tests and builds signed phone and watch APKs:

- on every pull request to `main` (build only);
- on a push to `main` that changes `app/build.gradle.kts`: when `versionName` is new (no `v<version>` tag yet), it tags and publishes a GitHub release;
- when you push a `v*` tag (build only if that release is already published with its files), or run it by hand with "Publish APKs to GitHub Release".

Release notes come from `release-notes/<version>.md` when that file exists. The workflow needs these repository secrets: `RELEASE_KEYSTORE_BASE64`, `HEALTHANALYZER_STORE_PASSWORD`, `HEALTHANALYZER_KEY_ALIAS` and `HEALTHANALYZER_KEY_PASSWORD`.

## Design docs

- [docs/SPEC.md](docs/SPEC.md): scope, data model and design of queues, inbox and tags
- [docs/WATCH.md](docs/WATCH.md): the Wear OS companion and its sync protocol
- [docs/TRANSCRIPTS.md](docs/TRANSCRIPTS.md): planned saved transcripts

Screenshots show public podcast feeds; the artwork belongs to each podcast.
