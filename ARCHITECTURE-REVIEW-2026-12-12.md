# Architecture review 2026-12-12 (on top of f6dbc45)

Scope: all of `src/main/java/boat` (~15.1k lines, 99 files), the build, CI and deployment. This review is about the
structure, not about single bugs: where responsibilities sit, how the parts depend on each other, and what makes
changes expensive. The bugs of the code review of 2026-12-11 are fixed. The accepted limits in `todo.md` ("Decisions
and known limits") are not repeated here. Safety net: 999 unit and 42 integration tests, 95.6% of lines and 78.7% of
branches covered, and the integration tests run in their own CI job.

## What the application is

A single Spring Boot process with two roles, chosen by `MODE` (`BOTH`, `SEARCH`, `DOWNLOAD`):

```
          web (BoatController, AdminController)          scheduled jobs (DownloadMonitor)
                 |                  |                       |            |            |
         torrent search      media lookup  <-----------  queue      hoster sync    upload
  (9 engines, rating, trackers) (TMDB, TVDB, file cache)  (Mongo)  (Premiumize/  (rclone copyurl
                 |                                                  AllDebrid)    to the library)
                 +--> cache check at the hosters                        |              |
                                                                 transfers (Mongo, @Version)
                                                                        |
                                                          library listings (rclone lsjson, Caffeine)
  offline tools on the same code: rename run (CLI and admin page), duplicate cleaner, series id migration
```

Storage: MongoDB (`transfers`, `queue`, `users`), a JSON file for the media lookups (`mediaProxyCache`), Caffeine for
the library listings, and many small in-memory caches. External processes: `rclone` and `ffprobe`. Deployment: a fat
jar, which stops itself when a newer release exists. The loop in `runBoat.sh` or the Docker restart policy then starts
the new release.

## Strengths (keep them)

- **The `rename` package is the model for the rest.** Most of it is pure functions in `object`s (`EpisodeParser`,
  `MovieNameParser`, `LibraryPaths`, `NameCleaner`...). It reaches the outside world only through small interfaces
  (`SeriesIdLookup`, `EpisodeTable`, `VideoProbe`, `RuntimeLookup`), with an `Online*` implementation each. That is why
  it is well tested without mocks.
- **The extension points are interfaces:** `TorrentSearchEngine` and `MultifileHoster`. Adding an engine or a hoster
  does not touch the pipeline.
- **Failures are explicit in the results.** `SearchResult.couldSearch`, `ExactMatch.complete`, `QueuedTorrentResult`
  and `AddTransferResult` tell "found nothing" apart from "couldn't ask". That is the right direction for the whole
  pipeline.
- **Concurrency on the transfers is handled:** optimistic locking (`@Version`) and `saveWith`/`updateTransfer`, which
  read the transfer again and retry.
- **The decisions are documented** (`todo.md`, README, KDoc that explains the why). The security is deliberate: TLS
  rules, SSRF limits, the cross-site filter, the auth cache.
- **Startup is safe:** the startup configuration check, the target-folder check, and `boat.scheduling.enabled` for the
  rename run.

## Findings

Ordered by how much they make future changes expensive. "Effort": S < 1 day, M a few days, L a week or more.

| # | Area | Finding | Suggested direction | Effort |
|---|---|---|---|---|
| A1 ✅ | `MultifileHosterService` (1003 lines) | **God class of the download side.** It does all of this: chooses the hoster (by priority, traffic, cache), creates and saves transfers, syncs the status with the hosters (`updateTransferStatus`, :447), runs the uploads to the drive (`checkForDownloadableTorrentsAndDownloadTheFirst`, :596-724, one 130-line method with the single-file and multi-file paths), builds target paths (`buildMediaTargetFile`, `uniqueTargetFilePaths`), caches traffic and remote torrents, invalidates the library listings, keeps upload progress (`localStatusStorage`), checks rclone, restarts and deletes. It has 8 collaborators and state from 6 different concerns. Most bugs of the last reviews were in here. | Split along the lifecycle: **`HosterGateway`** (the hoster list, cached `remoteTorrents`/traffic, choosing a hoster), **`TransferSync`** (hoster status → transfer), **`DriveUploader`** (files of a ready transfer → library, including the target-path building), **`TransferCommands`** (add, restart, delete, used by the web). Do the moves mechanically, behind the existing tests. | L |
| A2 ✅ | `DownloadMonitor` (397 lines) | **Business logic inside the scheduler.** `checkForQueueEntryAndAddToTransfers` (:185, ~100 lines) is the whole queue policy: when the queue waits, matching, the library check, the search, filtering by season, deferring. `clearTransferAndTorrentsWithErrors` and `isTransferObsolete` hold the retention rules. The class also writes the state of another service (`cloudFileService.isCacheFilled`, `cacheBuildStartedAt`, `lastCacheBuild`, :100-109) and wires a callback into `MultifileHosterService` (`onTransferReady`). | Make `DownloadMonitor` only the schedule (one line per job). Move the queue into a **`QueueProcessor`** and the retention rules into a **`TransferCleanup`**. Let the listing refresh live in the service that owns the listings (`LibraryIndex.refresh()`, see A6), so that service owns its own status. Then the queue and the cleanup can be tested without the scheduler. | M |
| A3 ✅ | `TransferStatus`, transitions | **Implicit state machine.** There are 14 statuses. The transitions are 11 assignments in `MultifileHosterService`, plus the retention rules in `DownloadMonitor.isTransferObsolete` and the restart on the info page. Some statuses are hardly used or not used at all: `DUPLICATE_ERROR` is never set, and `UPLOADED` and `DELETED` appear once each (a transfer is deleted after its upload). What may follow what is only in the prose of `todo.md`. | One `TransferLifecycle` (or methods on `Transfer`) with the allowed transitions, e.g. `markReady()`, `startUpload()`, `uploadFailed()`. Each sets the status and its counters (`failedUploadsToDrive`, `errorSince`) together. Remove the statuses that are never set. Test the transition table once, instead of through the services. | M |
| A4 ✅ | Packages, dependencies | **Packages by technical kind, with cycles.** `torrent` ↔ `multifileHoster`: `TorrentSearchEngineService` asks `MultifileHosterService` for the cache state (:226, :242), and the hoster service uses `Torrent`. `torrent → (root)`: `Torrent.toHtml` uses `BoatController.CONFIRM_OTHER_YEAR_SCRIPT` (`Torrent.kt:81`). `model → info/torrent`: `Transfer` formats with `TorrentHelper`, `MediaType` lives in `info`. `multifileHoster → (root)`: `ContentRenamer`. `info` mixes media lookup (TMDB/TVDB), the library (`CloudService`, `CloudFileService`) and the queue (`QueueService`). | Packages by feature, dependencies in one direction: `web` → `queue`, `search`, `transfer` → `hoster`, `library`, `media` → `core` (models, `HttpHelper`, settings). The search gets the cache state through a small interface (`CacheStateLookup`) that `hoster` implements. That breaks the cycle without changing behaviour. A test with ArchUnit, or a simple test that checks imports, keeps the direction. | M |
| A5 ✅ | Web layer | **HTML is built in Kotlin strings, also inside the domain.** `BoatController` (638 lines) and `AdminController` (1066 lines, 24 endpoints: users, cache, files, duplicates, rename run, empty folders, subtitles...) write the pages by concatenation. `Torrent.toHtml()` and `Transfer.toString()` produce HTML. So every log line with a transfer is HTML (`"Deleting Transfer: <br/>[<!-- ID:..."`), and escaping is spread over many places. | Keep `toString()` plain, for the logs. Move the HTML to view classes per page (`InfoPage`, `SearchResultsPage`...) or to a template engine (JTE/Thymeleaf escape by default). Split `AdminController` by topic (`UserAdmin`, `LibraryAdmin`, `RenameAdmin`, `DuplicateAdmin`). The admin controllers then depend on 2-3 services each, instead of 12. | M-L |
| A6 ✅ | Library (`CloudService`, `CloudFileService`, `RcloneUploader`) | **Three classes around one CLI, with the responsibilities crossed.** `CloudFileService` runs rclone for listing, deleting and moving, with its own process handling and timeouts (:434). `RcloneUploader` runs it for `copyurl` and `version`, with another process handling. `CloudService` (263 lines) builds library paths (letter folders, series folders), decides "already in the library", checks the target folder and the free space. The `filesCache` key is built by `CloudService.letterFolder`, but the `@Cacheable` is on `CloudFileService.getFilesInPath`, and 3 other places use `cacheManager.getCache("filesCache")` directly. | One **`RcloneClient`** (process, timeouts, JSON, kill on timeout) used by everything. On top of it a **`LibraryIndex`** that owns the listings: refresh, status, cache and keys in one place, no `CacheManager` outside of it. And the **`LibraryLayout`** (pure: which folder a title goes to), which `rename.LibraryPaths` already partly is. Merge the two. | M |
| A7 ✅ | Settings | **The configuration is a global singleton.** About 30 places in 18 files read `PropertiesHelper.getProperty/requireProperty` directly, Premiumize alone 8 times for its API key. The file is checked again every 2 s. Tests depend on the system property `boat.config`. Settings are read deep in the code (`RCLONEDIR` inside the upload, `ALLOW_PRIVATE_URLS` inside `HttpHelper`). So nobody can see which class needs which setting, and the hosters can't be configured per instance. | A typed **`BoatSettings`** bean (`rcloneDir`, `premiumizeApiKey`, `mode`...), injected. Keep the "file changed, read it again" behaviour inside it if it is wanted. Otherwise use Spring's `@ConfigurationProperties` with the cfg file as a property source. Start with the keys and `RCLONEDIR`. | M |
| A8 ✅ | Wiring | **Components are built by hand inside services.** The 9 engines are created in `TorrentSearchEngineService`, the hosters in `MultifileHosterService.createMultifileHosters`. `ContentRenamer`, `RcloneUploader` and `ReleaseMatcher` are default constructor arguments or are created inside other classes. Tests need `@TestBean` and constructor tricks for that, and the rule "AllDebrid only with an api key" is hidden in a factory of the service. | Register engines and hosters as beans and inject them as `List<TorrentSearchEngine>` / `List<MultifileHoster>`, enabled by settings (a condition on the API key). Drop the default constructor arguments in services. | S-M |
| A9 ✅ | Concurrency | **Several separate thread models.** There is a scheduler (2 threads), `@Async` on virtual threads, `runExclusively` (a set of names), `AtomicBoolean isDownloadInProgress`, a global `Parallel` executor, a `ForkJoinPool(32)` for the search, and `newFixedThreadPool` in `BoatController`, `CloudService`, `MediaProxyService` and `DuplicateCleaner`. `onTransferReady` starts uploads from the status thread. Each piece works, but whether two paths can run at the same time (e.g. the `/boat/download` request and the scheduled sync both call `addTransfersToDownloadQueue`) can only be told by reading all of them. | Name the rule and enforce it in one place: **one job runner** (`@Async` + `runExclusively`), and the web only *triggers* jobs (`jobs.requestSync()`) instead of running pipeline steps on the request thread. One bounded executor for blocking IO, passed in rather than created inside a service. Writing this rule down as an ADR is enough for a first step. | M |
| A10 ✅ | Caches | **About 12 caches, each with its own TTL code.** They are: `remoteTorrents` (10 s), traffic (30 s), target folder (1 d / 1 min), free space (10 min), `filesCache` (Caffeine, a global 12 h for *every* Spring cache, `Application.kt:23`), the media file cache (20k entries, file), `seasonCounts`, `imdbIds`, `theatricalYears`, `seasonNames`, the TVDB token, the tracker list, the auth cache. Each one has its own `nanoTime` logic and its own way to invalidate. | A small `Expiring<T>(ttl, clock)` helper, or one Caffeine cache per purpose with its own spec. Name them in one place (e.g. a `Caches` object with their TTLs) so they can be found and shown on the admin page. | S-M |
| A11 ✅ | Models | **`Torrent` is three things.** It is a search hit (rating, seeders, cache state), the status of a transfer at a hoster (`remoteStatusText`, `remoteTransferStatus`, `localTransferStatus`, `remoteProgress`, `folder_id`, `file_id`...), and the source of an upload. `TorrentMapper.mapTransferToTorrent` turns a transfer back into one. That is 30 mutable fields, and most of them are empty in each role. `Transfer.name` encodes `"<media title> \| <hoster name>"` and is parsed again (`hosterName()`, `updateHosterName`). | Separate types: **`SearchHit`**, **`HosterTransfer`** (what a hoster lists) and the persistent **`Transfer`** with explicit `mediaTitle` and `hosterName` (migrate once, like `addVersionToOlderTransfers`). Immutable `val`s where the code allows it. | M-L |
| A12 ✅ | `MediaProxyService` (695 lines) | It does the persistence of the file cache, the TTLs, the statistics, the ranking of results, the exact match, the season names, the IMDb ids, the theatrical years and the season counts. The cache key formats are parsed again with regexes (`YEAR_SEARCH_KEY_PATTERN`...). | Split into **`MediaCache`** (storage, TTL, keys as a sealed class instead of strings) and **`MediaLookup`** (search, rank, match). The ranking is already mostly pure and can become an `object` like the rename parsers. | M |
| A13 ✅ | Persistence, deployment | **Two stores, one of them not on a volume.** The media cache file (`mediaProxyCache`, up to 20k lookups) and `boat.log` are written to the working directory. In the Docker image that is `/home/boatuser`, and the image declares only `/tmp/boat` as a volume. `runDockeredBoat.sh` mounts nothing. A new container (each `docker build` + `run`) starts with an empty media cache, and TMDB/TVDB are asked again for everything. MongoDB is already there and is shared by the instances (`MODE`). | Move the media cache into a Mongo collection (one store, and backups for free), or at least write it into a mounted folder (a `CACHE_DIR` setting). | S |
| A14 ✅ | `ContentRenamer` (418 lines) | It sits in the root package and is ~20 one-line delegations to the `rename` objects, kept "for the callers". It also holds `processFilesFromDirectory` and `suggestRename`, the actual rename logic. `MultifileHosterService` uses it only for target paths. | Callers use `LibraryPaths`/`EpisodeParser` directly. `ContentRenamer` keeps the rename run only and moves to `rename`. | S |
| A15 ✅ | `TorrentHelper` (500 lines, 33 functions) | It is a catch-all `object`: rating, name normalization, size formatting, durations, year matching, release tags. The rating is the heart of the search and is mixed with formatting helpers. | Split it into `TorrentRating` (with the precompiled patterns from P1 of the last review), `ReleaseNames` and `Formatting`. | S |

Done (✅): A8, A13, A14 and the plain `toString()` of A5 in #741; A7 in the settings PR (`boat.core.BoatSettings`). A6 in the library PR: `boat.library.RcloneClient` runs every rclone command, `boat.library.LibraryIndex` owns the listings, their keys, their refresh and its status (no `filesCache`, no `CacheManager` for them). A3 in the lifecycle PR: `boat.transfer.TransferLifecycle` has the transition table and one function per transition, `DUPLICATE_ERROR` and `UPLOADED` (never set) are gone. A1 in the split PR: `HosterGateway`, `TransferCommands`, `TransferSync` and `DriveUploader`, `MultifileHosterService` only hands its callers on to them until they use the parts directly. A2 in the jobs PR: `services.QueueProcessor` and `services.TransferCleanup`, `DownloadMonitor` only runs the jobs and `/boat/download` triggers the sync job. The rule of A9 is written down in `docs/adr/0001-concurrency.md`, it is applied in step 4, and its rule 4 (bounded executors passed in) in the workers PR: `utilities.Workers` replaces the pools the services created themselves (`LibraryIndex`, `MediaProxyService.refreshCache`, `TorrentInfoService`, the `ForkJoinPool` of the search, the search list and the season counts). A4, first step, in the packages PR: the cycle `torrent` ↔ `multifileHoster` is broken by `torrent.CacheStateLookup`, `torrent` no longer uses the root package, the library classes (`CloudService`, `CloudFileService`, `RcloneUploader`) are all in `boat.library`, and `PackageDependencyTest` lists every package edge, so a new one fails and the list can only shrink. The move to packages by feature is still open. A5, admin part, in the admin PR: `AdminController` is split by topic into `boat.admin` (`AdminController` for the users and the status, `FileBrowserController`, `LibraryCleanupController`, `DuplicateController`, `RenameRunController`, with what they share in `AdminPages`), each with 3-6 collaborators instead of 12, and the URLs unchanged. The rest of A5 in the web PR: `BoatController` is split into `boat.web` (`SearchController`, `QueueController`, `InfoController`, with `WebPages` and `TitleQueries`), the HTML of torrents and transfers are view functions there (`boat.web.toHtml`), `Torrent.toString()` is plain text like `Transfer`'s, and the controllers use `HosterGateway`, `TransferCommands` and `DriveUploader` instead of the `MultifileHosterService` facade, which is left only as the `CacheStateLookup` of the search. `DownloadMonitor` moved to `boat.services`, so no package depends on the root package any more. The pages are built with kotlinx.html, which escapes text and attribute values on its own (`boat.web.html.page` is the frame of every page). The admin pages are converted in the first kotlinx.html PR, the pages of `boat.web` in the second, where `torrentEntry` and `transferEntry` replace the `toHtml()` of torrents and transfers, and `Torrent.debugRating` is plain text. No page builds HTML from strings any more. A15 in the TorrentHelper PR: `TorrentRating` (rating, filters, year match), `ReleaseNames` (normalized names, release tags, media type, magnet names, sizes) and `Formatting` (bytes, durations, url encoding). A10 in the caches PR: `config.Caches` names every cache with its TTL (listed on the admin page), `utilities.Expiring` replaces the hand-written TTL code of the target folder, the free space, the remote torrents and the traffic, and the unused Spring cache manager (a global 12 h for every cache) is gone. A12 in the media PR: `MediaCache` (file, TTLs, eviction, statistics), `MediaCacheKey` (a sealed class instead of strings parsed with regexes, the file format is unchanged) and `MediaRanking` (pure ranking and name matching), `MediaProxyService` keeps the lookups. The rest of A10 in the media details PR: the detail lookups of `MediaProxyService` (season counts, season names, IMDb ids, theatrical years) are `utilities.ExpiringMap`s with `Caches.MEDIA_DETAILS`, instead of hand-written 1-day checks and maps which never forgot anything. A11, first part, in the transfer names PR: `Transfer` has `mediaTitle` and `hosterName` as fields, its `name` is derived from them (and still saved, for older versions), `TransferService.splitNamesOfOlderTransfers` fills them in once from the saved names. A11, second part, in the search hits PR: the search finds `torrent.SearchHit`s (what the engine lists, the seeders of the tracker, the hosters which have it cached, the rating), the queue and the user add them, `Torrent` is only a torrent at a hoster, `torrent.MagnetUris` reads the hash and the name of a magnet uri for both. The rest of A11 in the hoster transfers PR: `Torrent` is now `multifileHoster.HosterTransfer`, what a hoster lists, with `val`s only, the hosters build it in one go and the upload status replaces its status text with a copy. A hoster gets the uri to add (`MultifileHoster.addToDownloadQueue`), `TorrentMapper.mapTransferToTorrent` is gone, and `boat.torrent` no longer depends on `boat.model`. The rest of A6 in the layout PR: `library.LibraryLayout` holds the folder rules (the letter of a title, the letter folders, the folder of an unmatched download), `rename.LibraryPaths` builds the file names of matched titles on top of it. The rest of A4 in the packages by feature PR: the code is in the packages of the structure below, `PackageDependencyTest` checks their layers (`LAYERS`) besides the list of edges. Two changes to the target: the transfer is split into `transfer` (the saved transfer, its states and lifecycle) and `download` (sync, commands, upload, cleanup), as the hosters need `TransferStatus` and the download needs the hosters; and `TorrentFile` is in `core`, the library, the hosters and the search use it.

## Suggested target structure

As it is after A4 (the layers from the bottom, `PackageDependencyTest.LAYERS`):

```
boat
├── core          settings (BoatSettings, Caches), HttpHelper, HttpUser, executors (Workers), Expiring, Formatting, TorrentFile
├── web.html      the page frame
├── releases      release names: ReleaseNames, ReleaseTags, TorrentType, SeasonRelease, MagnetUris
├── media         MediaProxyService, MediaCache, MediaRanking, TMDB, TVDB, BluRay
├── search        TorrentSearchEngineService, TorrentRating, TorrentInfoService, SearchHit, CacheStateLookup
├── security      users, authentication, htpasswd
├── search.engines  the search engines
├── library       RcloneClient, LibraryIndex (listings + refresh), LibraryLayout (paths), CloudService, RcloneUploader
├── transfer      Transfer, TransferStatus, TransferLifecycle, TransferService, TransferRepository
├── hoster        MultifileHoster, Premiumize, Alldebrid, HosterGateway, HosterTransfer
├── rename        (as it was), ContentRenamer, DuplicateCleaner, SeriesIdMigrator, the rename run (also the CLI)
├── download      TransferSync, TransferCommands, DriveUploader, TransferCleanup, MultifileHosterService
├── queue         QueueEntry, QueueService, QueueProcessor
├── jobs          DownloadMonitor (the schedule only), ShutdownService
├── web.admin     the admin pages
└── web           SearchController, QueueController, InfoController, views
```

A package only uses the layers below it. The search sees the hosters only through `CacheStateLookup`.
The release names were in `search` at first, the library, the rename, the hosters and the queue used them from
there; they are in `releases` now. Left as it is: `Premiumize` uploads with `RcloneUploader` of `library`.

## Suggested order

Each step is a separate PR, keeps the behaviour, and is covered by the current tests (unit + `boat.app` integration).

1. **Quick wins that unblock the rest:** A13 (cache file location), A14 (remove the `ContentRenamer` delegations), A8
   (engines and hosters as beans), and plain `toString()` for `Transfer`
   (part of A5).
2. **Settings** (A7). After that, the classes moved in the next steps say what they need in their constructors.
3. **Library** (A6). It is the most self-contained part, and A1 and A2 then use `LibraryIndex` instead of the cache
   manager.
4. **Transfer lifecycle** (A3), then **split `MultifileHosterService`** (A1) along it, then the **queue/cleanup out of
   `DownloadMonitor`** (A2). This is the biggest step and it is where the bugs were. Do the moves before any change in
   behaviour.
5. **Packages and the cycle** (A4) with a dependency test. It is mostly moving files once 1-4 are done.
6. **Web views and the admin split** (A5), then the models (A11), `MediaProxyService` (A12), caches (A10) and
   `TorrentHelper` (A15) as they are touched.
7. Write A9 down as an ADR (who may run what at the same time) before step 4, and apply it while doing step 4.

Before step 4, one more test is worth adding: an integration test of the restart and retention rules (a failed upload
→ restart → upload, an obsolete error → removed with its torrent). That is the code that moves most in A1 to A3, and
`DownloadFlowTest` only covers the happy path and the queue.
