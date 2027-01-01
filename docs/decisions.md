# Decisions and known limits

Why boat works the way it does where the code alone doesn't tell, and the limits which are accepted. Check here before
"fixing" one of them, and change the entry together with the behaviour. How the parts fit together is in
[architecture.md](architecture.md), the settings and features are in the [README](../README.md).

## Deployment

- The release jar is not signed: the checksum next to `boat.jar` protects against corrupted or tampered downloads, not
  against a compromised GitHub release. Accepted as is.
- A restart (`/boat/shutdown`, a new release found by the version check) waits until no transfer is uploading and no video
  is being written (`ShutdownGuard`), at most 60 min, and starts none of them meanwhile; after that it shuts down anyway,
  the upload or the video starts again after the restart. Every other end but a kill (a forced restart, the service manager)
  still waits up to 30 s for the short steps which must not be cut: a video taking the place of the old one.
- Before such a restart boat loads the next release with `runBoat.sh --download` (at most 5 min), a forced restart doesn't
  wait for that. The jar is put next to the running one and only takes its place after the end of boat: a JVM must not lose
  the jar it runs from. If GitHub can't be reached the jar which is there starts, also in the Docker image.
- `/boat/shutdown` and `/` stay unauthenticated (`permitAll`): the deployment/Docker setup restarts the app through
  `/boat/shutdown`. Don't secure it without changing the deployment first. Anyone who knows the endpoint can restart
  boat (a short outage, nothing is lost), it is not published anywhere, so this is accepted for now to keep deployments
  fast. If it becomes a problem: a token (`POST` + `X-Shutdown-Token` header, see PR #609) or restricting it
  in the reverse proxy to the deployment host.
- Transport: boat runs behind an nginx reverse proxy which terminates https, so boat itself serves plain http and
  nothing in the repository turns on TLS (no SSL bundle, no certbot setup beyond the README steps). The ports of the
  Docker image (8080 boat, 8081 and 8082 `rclone serve webdav`) must not be published without that proxy. The webdav of the
  image is read only (`--read-only`), so a htpasswd user can't change or delete the library through it.

## Security

- All other endpoints need a login. The admin pages need the role `ADMIN`, a user with the role `TRANSCRIBER`
  only gets the transcription api. Without users or without MongoDB nobody can log in, the first user is inserted by
  hand (README). A changed or removed user stays valid for up to 10 minutes (auth cache), users change 1-2 times a year.
- CSRF has no tokens: `CrossSiteRequestFilter` rejects requests the browser marks as `cross-site`/`same-site`
  (`Sec-Fetch-Site`), and `none` (typed urls, but also links handed over by native apps) for anything but GET/HEAD, so
  the endpoints changing state only take POST. Clients without the header (curl, scripts) still work.
- The Premiumize API key travels in query strings, its API requires it; it is redacted in logs. AllDebrid gets its key
  in the `Authorization` header, TorBox too, except its download links (`requestdl`), which take it as `token`
  parameter (redacted in logs).
- TLS is verified. Only torrent search sites fall back to an unverified connection (never hosters, TMDB/TVDB, GitHub or
  urls with an api key, the host name is still checked). rclone verifies unless `RCLONE_NO_CHECK_CERTIFICATE=true`.
  Accepted: someone on the network path of the server could make a verification fail and show a certificate of their
  own, and so feed fake results of a search site. Search results come from sites anyone can upload to anyway, the links
  from them are limited to the site's host and to public addresses, and many of these sites have broken certificates,
  which would stop working. If it becomes a problem: an allow-list of hosts (`UNVERIFIED_TLS_HOSTS`, see the closed
  PR #614) for the fallback, empty by default.

## Downloads and transfers

- Downloads: a transfer whose upload to the drive failed, or whose hoster returned no files, is retried
  `MAX_UPLOAD_TO_DRIVE_RETRIES` (2) times, then it is `UPLOAD_TO_DRIVE_FAILED` and the files stay on the hoster
  (restart on the progress page) for 7 days, then the cleanup removes the transfer together with its torrent at the hoster.
  The torrent is only deleted at the hoster after all files are uploaded. A transfer the hoster
  rejects (`SERVER_ERROR`) is sent again after 5, 10, 20, 40 and 80 minutes, then it is `ERROR` and the cleanup removes it.
  A transfer is only saved when the hoster reports a change, so `updated` is its last change: waiting uploads go by it (a
  failed one after the others), a download at the hoster without progress for 3 days (which no other hoster could take) is stalled and removed with its
  torrent, a finished one waits for traffic or space as long as it takes. A transfer waiting to be sent to a hoster
  (`ADDED`) is removed after 7 days, one whose torrent is gone from the hoster after a day; while a hoster lists no torrents at all (maybe a failure) its transfers are left alone.
  Torrents at the hoster without any transfer (e.g. added by hand) are never touched.
- A prioritized transfer (`Transfer.prioritized`, by an admin on the progress page) goes before the others wherever they wait
  for each other: for a slot at the hoster, for the upload and to be moved to another hoster. It keeps the priority until it is done, also
  after a failed upload (its retries are limited) or a restart. It interrupts nothing, and no traffic or space is kept free
  for it: while it waits for those, others which fit go on. Setting it leaves `updated` alone. The entries of the queue have no priority.
- A finished transfer its hoster has not enough traffic for is `WAITING_FOR_TRAFFIC`, one of unknown size only if none is
  left. The upload job (every 30 s) looks at them again and makes them `READY_TO_BE_DOWNLOADED` once there is enough; at
  TorBox that is an hour after a refusal at the earliest. A failed upload doesn't count as a retry if the hoster has no
  traffic left afterwards: that is why it failed, and it would otherwise be given up on before the traffic is back. A
  hoster which doesn't answer has no traffic either, so its transfers wait too.
- A transfer in `WAITING_FOR_TRAFFIC` is moved by the hourly cleanup to a hoster which has it cached and the traffic for it
  (`StalledTransfers.moveWaitingForTraffic`), in practice to TorBox, as AllDebrid doesn't tell what it has cached. It
  isn't moved to one which had to download it: finished files aren't given up for a download which might never end. A
  restart by hand does that (the user decided it), if the other hoster can start it now; otherwise the transfer keeps
  waiting. What the transfers at the other hoster still need of its traffic is taken off for both. The torrent at the
  old hoster is deleted once the transfer is saved.
- The hosters don't tell when a torrent is finished, so boat asks them every 5 s while they work on a transfer, else every
  30 s. Everything after that follows at once: the upload starts, a freed active slot goes to a waiting transfer, a
  transfer of the queue or a restarted one is sent to its hoster. Two pauses of 30 s are kept on purpose: a failed upload is
  tried again by the next upload job (not right away, a broken remote would use up the retries), and the queue searches one
  entry per pass, to go easy on the search engines.
- A torrent goes to a hoster which has it cached. At TorBox it goes there even if all active slots are taken: cached
  torrents don't count as active there (its changelog). Whether Premiumize takes them beyond its limit isn't known, so
  there they need a slot like the others.
- A torrent no hoster has cached goes to Premiumize while it has more than 100 GB of traffic left, then to TorBox, then
  to AllDebrid (`HosterGateway.selectHoster`), not to the one with the most traffic: a few slow torrents would block
  the 3 active slots of TorBox (Essential plan). One slot of TorBox always stays free of them, in case a cached one needs it.
- The traffic left at TorBox is its daily limit less the downloads its statistics show for the last 24 hours. TorBox
  names the limit (1.5 TiB) only when it refuses a download for it, and doesn't document when its day starts: if it isn't
  a rolling one, boat waits longer than needed. After such a refusal TorBox counts as without traffic for an hour, as its
  statistics may count less than the limit does. If they can't be read, the whole limit counts as left.
- A torrent without progress for 24 h, or which its hoster gave up on (AllDebrid does so soon without peers), is moved to
  the next hoster by the hourly cleanup, each hoster tries it once (`StalledTransfers`). 24 h because a single seeder
  may be offline for a part of the day. It is only moved if the other hoster can start it now, and starts there from
  zero. Which hoster gets a torrent can't be known before, so this is preferred to guessing better.
- The collection `hoster_statistics` only has sums per hoster (status page, admins), on purpose no history of transfers.
  Torrents known to be cached aren't counted. AllDebrid doesn't tell if it had one cached, so its numbers look better
  than they are; those it takes over from another hoster are the harder ones and are also counted apart.
- Transfers are versioned (`@Version`, optimistic locking): the status updates, the uploads and the progress page change them
  from different threads, a save based on an outdated read fails instead of overwriting the other change or bringing a
  deleted transfer back. Changes which must not get lost (the answer of the hoster to an add, a failed upload, the upload
  progress) are applied to the transfer as it is now and saved again; a status update of the hoster is just skipped, the
  next one comes a few seconds later. Transfers saved before the version existed get version 0 at the start.
- rclone `copyurl` skips a file which already exists with the size the hoster reports. The size doesn't prove identical
  content; a file of another size is replaced.

## Mediathek

- The programmes come from MediathekViewWeb, which lists all public broadcasters. Only plain mp4 files at the servers in
  `MediathekLinks` are taken. ORF, SRF and most of ARTE only have streams (m3u8), which `rclone copyurl` can't copy.
- The titles of TMDB are the English ones, the broadcasters use the German one, so that is asked for too (`germanTitles`). The title
  has to be the same, words around it aren't guessed. The year in it, if there is one, rules out remakes.
- One version of a title is enough, best in its original language (`originalLanguageOf`). If a programme is there in it ("(Englisch)"),
  the dubbed one isn't listed. A dubbed download is marked: `Title (2010) {id}.1080p.dub-de.mp4` (`DubbedVersion`). Not `.de`, that
  is how the German subtitles of the original are named. The queue and the subscriptions still look for the original then, and the
  duplicate cleaner deletes the dubbed version once a complete original is there, whatever its quality. Nothing else is marked:
  a dubbed torrent, or a title whose original language isn't known, is treated like an original.
- The hits are in one list with the torrents and count as cached and trusted ones (`MediathekHits`, `TorrentRating.bestFirst`), so they
  come before every torrent which isn't cached, as any cached one does. Four differences: a version known to be dubbed
  comes after the other cached ones and is only recommended if there is nothing else (the names of torrents don't tell it), they are never "far too small"
  (a broadcaster has no fakes, and the size of an HD file is an estimate), single episodes come after the packs in the search for
  a season (which hides the single episodes of the torrents), and those whose episode isn't known are last.
- It is picked by hand only. `MediathekSearch` is no `TorrentSearchEngine`, so the queue and the subscriptions never use it.
- The `Mediathek` hoster is a `DirectLinkHoster`: it gets the links it takes and no torrents, and its traffic and slots don't
  count for the queue. What it lists are boat's own transfers, there is nothing to delete at the broadcaster.
- The files are numbered like TVDB, for Plex, not like the broadcaster. Within a season of the broadcaster the episodes of TVDB go
  on without a gap, so its titles tell where the season starts (`MediathekEpisodes`). Nothing is guessed: without a
  certain episode the user has to enter it.
- The subtitles (EBU-TT-D) are converted to srt, the colours which tell the speakers apart are kept as font tags. Not ass: many Plex
  clients can't show it, the server would burn it into the picture, and boat reads only srt itself. A video whose subtitles
  can't be read or written is uploaded without them, it isn't downloaded again for them.
- Many programmes can only be downloaded from Germany, the server needs a German address for them.

## Library

- Library listings (`LibraryIndex`): the refresh (every 6 h, and the letters of an upload) lists 4 folders at a time and
  only replaces a listing once the new one is there, a folder which can't be listed keeps its last listing. A folder is
  listed only once at a time, the search, the queue and the refresh asking for it at the same time share that listing.
- Local library: if `RCLONEDIR` is an absolute local folder, the listings (search cache, admin pages) walk it with Java
  instead of starting rclone, with the same paths rclone would give (files and folders, symbolic links skipped) and
  the same timeout, in case the folder is a hanging network mount. Remotes (`name:path`) are still listed with rclone,
  and everything else (moves, deletes, uploads) still goes through rclone for both.
- *Browse library* and *Check for missing IDs* delete a folder with everything in it (`/deleteFolder`), after a confirmation
  which names it. The top folders (`Movies`, `Series-Shows`, `transfer`) and the letter folders have no button and are
  refused, so one click never takes more than a title. It is an `rclone purge`, so what the remote has as trash decides
  whether it can be undone.
- *Unwanted files* (`UnwantedFiles`) goes by a list of known types, a file of another type is never touched: it may be a video
  boat doesn't know or something still being written. `vob`, `iso` and archives are on it on purpose, although they can be
  the only copy of a title.
- The backup of the titles (`LibraryBackup`) has a line per series with its seasons, not its episodes: each season is queued on
  its own, as a season pack or else its episodes. It names the seasons also if the library has all of them: for a whole
  series the queue takes any torrent of it and is done, even if that is only one season. It lists the library itself instead of using `LibraryIndex`, whose listing may lack a
  folder which couldn't be listed or isn't a letter folder, and writes no file for an empty library, so a backup is never silently incomplete.
- The import of a backup lists the letter folders again before anything is queued and stops if one can't be listed: the
  queue drops what `LibraryIndex` still has, after a loss that would be every title until the next refresh. The missing
  entries are kept in the form of the preview, not on the server.

## Search

- The engines return up to `SEARCH_MAX_RESULTS_PER_ENGINE` results. Only Knaben, TorrentsCSV and YTS (`SearchPaging`,
  stopping at torrents without seeders) and EZTV are paged; Nyaa and LimeTorrents only give their first page, the best
  seeded torrents, as every further one takes too long.
- Filtering (explicit content, bad quality, no size or magnet) is in `TorrentSearchEngineService` before the cache and
  tracker lookups; the list is cut to the best 100 (`MAX_SEARCH_RESULTS`) only after the final rating and sorting.
- Filmed releases (cam, telesync, telecine, workprint, PreDVD) are dropped. Screeners, R5, PPVRip, HC and a cinema sound
  (LiNE/LD, MD) are only rated down, they might be all there is. Behind the year or resolution every tag counts, in front
  of it only if the search (the title) doesn't have the word: a search for a part of a title ("Spy" for "Spy Cam")
  doesn't find it. The short tags (`CAM`, `TS`, `TC`, `WP`, `MD`, ...) don't count for a series, the title of an episode
  can have them (only `.TS.` between dots does). `TC` next to a source like
  BluRay is the theatrical cut, and a `.ts` at the end is a file extension.
- A season search only adds "S02" to the search string of the engines. What they find is not filtered by season
  afterwards (that could drop good torrents with other names like "Staffel 2"), the rating prefers torrents which match
  the term. Only EZTV is asked by the IMDb id and filters by season itself. Another series with the same title can show up.
- A movie is searched with its year, without it a short title drowns in others. Only if no release fits, it is searched once more
  without the year (`MovieYearSearch`) and filtered: first the releases of a year at most one off or of another theatrical year of TMDB
  (3 years around its own), and only if there is none all which name the title. One search for all years, not one per year, each takes
  seconds. The queue only takes those of such a year which are called exactly like the movie; a release without a year is left out, it
  might be a remake. Accepted limits: another movie of the same title from the year before or after can't be told apart, and of a
  common title the engines may not return the right releases among the many. A search typed by hand is done as typed.
- The size is rated by the bitrate *high* quality needs for the resolution and codec (`TorrentRating.sizeRatingOf`, the figures of the
  re-encode estimate). More is no better, and from 1.5 times on it is rated down, so a remux comes behind a good encode, also
  one of a lower resolution. The length is assumed (2 hours, 45 minutes an episode), looking it up would slow the search down.
  The episodes of a season are only known if a hoster lists the files of a pack, without that no pack is too large.
- For a season or an episode of a series the rating doesn't decide, `SeriesRanking` does, in the queue and on the search page (which
  recommends its first one): at least *small* quality, at least 1080p, cached, then the smallest (`SmallestFirst`). The rating would take the highest
  bitrate. 1080p comes before cached and small on purpose, else the smallest would always be SD. The lengths are those of TVDB, else 45
  minutes. If nothing reaches *small*, the best rated is taken: a missing season in poor quality is better than none. Only TorBox
  lists the files of a pack, so whether another one is complete is unknown; it comes behind a proven one.
  A whole series without a season and movies still go by the rating.
- In the search for a season or an episode its releases are never cut from the list (`cutToTheBest`), the small ones would be the first to go.
- AllDebrid never counts as having a torrent cached: it has no cache check, and probing by uploading magnets ran into
  its limit of magnets and blocked the real uploads.
- Tracker stats are optional: `TorrentInfoService` only asks the first tracker of the list. Hashes it doesn't know get
  no seeders from it, asking a second tracker isn't worth the longer search.
- One scrape request asks for up to 40 torrents, split in halves only if the tracker refuses the url as too long
  (413/414). The tracker list is cached for a day, three built in trackers are used while it can't be loaded.

## Media lookup and renaming

- The entries of the media cache are refreshed one by one when asked for after their TTL (found 90 days, not found 7,
  `0` = forever). Failed lookups are never cached. There is no maximum of entries (about 2 KB each): one nobody
  asks for is dropped after twice its TTL. `MediaProxyService.refreshCache` refreshes all of them, it is only
  used by the manual `refreshLocalMediaProxyCache` test.
- The renamer skips files which already have a `{tmdb-…}`/`{tvdb-…}` id, so a file whose first name was imperfect is not
  corrected by a later run. The option of the rename run (`--check-renamed`, `skipFilesWithRemoteId = false`) checks
  them again. Only the language of the text is put into the name of a srt file which has an id but no language, that needs
  no lookup; the rest of its name stays.
- TVDB names some shows with their year ("Title (2021)"). Only the folder of the show has it, its episodes are named without
  (`LibraryPaths.withoutYearOfShow`), by a download as by the rename run. The files a download named with the year before are
  only corrected by `--check-renamed`; the duplicate check takes both names as the same, but not with another year than the folder's.
- The language of an srt file is read from its text (`SubtitleLanguageDetector`) only if neither a code in the name nor a
  name or folder which is nothing but a language ("Danish") tells it, and only in the library (the renaming, `SubtitleFlow`): an upload is
  named before its file is there. In doubt it stays unknown, a wrong language would be worse: the subtitle of a movie keeps
  its name then, the one of an episode is named like the episode, without a language. Any language word in the path is only
  taken for an episode and after the text, a title may have one.
- The detector also has the words of languages it never tells (`SubtitleWords.neighbours`, e.g. Croatian and Slovak): without them
  their texts would be taken for Bosnian or Czech. Related languages are compared by the words only one of them has, so a short
  text in Danish or Indonesian may stay unknown, and a Bosnian one often does, it hardly differs from Croatian and Serbian.
- A subtitle is named like the video of its movie or episode (`SubtitlePlacement`), even if its own name tells another
  resolution: players don't link it otherwise, and *Subtitle fit* finds those which don't fit. With several videos the
  one of its release, of its name or of its resolution is taken; if none stands out or the video has a subtitle in that
  language already, it keeps its own name. A download can't read the text: the subtitle of a movie without a language in
  its path is named like the movie without one.
- Of a transfer which is nearly one file (more than 90%) only that file is downloaded, and the subtitles which belong to it.
- The language a transcription client heard is kept by the hash the file had when its sound was handed out, not the one when the answer
  comes: the video may have been replaced meanwhile. The videos stay as they are, writing it into them is off by default (`TRANSCRIPTION_TAG_AUDIO`).
- A transcription client takes a language the video was queued for once it is heard with 25 %, even if another one is ahead, as long as
  that one stays below 80 %: whisper takes Japanese for Korean at times (59 % to 36 %). boat isn't sure of such a
  language and doesn't keep it. A video of mixed languages may get a poor subtitle in return.
- A video skipped with an unsure language is only listened to once more, and only when asked for (*Subtitle queues*): the same client
  would hear the same again. Unsure is also a language named but not kept in `SpokenLanguages`, the probability itself isn't stored.
- On a gpu the client transcribes up to 16 stretches of speech at once, as its free memory allows (`WHISPER_BATCH`), so none knows the text before it. faster-whisper
  doesn't check the text then, the client does and transcribes what repeats itself, is unlikely or was skipped (2 s of speech without text) again
  one by one. The stretches are cut at pauses, a long one if there is one late enough, and don't overlap: whisper writes the
  same words differently in two stretches, so the texts can't be put together reliably.
- If it is on, the language is written into the video (`AudioLanguageTag`) only if the client is 80 %
  sure and the track has none: a language the file has is never replaced, even if another one was heard. A mkv track
  without the language element counts as English (the default of Matroska), so it is left alone too. Other tags don't keep a video
  from being transcribed, they are wrong too often; only what a client heard does (`SpokenLanguages`).
- Writing it changes the hash of the video. The one of before is kept (`SpokenLanguageRecord`), the subtitle services are
  asked with it. Another program which hashes the file itself (a player, Bazarr) finds no hash match for it any more.
- Adding the missing subtitles (`SubtitleFlow`) takes the language the title was made in, but whisper can only write what
  is spoken: once a client heard another language, that one counts. Until then a dub may get a subtitle in the original
  language, if one is found. The tag of the audio isn't trusted to tell a dub, only to pick one of several tracks.
- The downloads queued before a run of `SubtitleFlow` stay, in their languages, and come first: the daily limit was meant
  for them. The transcription doesn't wait for them, it only gets what no service had.
- `SubtitleFlow` reads the language of the srt files without one in their name from their text as well, but only the
  renaming renames them, it has the preview. One which isn't clear still counts for every language.
- If neither TMDB nor TVDB tells the language of any title the run ends: English would be wrong for all others.
- The subtitles stay srt files for now (`SUBTITLE_EMBED` is off by default), putting them into the videos comes as the last step.
- A subtitle is put into its video by writing the whole container again (`SubtitleEmbedder`), a mkv or mp4 can't take one
  in place. The srt is written first and only deleted once the new file was checked. An avi becomes a mkv, players read no
  subtitle in an avi. What else is queued for the avi goes on with the mkv.
  The original hash is written into the new file before it takes the place of the old one, without it nothing is replaced. Only the srt files written since then are taken, not those which were in the library before.
- The subtitle work survives a kill at any point (`SubtitleEmbeddingRestartTest`): each step is noted in MongoDB before it is
  done, and the next start looks at the files to tell whether it was. A srt is noted before it is written (`isWritten`), a
  new video by its hash before it takes the place of the old one (`newHash`), a language heard until it is in the video (`toWrite`).
- A video is never edited in place, not even for the few bytes of a tag: a kill between two writes would leave a broken file, also on a
  file system like ZFS. It is always a new file which takes the place of the old one (`VideoReplacement`). To copy a video only
  once, its language waits for a subtitle which is on its way, and one whose audio has a language isn't copied only for the note.
- A run of `SubtitleFlow` starts again by itself after a restart, from the beginning: what it read and looked up is in the
  caches in MongoDB. At most 5 times, in case the run is what ends boat. One the admin stopped or which failed doesn't.
- On the search page movies which fit the query equally well are sorted by their number of ratings at TMDB
  (`MediaRanking.rankForSelection`), not by `popularity`: that changes daily and the results are cached for months. A better
  matching title always comes first. Series keep the order of the databases, TVDB's search tells no number of ratings. Results
  cached before the number was kept stay in the old order until they expire or the media cache is cleared.
- On the search page an article at the start makes no difference ("Kuvelo" and "The Kuvelo" fit equally well), and a title
  which only shares words like "the", "of" or "in" with the query is left out (`FILLER_WORDS`, English only: "die" is also a
  word of English titles). Exception: with a year in the query, the movies TMDB finds for a longer name (8 letters or more) are
  all listed after the matching ones, it also knows them by alternative titles.
- Two movies with the same title and year are both listed on the search page, their TMDB ids tell them apart.
- The renamer, the search list and the queue take the first result unattended and don't use any of these rules, of two such movies they only know the first.
- TVDB is preferred for a series TMDB and TVDB both know (same title and year), its seasons are numbered like the
  releases. `SeriesIdMigrator` (manual, `SeriesIdMigrationIntegrationTest`, test run first) moves shows renamed with a
  TMDB id to their TVDB id. It only moves a show if both count the same seasons and TMDB doesn't split the series into
  several, the others are listed as `UNSURE`: their episodes would need other season numbers.

## Duplicates

- How the better version is chosen is described in the [README](../README.md#duplicates-in-the-library) and, with every
  rule and limit, in the KDoc of `DuplicateCleaner`. When in doubt a group is `UNSURE` and not touched.
- The files are read with `ffprobe` because the names in the library often have no resolution or codec. More than 8
  threads (`DUPLICATE_PROBE_THREADS`) don't help on an rclone mount, the mount is the limit (about 5 files/s).
- *Keep the smallest good enough version* (`SpaceSaving`) is chosen per analysis and no setting: it deletes files of better
  quality, which must never happen by a default. What is good enough uses the bitrates of the re-encode estimate (`VideoBitrates`:
  HEVC 0.65 of H.264), the best quality still those of `CODEC_BITRATE_NEEDS` (0.55), so its decisions didn't change.
  *Very small* (0.7 of *small*) is there because many HEVC releases of episodes have about 2 Mbit/s at 1080p. The re-encode
  estimate doesn't offer it: a new encode at that bitrate would lose too much. It is never the default.
  The language of the audio is compared there, only to warn: a smaller version mostly comes from another release.
- Two episodes whose lengths match across releases are no shifted numbering if one release is longer by about the same (20 s
  and 25%) in both: a longer intro. Swapped episodes differ in opposite directions. By chance a real shift could look like this too, then the
  worse version of another episode is deleted; that is accepted, the preview shows it before.
- Undecided groups are solved per show, not one by one, but never all shows with one button: which answer is right depends on the show.
  The subtitles aren't moved then, the versions may have different contents.
- Not known to the best quality: the source (remux/web) and the language of the audio, so a German and an English version of an episode
  are duplicates. The bitrates of different codecs are only comparable roughly (`CODEC_BITRATE_NEEDS` is a rule of thumb).

## Smaller versions

- Potential first, not a full analysis: the listing gives the sizes at once, `ffprobe` reads about 5 files/s from a mount
  and a search takes seconds. The order looks at most 10 titles ahead (`READ_AHEAD`), so it is nearly the best one, not exactly.
- One search at a time with a pause, the search engines block who asks too often. A batch is counted in searches and
  only ends between titles, so a season searched by its episodes can go over it.
- A pack for at least half of the episodes is preferred to single ones, also if it lacks some: single episodes are many
  searches and downloads, and the rest is searched again once the files changed.
- What was downloaded is remembered over changes of the files (`SavingsRecord.requested`): both versions are there for a while, and if the
  cleanup keeps the old one the same release isn't suggested as new. Only a reset forgets it.
- "Couldn't ask" (engines, TVDB, `ffprobe`) is never kept as checked, and some of it in a row ends the batch.
- `TorrentSearchEngineService.searchOnly` leaves out the large releases before the list is cut to 100: the rating prefers
  a higher bitrate up to high quality, the small ones would be the ones which are cut.
- The bitrate of a release is a guess by its size, with 500 kbit/s for the sound. With several sound tracks the video has
  less, then the duplicate cleanup, which reads the file, can decide against it and keeps the old one.
- The default quality is *small*, for the movies as well, as a run has only one. The suggestions of a series are sorted like the queue
  takes them, the cached ones first.
- Codec against size is decided in one place for the queue, the suggestions and the duplicate cleanup (`SmallestFirst`): the smallest wins, a more
  efficient codec only if its file is at most 10% larger. A 20 GB AV1 file must not win against a 2 GB HEVC one.
- What was found with other options stays, as searching again takes days: it is listed apart by `SavingsRecord.optionsKey`. The options of
  the last run are stored, so the page and its link to the duplicates use the same rule after a restart.
- A download never replaces a file by itself (`QualityUpgrade.isSmaller`), unlike one for a better quality. If the upload
  can't tell whether the name is taken, it fails and is tried again. Nothing is queued again for it either: the queue
  would take a large release.

## Build and tests

- Tests: `./gradlew test` (and the CI build) only runs the offline tests. The ones that need the internet are tagged
  `@Tag("live")` and run with `./gradlew liveTest`, weekly and on request in `.github/workflows/live-tests.yml`. A broken
  search engine therefore only shows up there.
- Build scans were removed (Develocity plugin) for now.
