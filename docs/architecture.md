# Architecture

boat is a single Spring Boot process (Kotlin, Java 25) with two roles, chosen by `MODE` (`BOTH`, `SEARCH`, `DOWNLOAD`):

```
        web pages (boat.web, boat.web.admin)               scheduled jobs (boat.jobs.DownloadMonitor)
               |                  |                        |             |              |
        torrent search      media lookup  <------------  queue      hoster sync      upload
  (engines, rating, tracker) (TMDB, TVDB, cached)       (Mongo)  (Premiumize/TorBox/ (rclone copyurl
               |                                                     AllDebrid)      to the library)
               +--> cache check at the hosters                          |                |
                                                                 transfers (Mongo, @Version)
                                                                        |
                                                          library listings (rclone lsjson or a local folder)
  on the library: rename run (admin page and CLI), duplicate cleaner, re-encode estimate, subtitles, transcription
```

- **Storage:** MongoDB has the state that must not get lost (transfers, queue, sums per hoster, users, subscriptions, the subtitle and
  transcription queues, the languages heard in the videos, the subtitles to be put into them, whether a run of the missing subtitles is going on). It also
  has the caches of what takes long to find out again: `media_lookups` (TMDB/TVDB), `ffprobe_cache` and `subtitle_lookups`
  (`boat.core.StoredCache`: in memory, written in batches). `CACHE_DIR` only has their files of before, which are taken over once.
  The in-memory caches are listed with their TTLs in `boat.core.Caches`.
- **External processes:** `rclone`, `ffprobe`, `ffmpeg`, `ffsubsync` and MKVToolNix (`mkvpropedit`, `mkvextract`, `mkvmerge`).
- **Deployment:** a fat jar which stops itself when a newer release exists. The loop in `runBoat.sh` or the restart
  policy of Docker then starts the new one (the image runs `runBoat.sh --once`). `jobs.UpdateDownload` loads it with that
  script before boat ends, so the download isn't part of the outage.
- **Transcription clients:** [`clients/transcriber`](../clients/transcriber/README.md) (Python) run on other machines
  and take their work from `/boat/api/transcription`. They have a CI workflow of their own.

## Packages

By feature. A package only uses packages of a lower layer number, never of its own layer.
`PackageDependencyTest` checks this (`LAYERS`) and lists every allowed edge (`ALLOWED`): a new dependency fails it until
it is added there on purpose, one that is gone has to be removed.

| Layer | Package | What it has |
|---|---|---|
| 1 | `core` | settings (`BoatSettings`), `Caches`, `StoredCache`, `HttpHelper`, executors (`Workers`), `Expiring`, `Formatting` |
| 1 | `web.html` | the frame of every page, depends on nothing of boat |
| 2 | `releases` | the bitrate a quality needs (`VideoBitrates`, `QualityLevel`), which version is the best if it should be small (`SmallestFirst`), and release names: `ReleaseNames`, `ReleaseTags`, `MagnetUris`, `DubbedVersion`, and `MediathekLinks` |
| 3 | `media` | TMDB, TVDB, `MediaProxyService` with its cache and ranking |
| 3 | `search` | `TorrentSearchEngineService`, `TorrentRating`, `TorrentInfoService`, `SearchHit`, `CacheStateLookup` |
| 3 | `security` | users, login, `CrossSiteRequestFilter`, htpasswd |
| 4 | `search.engines` | one class per search engine |
| 4 | `mediathek` | `MediathekSearch` (what the public broadcasters have), `MediathekEpisodes` (which episodes of TVDB that is) |
| 4 | `library` | `RcloneClient`, `LibraryIndex` (listings and their refresh), `LibraryLayout` (folders), `RcloneUploader` |
| 4 | `transfer` | the saved `Transfer`, `TransferStatus`, `TransferLifecycle` |
| 5 | `hoster` | `MultifileHoster` and its implementations, `DirectLinkHoster` (the Mediathek, for links which need no hoster), `HosterGateway`, `HosterTransfer`, `HosterStatistics` |
| 5 | `rename` | `ContentRenamer`, the parsers of names, `DuplicateCleaner`, the rename run |
| 6 | `download` | `TransferSync`, `TransferCommands`, `DriveUploader`, `TransferCleanup`, `StalledTransfers` |
| 6 | `reencode` | what `ffprobe` read of the videos, the re-encode estimate, the missing subtitles |
| 7 | `queue` | `QueueEntry`, `QueueService`, `QueueProcessor`, `SeriesReleases` (which releases are of a season), `MovieYearSearch` (a movie whose releases have another year), `SeriesRanking` (which is the best) |
| 7 | `subtitles` | the subtitle providers, downloads, syncing, fit, transcription |
| 8 | `subscription` | subscriptions to seasons |
| 8 | `savings` | smaller releases of what the library has: `SmallerVersionsService` (the batches), `SmallerReleases` (the search), `Suggestions` (what is good enough) |
| 9 | `jobs` | `DownloadMonitor` (the schedule only), `ShutdownService`, `UpdateDownload` |
| 10 | `web.admin` | the admin pages |
| 11 | `web` | the other pages and the transcription api |
| 12 | `boat` | the start and the configuration of the application |

## Rules of the code

- **Pure logic is separate from the outside world.** The model is `rename`: mostly pure functions in `object`s, which
  reach the outside only through small interfaces (`VideoProbe`, `RuntimeLookup`, `EpisodeTable`), so they are tested
  without mocks.
- **Extension points are interfaces:** a new search engine implements `TorrentSearchEngine`, a new hoster
  `MultifileHoster`, a new subtitle service `SubtitleProvider`.
- **"Found nothing" is not "couldn't ask".** Results tell them apart (`SearchResult.couldSearch`), so an outage never
  drops a queue entry or caches an empty result.
- **The status of a transfer only changes through `TransferLifecycle`**, which has the table of allowed transitions.
- **Settings are read through the injected `BoatSettings`**, not from the properties directly.
- **rclone only runs through `RcloneClient`**, and the listings of the library belong to `LibraryIndex`.
- **Pages are built with kotlinx.html**, which escapes text and attributes, never from strings. `toString()` is plain
  text for the logs. Every script needs its hash in `SecurityConfiguration.CONTENT_SECURITY_POLICY`.
- **Jobs and threads** follow [ADR 0001](adr/0001-concurrency.md).
