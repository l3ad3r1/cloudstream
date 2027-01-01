# Prism Download Engine & Multi-Download Fixes

## New Features (`prism-engine` Integration)
- **Native Rust Engine (`rust/prism-jni` -> `libprism_jni.so`):**
  - Wraps [`prism-engine`](https://github.com/FortoGraphy/prism-download-manager/tree/main/crates/prism-engine) via JNI for `arm64-v8a` and `x86_64`.
  - **Up to 32-connection accelerated downloads** (`max_connections_cap = 32`, `default_connections = 16`) with dynamic work-stealing and automatic per-host limit adaptation.
  - **Disk-backed crash-safe resume:** Periodically checkpoints `ResumeState` every 2 seconds via `handle.checkpoint()` (atomic `.tmp` + rename to `filesDir/prism_downloads/<id>/resume_state.json`), plus saves on pause/error, so paused or interrupted downloads resume from saved segments instead of restarting from byte 0.
  - **Stream support:** Supports `VIDEO`, `M3U8` (HLS), and `DASH` links through `PrismBridge.downloadWithPrism(...)` in `VideoDownloadManager.downloadSingleEpisode`, with automatic fallback to Cloudstream's built-in downloader if `libprism_jni.so` is unavailable.
  - **Scoped Storage / SAF bridge:** Downloads into `filesDir/prism_downloads/<id>/` and streams completed files into Cloudstream's `SafeFile` (`setupStream`).
  - **Android TLS verification:** Uses `org.rustls:rustls-platform-verifier:0.2.0` initialized via `rustls_platform_verifier::android::init_with_env`.
- **Instrumentation Test (`PrismMultiDownloadTest.kt`):**
  - Verifies `libprism_jni.so` loading and 4 concurrent multi-connection range downloads against a local HTTP server.

## Additional Ported Upstream Fixes & Features
- **In-App Updater:** Pointed `InAppUpdater.kt` to `l3ad3r1/cloudstream`.
- **#3147:** Cancel and clear inactive downloads when clearing the download queue (`DownloadQueueManager.removeAllFromQueue`).
- **#3207:** Show title and read-only progress bar when tapping the screen while player controls are locked.
- **#3297:** Higher playback speeds (up to 4.0x) and configurable long-press hold speed.
- **#3092:** Preserve source and subtitle selection between episodes.
- **#3233:** Fix ExoPlayer buffering and `SimpleCache` 0-byte LRU eviction contention.
- **#3380:** Select a stream's own subtitle track without reloading the player.
- **#3385:** Mark the right episodes with "Mark as watched up to this episode".
- **#3395:** Return focus to the opened card after Back on the TV home page.
- **#3401:** DNS over HTTPS: stop retrying dead providers and add IP-based options.
- **#3409 / #3410 / #3411:** Fix settings key mismatches (GitHub Proxy switch, player title limit, and preference writes).
- **#3428:** Fix audio language carrying over when switching profiles.
- **#3470:** Infer HLS MIME type for external audio tracks.
- **#3479:** Add `Vixstream` (`Vixeo` mirror) extractor.

## Legacy Multi-Download Bug Fixes
1. **Non-thread-safe `downloadStatus` map (`DownloadManager.kt`):**
   - Replaced `HashMap<Int, DownloadType>` with `ConcurrentHashMap<Int, DownloadType>` to prevent `ConcurrentModificationException` and map corruption when multiple concurrent downloads and UI observers read/write status simultaneously.
2. **Concurrent extractor link/subtitle collection (`DownloadManager.kt`):**
   - Replaced unsynchronized `mutableSetOf()` for `currentLinks` and `currentSubs` in `EpisodeDownloadInstance.downloadEpisodeWithoutLinks()` with `Collections.synchronizedSet(mutableSetOf())` and synchronized snapshots before sorting.
3. **CAS retry side effects & shutdown race (`DownloadQueueService.kt`):**
   - Moved `DownloadQueueManager.popQueue(context)` and `downloadInstance.startDownload()` outside `_downloadInstances.update { ... }` so `MutableStateFlow.update` CAS retries cannot pop extra items or start duplicate downloads.
   - Cleared `isRunning = false` and `DownloadQueueManager.onQueueServiceStarted()` in `queueJob.invokeOnCompletion` before `stopSelf()` to close the shutdown race where newly queued downloads were dropped.
4. **Duplicate collectors & service-start flooding (`DownloadQueueManager.kt`):**
   - Guarded `_queue.collect` persistence in `init()` with `AtomicBoolean` (`isPersistenceInitialized`) so `MainActivity` recreations do not leak duplicate collectors.
   - Coalesced `startQueueService()` with `AtomicBoolean` (`isStartingService`) and caught `startForegroundService` exceptions when batch-scheduling downloads.
5. **Observer mutation during event dispatch (`Event.kt`):**
   - Snapshotted `observers.toList()` inside `synchronized(observers)` in `Event.invoke` and `EmptyEvent.invoke` so unsubscribing during dispatch (e.g. `DownloadMetaData.close()`) never throws `ConcurrentModificationException`.

## v4.9.5 Release Notes (OTA, Player & Downloads UI)
- **Demuxed HLS Audio & Quality/Subtitle Support:**
  - `M3u8Helper2.parseMasterInfo` parses master `.m3u8` playlists (`#EXT-X-STREAM-INF`, `#EXT-X-MEDIA:TYPE=AUDIO`, `#EXT-X-MEDIA:TYPE=SUBTITLES`).
  - `PrismBridge` downloads both the selected video variant and the default/English audio rendition and muxes them together with `Media3 Transformer` (`remuxVideoAndAudioToMp4`), pruning stale `prism_downloads` temp folders and retrying `setupStream` with a unique filename on MediaStore `IOException`.
  - `ResultViewModel2` and `EpisodeAdapter` expand master `.m3u8` qualities (`1080p`, `720p`, `480p`, etc.) into a quality picker on Movie and Episode downloads, and `RepoLinkGenerator` populates HLS subtitle tracks for both live playback and subtitle downloads.
- **Multi-Stream Speed & Connection Indicator:**
  - `VideoDownloadManager`, `PrismBridge`, and `DownloadQueueAdapter` display active stream count and live transfer speed in a single indicator (e.g. `8 streams • 4.2 MB/s`) in the Download Queue and notification.
- **Nested Downloads Folders & Sort/Filter:**
  - `DownloadFragment` / `DownloadAdapter` / `DownloadViewModel` organize downloads into 3-level nested folders (`TvType` → `Source` → items) with clean text folder cards, long-press folder deletion, and a Sort/Filter dialog to hide/show folders or toggle the Network stream button.
- **Navigation, Library, Result & OTA Fixes:**
  - `MainActivity.onNavDestinationSelected`: pops back to `navigation_home` cleanly from Downloads and other tabs.
  - `LocalList` / `LibraryViewModel`: adds a **Continue Watching** tab from local watch history (`HomeViewModel.getResumeWatching()`).
  - `PreviewGenerator`: disables background seekbar frame-bursting by default and throttles remote preview fetches (`250ms`, `MAX_LOD = 4`) to prevent CDN rate-limit triggers.
  - `ResultFragmentPhone` / `ResultFragmentTv` / `ResultViewModel2`: fixes inverted trailer player visibility, adds `posterImage` fallback when `posterBackgroundImage` returns HTTP 404, and adds TMDB trailer fallback lookup when providers omit `addTrailer(...)`.
  - `GithubViewModel`: parses semver from release asset names (`cloudstream-4.9.5` vs `4.9.5`) so the OTA updater does not prompt when already on the latest version.
