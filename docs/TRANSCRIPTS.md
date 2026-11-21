# PodListener — Transcripts design

Status: draft, 2026-11-20. Not implemented. Transcripts were listed as "Out (for now)" in
[SPEC.md](SPEC.md); this doc brings them in.

## Goals

- Show a transcript for an episode, highlight the current line while it plays, and seek when you tap a line.
- Get transcripts the cheapest way first: free from the feed, then on-device, then a cloud API the user opts into.
- Transcribe each episode only once. Keep the result in Room and back it up.

Non-goals for v1: live captions while streaming, translation, a watch UI, full-text search across the library
(the schema leaves room for an FTS table later).

## Source ladder

For each episode, `TranscriptRepository.resolve(episodeId)` tries these in order and stops at the first that works:

| # | Source | Cost | Timestamps | When it's used |
|---|--------|------|------------|----------------|
| 1 | **Feed** (`<podcast:transcript>`) | free, one HTTP GET | yes (VTT/SRT/JSON), none for HTML/plain text | always, automatically, when the feed has one |
| 2 | **On-device** (ML Kit GenAI Speech Recognition) | free, private, slow | word-level, streaming mode only | the user taps *Transcribe* and `checkStatus()` says the device supports it |
| 3 | **Gemini** (`gemini-3.5-transcribe`, the user's own API key) | paid per token, fast | segment/word level | the user opted in and saved a key; taps *Transcribe* or turns on per-podcast auto-transcribe |
| — | Bundled Whisper / Parakeet | APK or model download of 75–600 MB | yes | **Deferred.** We revisit only if the on-device spike (Phase 3) fails on the S25 Ultra |

Why the bundled-model option is deferred: it adds hundreds of MB, a native build (whisper.cpp NDK or ONNX Runtime),
and thermal and battery work, and it only helps devices that have neither ML Kit Advanced nor a user willing to
use a cloud key. Phases 1–2 can ship without it.

The *Engine* setting controls which steps are allowed: `Auto` (1→2→3), `Feed + on-device only`
(never uploads audio), or `Feed only`.

## Data model (Room v11 → v12, AutoMigration)

```kotlin
// Links parsed from <podcast:transcript>; there can be several per episode.
@Entity(tableName = "transcript_link",
        primaryKeys = ["episodeId", "url"],
        foreignKeys = [ForeignKey(EpisodeEntity::class, ["id"], ["episodeId"], onDelete = CASCADE)])
data class TranscriptLinkEntity(
    val episodeId: Long, val url: String,
    val mimeType: String,          // text/vtt, application/x-subrip, application/json, text/html, text/plain
    val language: String?, val rel: String?,  // rel="captions" means the file is captions, not a full transcript
)

// One row per episode: the transcript we're showing.
@Entity(tableName = "transcript",
        foreignKeys = [ForeignKey(EpisodeEntity::class, ["id"], ["episodeId"], onDelete = CASCADE)])
data class TranscriptEntity(
    @PrimaryKey val episodeId: Long,
    val source: TranscriptSource,  // FEED | ON_DEVICE | GEMINI
    val status: TranscriptStatus,  // QUEUED | RUNNING | PARTIAL | DONE | FAILED
    val timed: Boolean,            // false for HTML/plain text: no highlight or tap-to-seek
    val language: String?,
    val engine: String?,           // e.g. "gemini-3.5-transcribe", "mlkit-advanced"
    val chunksDone: Int, val chunksTotal: Int,   // resume point and progress for chunked jobs
    val awaitingDownload: Boolean, // queued, but waiting for DownloadRepository to finish
    val remoteFileName: String?,   // Gemini Files API name of the chunk in flight, so a retry can delete it
    val error: String?,
    val audioUrl: String?,         // enclosure URL when transcribed; shown as a hint only, see below
    val createdAt: Long, val updatedAt: Long,
)

@Entity(tableName = "transcript_segment",
        primaryKeys = ["episodeId", "idx"],
        foreignKeys = [ForeignKey(TranscriptEntity::class, ["episodeId"], ["episodeId"], onDelete = CASCADE)],
        indices = [Index(value = ["episodeId", "startMs"])])
data class TranscriptSegmentEntity(
    val episodeId: Long, val idx: Int,
    val startMs: Long, val endMs: Long,
    val speaker: String?, val text: String,
)
```

- We store normalized segments, not the raw VTT/SRT blob. Every source maps to the same shape, the player
  can binary-search `startMs`, and a later FTS4 table can be built on `text`. A 1-hour episode is roughly
  600–1,500 segments, about 60 KB.
- A segment is about one sentence. Sentences are capped at 15 s, and a new segment starts after a speaker change or
  a pause longer than 700 ms. This happens in `SegmentBuilder` for word-timed sources.
- **Writes:** never write `TranscriptEntity` with `@Insert(onConflict = REPLACE)`. In SQLite a REPLACE is a
  DELETE followed by an INSERT, so the cascade would wipe every saved segment. Use `@Update` or targeted
  `UPDATE transcript SET chunksDone = …` queries, and use `@Upsert` only for the first insert.
- Add Room type converters for `TranscriptSource` and `TranscriptStatus` in `AppDatabase.Converters`.
- **No automatic staleness:** many feeds use dynamic ad insertion, which changes enclosure URLs, byte lengths and
  ad positions on every fetch. Our own transcripts match the file we downloaded and played, so they stay correct
  as long as that file is played. Feed transcripts can be off by the length of the inserted ads; we accept that
  and don't try to correct it in v1. If `audioUrl` differs from the current enclosure, the transcript screen
  shows a "the audio may have changed" note with *Re-transcribe*. It is never invalidated automatically.
- On app start, rows stuck in `RUNNING` with no matching WorkManager job are set to `FAILED("interrupted")`.
- `FeedRepository.refreshFeed` replaces `transcript_link` rows for each episode. It never touches `transcript`,
  in the same way it already keeps `position` and the download fields.
- Deleting the downloaded audio keeps the transcript. Unsubscribing removes it through the cascade.

## Feed transcripts (Phase 1)

- `FeedParser`: add the namespace `https://podcastindex.org/namespace/1.0` and parse
  `<podcast:transcript url type language rel>` into `ParsedEpisode.transcripts`.
- Format preference when there are several links: JSON, then VTT, then SRT, then HTML/plain. Prefer a link whose
  language matches the episode or feed language.
- Parsers live in `data/transcript/format/`. They are pure Kotlin and unit-tested:
  - `VttParser`: cue timings, `<v Speaker>` voice tags, and stripping inline tags.
  - `SrtParser`: handles a comma decimal separator and a BOM.
  - `PodcastJsonParser`: `{"version","segments":[{"startTime","endTime","speaker","body"}]}`, with times in
    float seconds.
  - `HtmlTranscriptParser`: plain text only (`timed = false`).
- Fetch when the user opens the transcript, through the shared `httpClient`, then save it. There's no worker
  because the file is small. Prefetch for downloaded episodes is optional (a setting, default off).

## Transcription pipeline (Phases 2–3)

`TranscriptionWorker` uses unique work `transcribe-$episodeId` and the tag `TranscriptionWorker.TAG`, with
exponential backoff. Queue policy: `KEEP` while a job is running. A manual *Retry* uses `REPLACE` once the
previous job is no longer running, so an old finished or failed entry can't block the retry.

1. **Needs local audio, and never runs its own download.**
   - If the episode isn't downloaded, *Transcribe* calls `DownloadRepository.enqueue(id)` (the existing
     `download-$id` unique work, state checks and cancel). It then saves the transcript row as
     `QUEUED, awaitingDownload = true`.
   - After `dao.markDownloaded`, the download code calls `TranscriptRepository.onDownloaded(id)`, which enqueues
     the transcription.
   - Cancelling the download clears the pending request and leaves a `FAILED("download cancelled")` row.
   - **Don't chain `DownloadWorker` inside the transcription work.** That would bypass `download-$id`, so two
     workers could write the same `.part` file, and `DownloadWorker` returns success without doing anything
     unless the state is `QUEUED`.
2. **Chunk everything first** (`AudioChunker`). Write all chunks to `cacheDir/transcribe/<id>/` before any
   engine call. Once the chunks exist, the job no longer depends on the downloaded file, so "delete after played"
   (`PlaybackService`) or a user deleting the download mid-job doesn't break it. The cost is temporary disk space
   about equal to the episode's size. The chunker reads the extractor **sequentially, in one pass, with no
   `seekTo`**. Seeking is inaccurate on VBR MP3 files without a TOC.
   - **MP3:** write the raw frames to `.mp3` files.
     - Skip the leading `Xing`/`Info`/`LAME` frame; it declares the whole file's duration.
     - A cut can leave a few frames' worth of bit-reservoir data at the start of the next chunk. That causes a
       glitch of about 26 ms, which doesn't matter for speech recognition.
     - Don't use `MediaMuxer` here; its MP4 output doesn't officially support MP3.
   - **AAC (m4a/mp4):** use `MediaMuxer(MUXER_OUTPUT_MPEG_4)` to write `.m4a` chunks with the track's own
     `csd-0`. This works for HE-AAC and explicit sample rates, which hand-written ADTS headers would get wrong.
   - **Other codecs (Opus, Vorbis):**
     - Upload the whole file if it's under the duration limit.
     - Otherwise, once Phase 3's `PcmDecoder` exists, decode, then re-encode 25-minute AAC chunks.
     - Until then, mark it `FAILED("unsupported codec")`.
   - **Chunk length and overlap:**
     - Chunks are about **25 min** (Gemini allows 30 min when timestamps are on) and end at a frame or sync-sample
       boundary.
     - A ring buffer keeps the last **5 s** of frames, which are written again at the start of the next chunk to
       make the overlap.
   - **Offsets:** `chunkOffsetMs` is the `sampleTime` of the chunk's first sample, read in order, so it's
     correct for VBR. Each returned timestamp gets `+ chunkOffsetMs`. We check the chunk length against the
     extracted timestamps rather than file headers.
   - **Merge** (`ChunkMerger`, unit-tested):
     - Within the overlap window, drop chunk N+1's segments that match the last emitted segments by normalized
       text (a token-overlap ratio of at least 0.6) and lie within 1.5 s of them.
     - Keep the rest, even if they start before the boundary.
     - If chunk N's output ended early (it was truncated), there's no matching to do, and the gap is logged.
   - **Checkpointing:** process one chunk at a time. In one transaction, insert that chunk's segments and run
     `UPDATE chunksDone`. Then delete the chunk file. A retry starts at `chunksDone` (chunks are made again if the
     cache was cleared). The transcript shows `PARTIAL` with the text so far.
3. **Engine** (`TranscriptionEngine` interface, `suspend fun transcribe(chunk: File, lang: String?): List<RawSegment>`).

### Gemini engine (Phase 2)

- **Key:** the user pastes their own Gemini API key in Settings → Transcription.
  - It's encrypted with the existing `KeyCipher` (AndroidKeyStore AES-GCM) in its own prefs file
    (`transcribe_secrets`).
  - That file is left out of Android cloud backup and device transfer through new
    `dataExtractionRules`/`fullBackupContent` XML, because the manifest currently has `allowBackup="true"` with
    no rules. The KeyStore key doesn't move to a new device, so a backed-up ciphertext couldn't be decrypted there
    anyway.
  - Decryption is wrapped in `runCatching`. If it fails, the key reads as "missing" and the user is asked to enter
    it again; the app doesn't crash.
  - The key is never in the APK, `AppSettings`, the DB backup or logs. An OkHttp interceptor removes the
    `x-goog-api-key` header from any log output.
- **HTTP client:** `httpClient.newBuilder()` with a 10-minute read and write timeout and a 15-minute call timeout.
  The shared client's 60 s read timeout would cut off a 25-minute chunk upload or a long transcribe call.
- **Upload:** use the Files API resumable upload with OkHttp: `start`, then `upload, finalize`, then poll until
  the file is `ACTIVE`. Don't send inline base64.
- **Transcribe:** call `gemini-3.5-transcribe` with timestamps on, language hint = episode or feed language, and
  diarization as an option (off by default; it's experimental with 3+ speakers). The model id is a setting
  (default `gemini-3.5-transcribe`) so a model rename doesn't need a release.
  The dedicated transcribe model uses the **Interactions API**, not `generateContent`. The Phase 2 spike checks the
  request and response shape against the docs and saves a recorded response as a test fixture.
- **Cleanup:** save `remoteFileName` to the row before the upload starts. Call `files.delete` in a `finally`
  block, and clear the field. When a retry finds `remoteFileName` set, it deletes that file first. The 48-hour
  server expiry is the backstop. Polling `files.get` for the `ACTIVE` state stops after a 5-minute limit and
  then fails the chunk.
- **Safety rails:**
  - Before the first upload, show a one-time disclosure: "the audio is sent to Google".
  - Show an estimated input token count (25 tokens/s, about 90k for an hour, plus output) before a manual run.
    It's based on the duration measured from the downloaded file, because `episode.duration` is often 0. We show
    tokens, not a price, since prices change.
  - Network setting: Wi-Fi only (default) or any network.
  - Map errors from the API's `error.status` field, not just the HTTP code:
    - `UNAUTHENTICATED`/`PERMISSION_DENIED` (401/403) → "check your key", no retry.
    - `INVALID_ARGUMENT` (400) → show the message, no retry.
    - `NOT_FOUND` (404, the model id) → "check the model id".
    - `RESOURCE_EXHAUSTED` (429) and 5xx → retry with backoff.
  - An output that ends well before the chunk's duration is treated as truncated: retry once, then mark `PARTIAL`.
- **Client:** a small hand-written `GeminiClient` on the shared OkHttp client with kotlinx-serialization, to avoid
  pulling in an SDK for two endpoints. It's tested with MockWebServer, which is already a dependency.

### On-device engine (Phase 3, starts with a spike)

`com.google.mlkit:genai-speech-recognition` (currently `1.0.0-alpha2`).

Constraints that shape the design (to be confirmed in the spike):
- It needs **Kotlin 2.3+**. The project is on 2.2.21, so we have to upgrade Kotlin first.
- It needs API 31+ at runtime (the app's minSdk is 26), so it's gated behind a runtime check.
- `MODE_ADVANCED` (Gemini Nano through AICore) is listed for the Galaxy S26 and for SoC SM8750. The S25 Ultra is
  SM8750, so it may qualify. `checkStatus()` on the real device decides. Below Advanced, `MODE_BASIC` is the
  platform recognizer and is weak on long, multi-speaker audio, so we offer only Advanced.
- **Word timings are available only for streaming sources** (`fromPfd`) and not for `fromFile`. Streaming needs
  16 kHz mono 16-bit PCM, reportedly fed at real-time speed. That means:
  - We decode with `MediaCodec` and resample to 16 kHz mono (`PcmDecoder`), then write through a pipe.
  - A 60-minute episode may take about 60 minutes. The spike measures whether the pacing is enforced.
  - The worker runs as a foreground service of type **`mediaProcessing`** on API 35+ (the type meant for this
    kind of work; it allows 6 h per 24 h) and `dataSync` below that. It requires charging by default. This needs
    `FOREGROUND_SERVICE_MEDIA_PROCESSING` in the manifest, plus a `tools:node="merge"` override on WorkManager's
    `androidx.work.impl.foreground.SystemForegroundService` setting
    `foregroundServiceType="dataSync|mediaProcessing"`. Without both, `setForeground` throws.
  - Speech is streamed **per 25-minute chunk**, using the same `AudioChunker` checkpoints, so a timeout or the
    6-hour limit loses at most one chunk.
  - The `PcmDecoder` writer and the pipe reader run on separate IO dispatchers. A pipe holds about 64 KB, so
    running them on one thread would deadlock.
  - Starting a foreground service from the background is restricted on API 31+. Manual runs start while the app
    is in the foreground. Auto-transcribe is enqueued from inside the download worker, which is already running
    in the foreground. If `setForeground` still fails, the job waits for the next app open; it doesn't crash.
  - Word timings go through `SegmentBuilder` to make segments.
- If it's slow but works, it stays an "overnight, private" option. If the S25 Ultra can't use Advanced, we drop
  Phase 3 and revisit the deferred bundled-model row.

## UI

- **Player screen:** add a *Transcript* button in the controls row. It opens `TranscriptScreen` (a full-screen
  route, with the mini-player kept).
  - A `LazyColumn` of segments, with the speaker label shown only when it changes.
  - The current segment comes from `PlaybackController.state.positionMs` by binary search over `startMs`, inside
    `derivedStateOf` so it recomposes only when the index changes. It's highlighted.
  - Auto-scroll keeps the current line about a third of the way down the screen. Scrolling by hand pauses
    auto-scroll, and a *Jump to now* chip brings it back.
  - Tapping a line calls `seekIfCurrent(episodeId, startMs)`, or `playAt` if a different episode is playing.
  - In-transcript search through the top-bar search field, with next/previous match.
  - Untimed (HTML) transcripts show as plain text with a note that they have no timings.
  - A `PARTIAL` transcript shows a progress footer.
- **Episode screen:** a transcript row under the action buttons, with these states:
  - *Transcript available* (feed) or *Transcript*: opens the transcript.
  - *Transcribe*: shows the engine it'll use, and the token estimate for Gemini.
  - *Transcribing 2/3…*: has a cancel action.
  - *Failed · Retry*.
- **Episode options menu:** *Transcribe*, *Re-transcribe* and *Delete transcript*.
- **EpisodeCard:** a small transcript icon when `transcript.status == DONE` (optional, low priority).
- **Settings → Transcription:**
  - Engine (Auto / Feed + on-device / Feed only).
  - Gemini API key, which shows a masked value and offers *Test key*.
  - Model id.
  - Wi-Fi only.
  - On-device: require charging.
  - Prefetch feed transcripts for downloaded episodes.
- **Per-podcast setting (Phase 4):** auto-transcribe new downloads. It's a new
  `FeedEntity.autoTranscribe` column (`@ColumnInfo(defaultValue = "0")`) in its own AutoMigration.

## Backup

`PodListenerBackup.export` copies the DB file, so the new tables go out automatically. Restore needs to be
written:
- **Restore** `DONE` and `PARTIAL` rows (and their segments) for `GEMINI` and `ON_DEVICE` sources. They cost
  money or time to regenerate.
  - Add them to `PodListenerBackup.read` and `LibraryBackup`.
  - Match episodes with the existing `BackupMapping.match` (guid, then mediaUrl, then title).
  - Handle the `selfContained` path in `BackupImporter` as well.
  - `QUEUED` and `RUNNING` rows are never restored, so no row is left waiting for a worker that doesn't exist.
- **Skip** `FEED` transcripts and `transcript_link`. They come back on the next refresh and fetch.
- The Gemini key is never backed up: the app's DB backup doesn't copy its prefs file, and Android cloud backup
  excludes it (see Gemini engine).
- Size: about 60 KB per hour of transcript. A library with 500 transcribed hours adds about 30 MB to every
  auto-backup snapshot. That's acceptable for v1. If it becomes a problem, add a setting to leave transcripts out
  of auto-backup.

## Phases

| Phase | Scope | Exit check |
|---|---|---|
| 1 | Feed transcripts: parser, schema v12, `TranscriptRepository`, `TranscriptScreen`, the episode-screen row | Unit tests for the parsers and the FeedParser tag. `TranscriptScreenTest` (seeded segments: highlight follows a fake position, tapping seeks) passes on emulator-5554 |
| 2 | Gemini engine: `AudioChunker`, `ChunkMerger`, `TranscriptionWorker`, `GeminiClient`, key settings. **First task:** check the `gemini-3.5-transcribe` Interactions API request and response against the live docs with one call | MockWebServer tests for upload, transcribe, delete, retry and resume. Chunker tests on MP3 CBR, MP3 VBR and AAC fixtures (offsets within ±50 ms). One real 70-minute episode on the emulator with the user's key, then a spot-check of 5 tap-to-seek points |
| 3 | Spike: ML Kit on the S25 Ultra (Kotlin 2.3 upgrade first) | `checkStatus()` result, a timing measurement on a 10-minute clip, and the accuracy compared with Gemini. Go or no-go |
| 4 | Per-podcast auto-transcribe, transcript icon on cards, FTS search across the library | — |

## Open questions

1. Is the Interactions API request and response shape for `gemini-3.5-transcribe` stable enough, or should we use
   a general Flash model through `generateContent` with an SRT-output prompt as a fallback engine? The fallback
   would need the same chunking, since timestamp drift starts above about 30 min.
2. Should diarization be on by default for interview shows? It's experimental with 3+ speakers.
3. Should feed transcripts with `rel="captions"`, which are often auto-generated, rank below our own Gemini
   transcripts when both exist? For now we take the feed's, because it's free.
