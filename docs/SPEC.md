# PodListener — v1 spec

A basic Kotlin podcast player modelled on AntennaPod's core features.
Status: draft, agreed scope as of 2026-11-17.

## Scope

### In
| # | Feature | Notes |
|---|---------|-------|
| 1 | Subscribe by RSS URL | RSS 2.0 + Atom + iTunes tags (artwork, duration, description, guid, enclosure) |
| 3 | Subscriptions screen | Cover grid; long-press → unsubscribe / edit tags |
| 4 | Podcast detail | Feed header + episode list, newest first, played/unplayed state |
| 5 | Playback service | Media3 ExoPlayer in `MediaSessionService`; background, notification, lock screen, headset |
| 6 | Player controls | Play/pause, seek, −10s / +30s, speed 0.75–2×, mini-player on every screen. **Must show in Samsung Now Bar and lock-screen live notification** (see below) |
| 7 | Resume position | Saved every 10s while playing, on pause and when switching episodes; marked played when it reaches the end |
| 8 | Manual refresh | Pull-to-refresh on subscriptions and podcast detail |
| 9 | **Multiple queues** | See design below |
| 10 | Downloads | WorkManager download worker; play local file if present; delete after played (setting) |
| 11 | Background refresh | Periodic WorkManager job; "new episodes" notification |
| 12 | OPML import/export | Storage Access Framework (no storage permission) |
| 13 | Sleep timer | 15/30/45/60 min + "end of episode" |
| 14 | **Inbox** | See design below |
| 15 | **Tags** | See design below |

### Out (for now)
Podcast search/discovery, gpodder/Nextcloud sync, Chromecast, Android Auto,
widgets, chapters, transcripts, statistics, auto-download rules.

## Design of the less obvious features

### Multiple queues
- A `Queue` has a name and a sort order; one is the **active queue**.
  A default queue "Up next" always exists and cannot be deleted.
- An episode can be in **several queues** (join table `queue_item(queueId, episodeId, position)`).
- Episode actions: "Add to queue…" (pick one), "Play next" (top of active queue).
- Queue screen: tab/dropdown to switch queues, drag to reorder, swipe to remove, create/rename/delete queues.
- When an episode finishes, playback continues with the next item **of the queue it was started from**;
  the finished episode is removed from that queue (setting: keep or remove).

### Inbox
- New episodes found by a refresh (after the first subscription fetch) land in the **Inbox**.
- On first subscribe, only the newest episode goes to the Inbox (AntennaPod behaviour), so the Inbox isn't flooded.
- Leaving the Inbox: add to a queue, play, mark played, or "remove from inbox" (swipe). "Clear all" button.
- Episode state is `NEW` (in inbox) / `UNPLAYED` / `PLAYED`, plus `position` for in-progress.

### Tags
- Free-form tags on **subscriptions** (feed-level, like AntennaPod), many-to-many.
- Subscriptions screen gets a tag filter row (chips): All / each tag / Untagged.
- Edit tags from long-press or podcast detail.

### Samsung Now Bar / live notification
- Playback uses a standard Media3 `MediaSession` + media notification. On One UI 7+ this is
  what Samsung surfaces in the Now Bar and the lock screen media card — no Samsung SDK.
  Requirements: session active while playing, correct metadata (title, podcast, artwork, duration),
  custom commands for −10s / +30s so they show as buttons.
- No Android 16 Live Updates (promoted notifications) anywhere — downloads use a plain
  progress notification.
- ⚠️ Not yet verified against current docs (the lookup timed out) — must be checked on the
  SM-S938W before calling this done. The emulator can't show the Now Bar.

## Tech stack
Kotlin, Jetpack Compose + Material 3, single activity, Navigation Compose,
Room, DataStore, OkHttp, `XmlPullParser`-based feed parser, Media3 (ExoPlayer + session),
WorkManager, Coil, coroutines/Flow, manual DI (`AppContainer`). minSdk 26, target/compile SDK 36.

## Data model (Room)
- `Feed(id, url, title, author, description, imageUrl, link, lastRefreshed)`
- `Episode(id, feedId, guid, title, description, pubDate, duration, mediaUrl, mediaType, mediaSize, imageUrl,
  state[NEW/UNPLAYED/PLAYED], position, lastPlayed, downloadPath, downloadState)`; unique `(feedId, guid)`
- `Queue(id, name, sortIndex)`, `QueueItem(queueId, episodeId, position)`
- `Tag(id, name)`, `FeedTag(feedId, tagId)`

## Screens
Bottom nav: **Inbox · Queue · Subscriptions · Downloads**, plus Settings in an overflow.
Podcast detail, Episode detail, full Player (expanded from mini-player), Add-feed dialog.

## Milestones
1. **Skeleton** — project, DI, Room, feed parser (+ unit tests), subscribe by URL, Subscriptions + Podcast detail.
2. **Playback** — Media3 service, mini/full player, speed, skips, resume position, Now Bar check on device.
3. **Queues + Inbox** — multiple queues, inbox, episode states, auto-advance.
4. **Downloads + background refresh** — workers, notifications.
5. **Tags, OPML, sleep timer, settings.**

Each milestone ends with unit tests + Compose UI tests (`src/androidTest`) run on the emulator.

## v0.2.0 (milestone 6)
Added after v1: episode detail screen (rich show notes, tappable links and timestamps),
mark played when moving on with < 30 s left, resuming from headset/system media controls,
per-podcast speed / skip intro / skip ending / auto-download, conditional feed refresh
(ETag / Last-Modified), History and local Search, storage usage, download location
(phone or SD card) and "Delete all downloads". Room schema v5.

## Backup and restore
Settings → Backup has "Back up database", "Restore PodListener backup" and "Restore from AntennaPod".
Both restores share one pipeline (`data/backup/`): a reader turns the file into a `LibraryBackup`
(podcasts with settings, tags and episodes; queues), a confirmation dialog shows what's in it,
and `BackupImporter` restores it. The dialog's "Delete the current library first" option empties
the library (podcasts, episodes, downloads, queues but an empty "Up next", tags, history; app
settings stay) before restoring; otherwise the backup is merged in: played stays played, the more
recently played position wins, and episodes taken out of the inbox here stay out.

- **PodListener backup**: a consistent copy of the app's SQLite database (the file and its WAL are
  copied under the write lock, then folded into one file). Self-contained: restoring inserts the
  podcasts and episodes directly, so it works offline; the next refresh updates the feeds. Named
  queues are recreated by name. Downloaded files aren't included. Older schema versions are read
  too (missing columns fall back to defaults).
- **AntennaPod export** ("Export database" in AntennaPod): subscribed feeds only (archived,
  preview and local-folder feeds are skipped); tags without AntennaPod's `#root` marker; rename,
  speed, skip intro/ending, keep updated and notifications per podcast. Each feed is fetched
  from the network and episodes are matched to it (guid, then enclosure URL, then unique title);
  episodes the feed no longer lists are counted, not restored. AntennaPod's queue goes to "Up next".

Per-podcast settings added for this (Room schema v6): rename (`customTitle`, with the feed's own
title kept in `feedTitle`), keep updated (off = left out of refresh-all and the background
refresh), and new-episode notifications.
