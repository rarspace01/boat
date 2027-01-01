# boat

the boat sails with wind

## Requirements

| What | For |
|---|---|
| Java 25 (JRE to run, JDK 25 to build; the Docker image is `eclipse-temurin:25-jre`) | boat itself |
| MongoDB | users, transfers (`MONGO_URI`) |
| [rclone](https://rclone.org) with a configured remote | the library (`RCLONEDIR`), uploads and listings; has to be in the `PATH` |
| A multifilehoster account (Premiumize, Alldebrid or TorBox) and its API key | downloads |
| TMDB and TVDB API keys | looking up titles, years and seasons |
| `curl` and `sha256sum` | `runBoat.sh` (updates and checks the jar) |
| [ffmpeg](https://ffmpeg.org) (`ffprobe`) in the `PATH` | only for finding duplicates in the library (`DuplicateCleaner`) and the re-encode estimate, the low quality videos and the missing subtitles of the admin panel, it reads the resolution, codec, audio and subtitle tracks and length of the videos. The Docker image has it. |
| `htpasswd` (`apache2-utils`) | optional, to create the password hash of the first user |
| `tmux` | optional, the Docker image serves the library with `rclone serve webdav` in it |
| certbot | optional, certificates for https |

## Setup

Copy `boat.default.cfg` to `boat.cfg` and modify values accordingly. Run `./runBoat.sh` to have an autoupdate of the
newest version. Before a restart boat loads the new jar while it still runs (`boat.jar.next`), and a jar which is up to
date isn't loaded again.

Settings are read from `boat.cfg` and can be overridden by environment variables. `boat.default.cfg` only lists them,
its dummy values are not used. In the code they are read through `boat.core.BoatSettings`, typed and injected. A
changed `boat.cfg` is used within a few seconds without a restart, except `MODE`, which is read once at the start:

| Setting | Default | |
|---|---|---|
| `MONGO_URI` | | **required**, boat doesn't start without it |
| `RCLONEDIR` | | **required**, the rclone path of the library, e.g. `remote:Library`, or an absolute local folder (e.g. `/mnt/library`), which boat then lists itself without rclone |
| `PREMIUMIZE_APIKEY`, `ALLDEBRID_APIKEY`, `TORBOX_APIKEY` | | at least one multifilehoster, a warning is logged if none is set. AllDebrid and TorBox are only used with a key; TorBox (key from torbox.app/settings) gets those it has cached. A torrent no hoster has cached goes to Premiumize while it has more than 100 GB of traffic left, then to TorBox, then to AllDebrid (each if it has a free active slot, one of TorBox stays free for cached ones). Without progress for 24 h it moves on to the next hoster. The free plan of TorBox counts as without traffic, a paid one has 1.5 TiB in 24 hours |
| `TMDB_APIKEY`, `TVDB_APIKEY` | | media lookup, a warning is logged if missing |
| `OPENSUBTITLES_APIKEY` | | an api key of [opensubtitles.com](https://www.opensubtitles.com/consumers), to look the videos without subtitles up by their hash (admin panel, *Missing subtitles*) |
| `OPENSUBTITLES_USER`, `OPENSUBTITLES_PASSWORD` | | the account of opensubtitles.com whose daily download limit the downloads of subtitles use (VIP: 1000 a day) |
| `SUBTITLE_PROVIDERS` | `bsplayer,subtis,subvault,subdl` | the other subtitle services asked for the languages OpenSubtitles has no hash match in (and on their own without `OPENSUBTITLES_APIKEY`), `none` turns them off; see [Videos without subtitles](#videos-without-subtitles) |
| `SUBDL_APIKEY` | | an api key of [SubDL](https://subdl.com) (free with an account), its subtitles are only looked up with it |
| `SUBTITLE_LANGUAGES` | `en` | the languages subtitles are looked up in, two or three letter codes separated by commas, e.g. `en,de` |
| `SUBTITLE_SYNC_MIN_FIT_PERCENT` | `50` | how well (0–100, beyond chance) a subtitle found by id has to lie on the speech of its video after syncing to be kept |
| `TRANSCRIPTION_MAX_EXTRACTIONS` | `3` | how many videos (1 to 16) boat extracts the sound of at once for the transcription clients, each reads its whole video from the library |
| `TRANSCRIPTION_TAG_AUDIO` | `false` | `true` writes the language a transcription client heard into the first audio track of a mkv or mp4 which has none (a copy of the video takes its place), else it is only kept in MongoDB; see [Transcribing with faster-whisper](#transcribing-with-faster-whisper) |
| `SUBTITLE_EMBED` | `false` | `true` puts the subtitles boat downloads or transcribes into their videos (an avi becomes a mkv) and deletes the file next to them, else they stay files; see [Adding the missing subtitles](#adding-the-missing-subtitles) |
| `MODE` | `BOTH` | `SEARCH`, `DOWNLOAD` or `BOTH` |
| `CACHE_DIR` | working directory | where the caches were kept before they were in MongoDB: a `mediaProxyCache` (TMDB/TVDB), `reencodeProbeCache.json` (`ffprobe`) or `subtitleLookupCache.json` there is taken over once and renamed to `….migrated`, nothing else is written there; the Docker image sets it to its volume `/home/boatuser/data` |
| `MEDIA_CACHE_TTL_DAYS` | `90` | how long TMDB/TVDB results are cached, `0` keeps them forever (e.g. for local rename test runs) |
| `MEDIA_CACHE_NOT_FOUND_TTL_DAYS` | `7` | same for searches without a result |
| `SEARCH_MAX_RESULTS_PER_ENGINE` | `500` | how many results a search engine is asked for (paged where the engine has pages); the search itself shows the best 100 after filtering and sorting |
| `BOAT_UPDATE_SCRIPT` | set by `runBoat.sh` | the script boat calls with `--download` before a restart to load the next release, nothing to set by hand; without it the jar isn't loaded ahead |
| `HTPASSWD_FILE` | `~/tmp/htpasswd` | where the users are written for a reverse proxy, in the home of the user boat runs as (not in `/tmp`, where other users of the machine could link or create the file); only written when the users changed |
| `ALLOW_PRIVATE_URLS` | `false` | allow local addresses in urls from search sites and their redirects |
| `RCLONE_NO_CHECK_CERTIFICATE` | `false` | pass `--no-check-certificate` to rclone |
| `DUPLICATE_BETTER_CODEC_MARGIN_PERCENT` | `20` | duplicates of the same resolution: the head start (in %) of the better codec per generation against a version with a higher quality bitrate, `0` = none |
| `DUPLICATE_CODEC_WEIGHT_PERCENT` | `100` | duplicates of the same resolution: how much the efficiency of the codec counts against the bitrate, `100` fully, `0` only the plain bitrate |
| `DUPLICATE_PROBE_THREADS` | `8` | duplicates, the re-encode estimate and the missing subtitles: how many files `ffprobe` reads at once (1 to 64), the rclone mount of a library is the limit above about 8 |

install certbot & generate certificates
```
sudo apt install certbot
sudo certbot certonly -d YOUR_DOMAIN
# renew with
certbot renew
sudo cp /etc/letsencrypt/live/YOUR_DOMAIN/privkey.pem /home/downloads/privkey.pem
sudo cp /etc/letsencrypt/live/YOUR_DOMAIN/fullchain.pem /home/downloads/fullchain.pem
# only the user boat runs as may read the private key
sudo chown YOUR_BOAT_USER: /home/downloads/privkey.pem /home/downloads/fullchain.pem
sudo chmod 600 /home/downloads/privkey.pem
sudo chmod 644 /home/downloads/fullchain.pem
```

## HTTPS

boat logs in with HTTP Basic auth, the password goes with every request, so boat must only be reachable via https.
Without settings it serves plain http on port 8080. Either:

- a reverse proxy with https in front of boat, then boat only listens locally: `SERVER_ADDRESS=127.0.0.1`, or
- boat serves https itself with the certificates from above, these are Spring Boot settings and go into the
  environment of boat (not into `boat.cfg`), a renewed certificate is picked up without a restart:

```
export SERVER_PORT=8443
export SERVER_SSL_BUNDLE=boat
export SPRING_SSL_BUNDLE_PEM_BOAT_KEYSTORE_CERTIFICATE=file:/path/to/fullchain.pem
export SPRING_SSL_BUNDLE_PEM_BOAT_KEYSTORE_PRIVATEKEY=file:/path/to/privkey.pem
export SPRING_SSL_BUNDLE_PEM_BOAT_RELOADONUPDATE=true
```

The Docker image serves the library with `rclone serve webdav` on port 8081, read only and as plain http as well:
publish that port only behind a proxy with https.

## Users

All endpoints except `/` and `/boat/shutdown` need a login (HTTP Basic auth), the users are stored in the
`user` collection of the `boat` database in the MongoDB from `MONGO_URI`. Without a user nobody can log in, so the
first user has to be inserted by hand.

Create the password hash (bcrypt, prefixed with `{bcrypt}` so Spring Security knows the encoding):

```
echo "{bcrypt}$(htpasswd -bnBC 10 "" 'YOUR_PASSWORD' | tr -d ':\n')"
```

`htpasswd` is part of `apache2-utils` (`sudo apt install apache2-utils`). Any bcrypt generator works, the stored
value has to look like `{bcrypt}$2y$10$...` (`$2a$` and `$2b$` work as well).

Insert the user, e.g. with `mongosh "$MONGO_URI"`:

```
use boat
db.user.insertOne({
  "username": "YOUR_USERNAME",
  "password": "{bcrypt}$2y$10$REPLACE_WITH_THE_HASH_FROM_ABOVE",
  "roles": ["USER"]
})
```

or as a document for MongoDB Compass / Atlas:

```json
{
  "username": "YOUR_USERNAME",
  "password": "{bcrypt}$2y$10$REPLACE_WITH_THE_HASH_FROM_ABOVE",
  "roles": ["USER"]
}
```

After 20 failed logins from one address within 10 minutes no more passwords are checked from there until the 10
minutes are over (logins boat already knows still work). Behind a reverse proxy in the local network boat takes the
address of the client from `X-Forwarded-For`, so others behind the same proxy aren't locked out.

Changing the password works the same way, update the `password` field with a new hash. Logins are cached for 10
minutes, so a changed or removed user is locked out after that at the latest (restart boat to apply it right away). Users with a `{bcrypt}` password are also written to `~/tmp/htpasswd` every minute, for a
reverse proxy in front of boat.

## TLS

Certificates are verified for all connections. Only torrent search sites with a broken certificate are retried
without verification, calls to the multifilehosters, TMDB, TVDB, GitHub and every url with an api key never are.
rclone verifies certificates as well, set `RCLONE_NO_CHECK_CERTIFICATE=true` in `boat.cfg` (or as environment
variable) to pass `--no-check-certificate`, e.g. for a webdav remote with a self-signed certificate.

## Pages

Every page is a single request without stylesheets, fonts or script files to fetch, compressed a few KB, so it loads
on a slow mobile connection, and it follows the light or dark mode of the device. The header links the sections:

- *Search* (`/boat/search`): a movie or series, then its releases, the best first and the recommended one marked. A
  season pack whose files miss aired episodes is flagged and, on the search for a season, rated down. Releases filmed
  in a cinema (cam, telesync) are left out, screeners come after the real releases. A download leads to the progress
  page.
- *List* (`/boat/searchList`): many titles at once, see below.
- *Progress* (`/boat/progress`): the transfers of all users with a button to restart or delete each (not while it is
  uploaded), the queue and the subscriptions. The transfers are grouped by their step: uploading to the library (the
  running upload, then those ready for it, oldest first), waiting for traffic at the hoster (they go on by themselves
  once it has enough again, or move within an hour to a hoster with traffic which has them cached; a restart moves them
  right away, also to one which has to download them first), downloading at the hoster, waiting for a hoster, and failed or
  removed. While something is uploading, downloading or waiting the transfers and the queue
  update themselves every 10 seconds (only loaded if they changed) and the page every 30 seconds. Admins also see the
  hoster of a transfer and, under "debug", its ids, the last message of the hoster and a button to prioritize it: it
  gets the next free slot at its hoster and is the next upload. What is running already goes on.
- *Status* (`/boat/status`): the version, the library, the search cache, the search engines, the traffic left at the
  hosters and the caches, for every user. Admins also see the hosters by name, the torrents at them and how
  many of the torrents a hoster didn't have cached it finished, stalled on or gave up on.
  `/boat/admin/status` redirects there.
- *Admin* (`/boat/admin`, admins only): the users, clearing the media cache, a restart (after a running upload, or
  forced) and the tools for the library, the hosters and blocked releases.

## Search list and queue

The search list takes up to 100 titles (admins: 1000), one per line, optionally with the year. It shows the movie or series of every
line while it looks them up, only the selected ones are queued. A series can be followed by a season (`Title S02` or
`Title Season 2`), then only releases which name that one season are taken, and only the files of that season count as
already downloaded. A title has to match, lines without a match are listed and not queued. The
queue job drops an entry without such a match instead of searching torrents for its text. An entry is only dropped
when TMDB/TVDB or the search engines really answered: if they can't be asked (no engine answers, the APIs are down) it
stays in the queue, the next entries go first and it is tried again after 15 minutes. Entries can be removed one
by one or all at once on the progress page (`/boat/progress`), which lists the next 200.

If a movie isn't found with its year, the search page and the queue search it once more without the year and take the releases of a year
at most one off, or of another year it was in the theaters (TMDB). If there is none, the search page shows all releases of the title.
It says so above the results. The queue only takes releases of such a year with exactly the title of the movie.

Of a season (or an episode) the queue takes the smallest complete release which is good enough, the search page recommends the same one:
its size gives at least the bitrate of *small* (see the table of the [duplicates](#duplicates-in-the-library)), it has 1080p or more if there is one,
a cached one comes before the others, then one known to be complete, and then the smallest. Of those at most 10% larger the better codec
wins (AV1 before H.265 before H.264). If none is good enough, the best
rated one is taken. Movies, and a series without a season, go by the rating.

## Mediathek

Among the releases of a selected movie or series the search lists what the German public broadcasters (ARD, ZDF, the regional
ones, 3sat, KiKA, ...) have of it, rated and sorted like a cached torrent. A dubbed
version comes after the other cached releases and is only recommended if there is nothing else. In the search for a season their single episodes
come after the season packs. The programmes are from [MediathekViewWeb](https://mediathekviewweb.de). *Download* uploads the file straight
from the broadcaster to the library, without a multifilehoster and its traffic. The subtitles of the broadcaster are
converted to srt and put next to the video, with the colours of the speakers as far as the player shows them.

Broadcasters number their episodes differently from TVDB. boat works out the episode of TVDB from the titles and names the file
like it. If it isn't sure, it says so and the episode has to be entered (`S01E05`, the field suggests those of TVDB). Versions
with audio description or sign language and trailers are left out, as are programmes which are only there as a stream (ORF, SRF, most of ARTE).
A programme is listed in its original language if the broadcaster has it, else in German. A German version of a foreign title gets
`.dub-de` in its file name: the queue and the subscriptions still look for the original, and the duplicate cleaner deletes the dubbed
version once the original is there.
The queue and the subscriptions don't use the Mediatheken. Many programmes can only be downloaded with a German address.

## Subscriptions to seasons

The page of a season of a series (the `S2` link of a search result) has a *Subscribe* link. It opens a page which
shows what the season has (episodes listed by TVDB, aired, in the library) and which episodes would be queued, only its
button subscribes. Every 3 hours, and right after subscribing, the aired episodes which the library doesn't have and no
transfer downloads are queued; with nothing of the season yet the season is queued, so a season pack is taken if there
is one. An episode the queue finds no torrent for leaves the queue as usual and is queued again by the next check, so it
is downloaded as soon as a torrent shows up. The checks run where the queue runs and wait until the library is read.

A subscription ends by itself when every episode of the season is in the library and no more will come (a later season
is listed, or the last episode aired 30 days ago). It gives up 90 days after the last episode aired if episodes are
still missing then. The progress page lists the subscriptions with what their last check found and a button to stop each;
episodes it already queued stay in the queue.

## Duplicates in the library

*Check for duplicates* in the admin panel finds them if `RCLONEDIR` is a local folder (e.g. a mounted library) and
`ffprobe` is there: *Analyse for cleanup* shows which version of each clear case would be kept, and deletes the others
of the ticked ones after a confirmation.

`boat.rename.DuplicateCleaner` finds the same movie or episode more than once in the renamed library (same
`{tmdb-…}`/`{tvdb-…}` id, same season and episode) and deletes the worse versions. It needs `ffprobe` (see
requirements): a version marked as dubbed (`.dub-de`, see [Mediathek](#mediathek)) loses against a complete one without the mark. Then the version with the higher resolution wins. At the same resolution the version with the higher quality
bitrate wins: its bitrate divided by what its codec needs for the same picture quality compared with H.264 (HEVC about
55%, AV1 45%, VP9 60%, xvid/DivX 190%, MPEG-2 230%, ...), so a HEVC file with 2.2 Mbit/s is worth an H.264 file with
4 Mbit/s. The values are rules of thumb (`DuplicateCleaner.CODEC_BITRATE_NEEDS`). The better codec has a head start of 20%
per generation (modern: AV1/HEVC/VP9, H.264 class, older): it stays against an H.264 file with up to 20% more quality
bitrate, above that the higher bitrate wins. `DUPLICATE_BETTER_CODEC_MARGIN_PERCENT` changes the 20 (`0` = none),
`DUPLICATE_CODEC_WEIGHT_PERCENT` says how much the efficiency of the codec counts at all (`100` fully, `0` only the
plain bitrate, the most material for a later re-encode). A file which can't be read is broken and a version shorter than half of the longest one is incomplete, both are deleted when a complete version exists. If versions differ in length, the runtime of TMDB/TVDB (needs the API keys) decides which ones are the whole episode or movie (15% shorter to 30% longer than it); shorter ones are deleted, a longer one (several episodes in one file) leaves the group undecided. If all are shorter than that (the runtime often counts the ads), a version shorter than 80% of the longest one is incomplete. Without a runtime, versions which are not equally long (more than 5%) or can't be read otherwise are left alone and listed as
`UNSURE`. In a group left undecided because of the lengths, the versions which are equally long among each other (1%)
are still the same content: the worse of them are deleted, the others stay undecided. Episodes whose file names carry
different titles may not be the same episode and are left alone too; spellings, a country behind the title (`US`), an
abbreviation (`DS9`), the year of the show folder, words in front of the title of the show (the creator or the franchise) and a number from 5 on left
out at the end of it (a lower one may be a sequel) don't count as different. The subtitles of a deleted version move to the version which stays, unless it has one of the same language
and kind (`en` and `eng` are the same, forced and SDH subtitles are others), then they are deleted with it.

*Keep* chooses the rule of the next analysis. *The best quality* is the one above. The others save space: of the versions
which are good enough the smallest is kept (one up to 10% larger if its quality is better), for the series only or for the
movies as well. Good enough is the chosen resolution (1080p unless changed) with the bitrate the picture and codec need
for the chosen quality. At *balanced* that is for the video alone, without its sound (*small* takes a third off, *high* adds a third,
*very small* is 70% of *small*: 2.8 Mbit/s for H.264 and 1.8 for HEVC at 1080p):

| | H.264 | HEVC | AV1 |
|---|---|---|---|
| 720p | 3.3 Mbit/s | 2.1 | 1.6 |
| 1080p | 6.0 | 3.9 | 3.0 |
| 2160p | 17.0 | 11.0 | 8.5 |

*Any* needs no bitrate at all, only the resolution: the smallest file is kept, however bad it looks. Of those which are at most
10% larger the most efficient codec wins (AV1 before HEVC before VP9 before H.264 before the older ones).

So a good 1080p version wins against a 4K one, its HDR is lost. If no version is good enough the best quality is kept.
The preview marks every version below the chosen quality with its bitrate and the one it needs. Where no quality counts (*the best
quality*, or the movies if only the series are decided by it) it is compared with *small*.
Everything else stays as described: dubbed versions, broken and incomplete files, different lengths. It decides all duplicates, also
those kept on purpose, look at the preview. A group whose smaller version lacks a language of the sound (or doesn't tell it) has a warning and isn't ticked.
*Select all* above the list ticks these too.

What isn't decided is listed by movie or show, with a button for each way to solve it for all of its episodes at once:
delete the versions longer than the official runtime, the shorter or the longer ones, the files of one of the titles, or the
worse versions although the episode numbers looked shifted. The number of the button is at the files it deletes. Subtitles are deleted with
their version. A file in a folder of extras (`Featurettes`, `Extras`, `Deleted Scenes`, ...) is no version of an episode.

The analysis also shows videos with more than one subtitle of the same language, and subtitles of another
release than the ones which are there. If two srt files of the same language have the same text and timing (the byte
order mark, line ends and blanks at them don't count), *Delete the identical subtitles* deletes one of them after a
confirmation. The subtitles of another release have buttons for all of them at once: delete those whose video has another one of
the same language, and name the others like their video, so the players show them (their timing may be off), or delete them. A name which is
taken is never overwritten. Every subtitle also has its own delete button.

After a deletion the page shows how many files were deleted and how much space that freed, and the total since the analysis if
there was more than one. Only what was really deleted counts, not the files deleted one by one with 🗑.

Start with a test run: the manual tests in `DuplicateCleanerIntegrationTest` (remove the `@Disabled`) write
`duplicates.log` and delete nothing. The first line of the log tells how fast `ffprobe` was (files per second, average,
median, 95th percentile and maximum per file). Look at the log, then run `deleteDuplicateMovies` or
`deleteDuplicateSeries`.

## Browsing the library

*Browse library* in the admin panel shows the folders and files of `RCLONEDIR`. 🗑 deletes a file, or a folder with everything
in it, after a confirmation; whether that can be undone depends on the trash of the remote. The top folders and the letter
folders can't be deleted. 🔍 identifies a file again and offers to rename it.

## Unwanted files

*Unwanted files* in the admin panel lists every file among the movies and series which are neither videos nor subtitles, by
their type: what is left of discs (`clpi`, `mpls`, `bdmv`, `ifo`, `vob`, ...) and of their copy protection (`cer`, `tbl`, `lst`, `cci`, ...), images, `nfo` and other texts, archives and disc
images, leftovers of downloads. The button deletes all files of the ticked types after a confirmation, also those of a
disc or an archive which is the only copy of a movie: untick `vob`, `iso`, `rar` or `zip` to keep them. Files of unknown types are neither listed nor
deleted. The page shows each file as it is deleted, closing it stops the deletion. *Empty folders* removes the
folders which are left.

## Low quality videos again in better quality

*Low quality videos* in the admin panel lists the movies and episodes the library only has below 1080p, if `RCLONEDIR`
is a local folder (e.g. a mounted library) and `ffprobe` is there. The resolution is the one of the video, not of the
file name (a cropped 1920x800 is 1080p), and of several versions the best one counts. The videos are read by the same
run as the re-encode estimate, a file read before is only read again if it changed; it can look at only the movies or
only the series. When it is done the movies are selected and the series are not, as all series at once would be a lot to
download (the links above the list select the series, all or none). The links after *Show* limit the list to what is
only there below 720p, 576p, 480p or 360p, e.g. to select everything below 480p first. The links after *Download in*
choose the quality: 1080p or better (the default), or 720p, which takes a better release only if none of 720p can be
downloaded. With 720p only what is below 720p is listed. *Queue the selected in …* queues them. A season whose episodes
in the library are all below 1080p, or below the chosen limit, (at least two) is one entry for a season pack, which also
brings the episodes the library doesn't have; without a pack its episodes are queued one by one.

For these entries the queue takes only releases whose name says the chosen quality or more, no AI upscales, although the
library has the title. If there is none, the entry leaves the queue and the library stays as it is. An episode or
a whole season is looked for first: a better release of it is taken before the episode out of a season pack in 720p, or
the season as single episodes in 720p. Of a season pack taken for single episodes only these (and missing ones) are
downloaded. The old files stay next to the new ones: *Check for duplicates* deletes the worse versions. Videos without a
TMDB/TVDB id in their path and specials are listed, but can't be queued.

## Smaller versions to save space

*Smaller versions* in the admin panel searches the torrents for smaller releases of what the library has, if `RCLONEDIR`
is a local folder and `ffprobe` is there. It looks at movies and/or series with a TMDB/TVDB id, whose video has at least
1080p or 4K. To choose are the least resolution of the smaller version (720p, 1080p, 4K), its quality (*any*, *very small*, *small*,
*balanced*, *high*, as in the duplicates), how much it has to save at least, and how many searches a batch has.

A large library would take days, so it works in batches: the largest movies and seasons are read first, and what can save
the most is searched first. The results are shown while it runs. The next batch goes on where the last one ended, also
after a restart. What was checked is searched again after 30 days, if its files change, or with other values. A season
is searched as a pack, only without one for at least half of the episodes they are searched one by one. Titles which are there more than
once are left out until *Check for duplicates* has cleaned them up.

A release is suggested if its name tells the resolution, if it is smaller by the chosen part, and if its size gives
enough bitrate for the length TMDB/TVDB tell (else the one of the file). Its codec counts: HEVC needs less than H.264, a
name without a codec counts as H.264. With *any* everything from 0.5 Mbit/s on is enough. The biggest saving comes first, of about the same size (10%) AV1 before H.265 before H.264, of a series the cached releases before the others; a release with a ⚠ (another year, a pack without
some of the episodes) last. A 4K version can be replaced by 1080p, HDR is lost then. The page doesn't tell which files
have HDR, nor the language of a release: look at the name before you download it.

*Download* adds a release like any other. The old file stays, also if both would have the same name (the new one gets
`.dup1` then). When it is there, the link to *Check for duplicates* opens it with the same rule, which keeps the smallest
good enough version. Of a pack only the episodes it replaces are downloaded.

The values of the last search are kept, also after a restart. What was found with other values and isn't checked with the
new ones yet is in lists of their own below, which name the values and have a link to *Check for duplicates* with that rule.

Movies and season packs are listed first, seasons with only single episodes are in a list to open below. What was
downloaded leaves the list for *already downloaded*, of a season without a pack only the downloaded episodes. From there it
can be downloaded again if it failed. *Hide* takes a title off the list and out of the next searches until *Show again*.
*Reset the search* forgets what was found, checked and downloaded, so the next batch starts from the beginning. Hidden titles
stay hidden, no files are deleted.

## Backup of the titles

*Backup* in the admin panel reads the library and then offers a text file (`boat-library-<date>.txt`) as download, with the titles of the library, to be able to
queue them again if the library is lost. Every movie is one line, and every series with the seasons the library has at
least one episode of:

```
Movie | {tmdb-1} | Title (2020)
Series | {tvdb-2} | S01-S03, S05 | Title
Series | {tvdb-3} | all | Title
```

`all` is a series none of whose files tells a season. Movies and series without a TMDB/TVDB id in their path are left out,
and so are specials next to regular seasons and extras, which the queue can't search. If the library can't be listed
completely there is an error instead of a file with gaps. Keep
the file somewhere else than in the library.

*Import a backup* on the same page takes the file (at most 20 MB, about 300000 lines; nginx
in front of boat only lets 1 MB through by default, set `client_max_body_size 20m;` there for a bigger one). It lists the library again first, so
titles deleted a moment ago count as missing, and then shows how many movies and seasons are missing, are there already or
are queued or downloading. Nothing is queued before one of the buttons is pressed: everything missing, only the movies or only
the series. To leave out single titles delete their lines from the file, or a season from its line. A season comes back as a whole, also if the library only had
some of its episodes. The queue drops a title it finds no torrent for: import the same file again later, only what is still
missing is queued. A season with at least one episode in the library counts as there, *Missing episodes* finds the rest.

## Renaming the library again

*Rename run* in the admin panel identifies the movies and series of the library again, like the renaming of new
downloads does, if `RCLONEDIR` is a local folder (e.g. a mounted library). *Preview* only lists what would be renamed,
what can't be renamed because the target exists and what nothing was found for. The page shows every file as soon as
it is found, with how many files were checked and the folder it is in; the button which renames comes when it's done. By default the files which already
carry a TMDB or TVDB id are left out; tick *also check the files which already have an id* to check them too, e.g. to
clean up odd names (slower, one lookup per show or movie). Tick *also sort the downloads in transfer* to identify the
downloads in `transfer` as well (the ones boat couldn't tell apart as movie or series) and move them into the movies
and series. Without a movies or series folder to tell them apart, more of them are guessed wrong, so check the preview;
files which aren't videos or subtitles (software, music, unfinished uploads) stay where they are. After a confirmation, only the ticked files are moved to
the targets shown. Nothing is overwritten, and the folders the run empties are removed.

Subtitles are put next to their movie or episode, also those of a `Subs` folder, with their language in the name
(`Movie.en.srt`, `Show.S01E01.en.srt`) and otherwise named exactly like the video (`Show.S01E01.1080p.en.srt`), as Plex
only links the two then; the subtitles of a download are put there right away. If the name has no language code, a file or folder named like a language tells it
(`2_English.srt`, `Danish/Show.S01E01.idx`), and else the text of an srt file: Afrikaans, Arabic,
Bosnian, Catalan, Chinese, Czech, Danish, Dutch, English, Estonian, Finnish, French, German, Greek, Hebrew, Hindi, Hungarian,
Icelandic, Indonesian, Irish, Italian, Japanese, Kannada, Korean, Latvian, Macedonian, Malayalam, Norwegian, Persian, Polish,
Portuguese, Romanian, Russian, Serbian, Spanish, Swedish, Tagalog, Tamil, Telugu, Thai, Tibetan, Turkish, Ukrainian and Zulu
are known. A srt file which has an id but no
language in its name is in the preview as well, without the tick: only the language is added to its name. If the language stays unknown (another one, two of them or hardly
any text), the subtitle of a movie keeps its name and the one of an episode is named without a language. *Reidentify* in the
file browser does the same.

The same run works from the command line, without the preview: it moves every file it identifies right away and prints
each move, collision and file nothing was found for as it goes, with how many files were checked and, while nothing
happens, the folder it is in.

```
java -jar boat.jar --rename-run=~/media [--check-renamed] [--include-transfer] [--dry-run]
```

`--check-renamed` checks the files which already carry a TMDB or TVDB id as well, `--include-transfer` the downloads in
`transfer` too (run it with `--dry-run` first, there is no preview to untick wrong guesses), `--dry-run` only prints
what would be moved. Start it with the same `boat.cfg` as the server: it reuses the cached TMDB/TVDB lookups
in MongoDB and says how many it found. It may run next to the server, it starts no web server and no
downloads or uploads; its log goes to `boat-rename-run.log`. The exit code is 0 if it went through, 1 if a move or the
run failed. The server keeps listing the old names until its file cache is refreshed.

Parts or sequels of a show which a release numbered from season 1 on ("Bogabo Part II.S01E15") go to the season of
TVDB/TMDB which is named after them ("PART2"): the words of the title which aren't in the name of the show have to be
all in the name of exactly one season. The names of the seasons are only looked up for such titles. To fix a show
which is already in the library, tick *also check the files which already have an id*.

## Adding the missing subtitles

*Add missing subtitles* in the admin panel gives every movie and episode a subtitle in its own language, with one button:

1. It reads the videos with `ffprobe` (those read before only if they changed) and asks TMDB or TVDB, by the
   `{tmdb-…}`/`{tvdb-…}` in the name of the folder or file, which language each title was made in. That is kept in the media cache. A title
   without an id or a language takes English.
2. A video has its subtitle if there is one in that language in it or next to it; image subtitles and those without a
   language count, forced ones don't. The language of a srt file without one in its name is
   read from its text, if that is clear: a German `Movie.srt` doesn't count for a Japanese title. It keeps its name, the
   [renaming](#renaming-the-library-again) puts the language into it.
3. The others are looked up in that language, by the hash of the file and by the id of the title. A hash match is
   downloaded as it is, one found by id is synced with ffsubsync and only kept if it fits
   (see [Videos without subtitles](#videos-without-subtitles)).
4. What wasn't found or didn't fit is [transcribed](#transcribing-with-faster-whisper). Of several audio tracks the one
   tagged with the original language is listened to, else the first.
5. A file which turns out to speak another language (a dub) gets a subtitle in that one: it is looked up again in it, and
   transcribed if there is none.

Downloads which are queued already stay in the queue and come first, a video queued in its own language isn't looked up again. A
second run is quick, it takes from the caches what they have: what `ffprobe` read, the languages of the titles, the hashes and
the lookups (asked again after 30 days, after 7 if nothing was found). A lookup in another language only asks for that one, and
stays valid when boat itself changes the video.

A video whose lookup got no answer isn't transcribed, start it again later for those. It only runs when started; one which was going on
when boat was restarted goes on by itself a few minutes later. `SUBTITLE_LANGUAGES`
doesn't matter for it, that is for the subtitles in other languages of the next section.

The subtitles are written as srt files next to the videos. With `SUBTITLE_EMBED=true` those boat writes from then on, also those of the next sections, are put into
the videos afterwards, one at a time: a mkv with `mkvmerge` (of [MKVToolNix](https://mkvtoolnix.download)), a mp4 with `ffmpeg`, an avi becomes a mkv. Nothing is encoded again,
but the whole video is written once more next to the old one, so there has to be space for it. It only takes the
place of the old one after it was read back with all its tracks and chapters and its length; then the srt is deleted. If
anything is wrong, the video and the srt stay as they were and the page tells why. A hard link to the video keeps the old file.
A restart of boat waits for the video being written, the others follow after it.

Whenever boat writes a video (`SUBTITLE_EMBED` or `TRANSCRIPTION_TAG_AUDIO`), it also writes into it which language whisper heard, the model, and the hash and size the file had before, as the tag
`BOAT` of a mkv and (only along with a subtitle) into the comment of a mp4: `boat: spoken=ja; by=whisper large-v3-turbo; osdb=…; size=…`. So OpenSubtitles can
still be asked by the hash, even without boat's database.

## Videos without subtitles

*Missing subtitles* in the admin panel lists the series (and, if asked, the movies) whose videos have no subtitles, in
any language or in the one chosen. A video has subtitles if `ffprobe` finds a subtitle track in it or a subtitle file of
the same name is next to it ("Video.mkv" and "Video.en.srt", also in a `Subs` folder), the files Plex and VLC use;
forced subtitles don't count. It is the same run as the re-encode estimate and needs `RCLONEDIR` to be a local folder
as well: a file read before is only read again if it changed (once more after this check came, its subtitle tracks
weren't kept before). Nothing is changed.

With `OPENSUBTITLES_APIKEY` set, the videos listed can be looked up on OpenSubtitles by their hash (the size of the file
and its first and last 64 KiB, so only 128 KiB of each file are read), in the language chosen or else in
`SUBTITLE_LANGUAGES`. A hash match is a subtitle which was uploaded with the hash of that very file, so it was timed on
it; the page shows which videos have one and in which languages. For a language without a hash match it searches by the
id in the folder name: a movie by its `{tmdb-…}`, an episode (`S01E02` in the file name) by the `{tmdb-…}` of its series
or, as OpenSubtitles knows no TVDB ids, by the IMDb id TheTVDB tells for its `{tvdb-…}`. Those subtitles were timed on
another release and are listed as "found by id". The hash and the id are asked for with one request; only when
OpenSubtitles has more than one page (50) of subtitles for it and a language has no hash match, the hash is asked for
alone as well. It only searches: nothing is downloaded, and the daily
download limit of the account isn't touched. Four videos are looked up at a time (reading a hash on the mount and an answer of
OpenSubtitles both take a while), the requests of all of them at most four a second (OpenSubtitles allows five from an
address); they wait when OpenSubtitles asks for a break. The page shows how long the hash and the requests take per video.
Of the subtitles found by id only the five best of each language are kept; a lookup can be stopped and is kept in MongoDB, also when nothing was found. A video is only asked for
again when it changed, after 7 days if nothing was found (subtitles are often uploaded days later) and after 30 days
otherwise. What was found for a deleted or renamed video is forgotten when the videos are read the next time.

For the languages OpenSubtitles has no hash match in, the services of `SUBTITLE_PROVIDERS` are asked; all but SubDL need
neither an api key nor an account and have no daily limit. Without `OPENSUBTITLES_APIKEY` only they are asked. Those
which know the hash come first, a subtitle timed on that very file needs no syncing; then, for a language still without
a hash match and with fewer than five candidates for syncing, those which know the movie or episode. The providers of
each step are asked at the same time, each at its own pace, so a video waits for the slowest of them rather than for all
in turn. Their subtitles are "found by id" like those of OpenSubtitles:

| Provider | Finds | Languages | Notes |
| --- | --- | --- | --- |
| `bsplayer` | hash matches, by the hash of OpenSubtitles and the size of the file | 23 (English, German, French, Spanish, …) | the SOAP api of [BSPlayer](https://bsplayer-subtitles.com), two requests a second. Its eight server names are one machine: a search tries one of them for a session, the next search the next one. The machine takes a while to answer at times, and may stop answering an address which asked it a lot. It only answers on plain http (its https certificate isn't valid); no account and nothing secret is sent |
| `subtis` | Spanish subtitles of movies by the hash, else by the size of the file | Spanish | [Subtis](https://subt.is). One found by the size was made for a file of the same size, most likely the same release: it is synced and checked all the same. Two requests a second |
| `subvault` | episodes, by the `{tvdb-…}` of their series | 43 | [Subvault](https://subvault.tv) (Gestdown before) has the subtitles of Addic7ed, made for a named release ("WEB-GROUP"), which helps picking the one to sync. Two requests a second; an episode it is still fetching from Addic7ed is asked for again next time. No movies |
| `subdl` | movies by their `{tmdb-…}`, episodes by the `{tmdb-…}` or the IMDb id of their series | 70 | needs `SUBDL_APIKEY`, whose searches and downloads of a day are limited. One request a second. Its files are zip archives, those with more than one subtitle (season packs, a movie on two discs) are left out. When it refuses (the limit, a wrong key) it isn't asked again until the next lookup, and its downloads wait an hour |

A provider which fails only leaves its subtitles out, next time only it is asked for the video again; one whose searches
fail too often (3 of its last 5: no answer within its timeout, a server error) isn't asked for ten minutes, so the
videos don't each wait for it (a circuit breaker). Then one search is tried: if it fails as well the break is twice as
long (up to eight hours), if it is answered the provider is asked again. The breaks go on from one lookup to the next and all end at 00:00 UTC, when the daily limits start again. A video looked up before a provider was turned on is only looked up at that one, where it has no hash match. The page tells
which provider a subtitle comes from, and while looking up how long a search of each provider takes on average.

With `OPENSUBTITLES_USER` and `OPENSUBTITLES_PASSWORD` set as well, the hash matches of OpenSubtitles can be downloaded,
those of the other providers without them: per video and
language the best one (no forced ones, those without the sounds written out first, then the one downloaded most) is
written next to the video as `Video.en.srt` (`Video.en.sdh.srt` if there is only one with the sounds written out), the
names Plex and VLC take. An existing subtitle file is never replaced, and the library has to be writable. Each download
counts against the daily limit of the account (VIP: 1000), so the queue is worked through over days: when the downloads of
the day are used up it waits until OpenSubtitles renews them and goes on by itself, also after a restart (the queue is
kept in MongoDB, with what was downloaded: it isn't a cache, a lost record would cost downloads again; a
`subtitleDownloads.json` of before is taken over once). The subtitles of the other providers are fetched in the
same run, also while those of OpenSubtitles wait for the next day. It can be stopped, continued and cleared on the page. A login is valid for a day and
only sent to OpenSubtitles. The page lists a downloaded video until the videos are read again.
The admin page *Subtitle queues* shows the download queue and the transcription queue without the videos being read,
e.g. after a restart: how far they are, the next 20 and the last 20 downloaded, transcribed, failed or skipped, the
clients, and the buttons to stop, continue, retry and clear them.

The subtitles found by id are only downloaded when asked for (a button of their own) and when
[ffsubsync](https://github.com/smacke/ffsubsync) is installed (the Docker image has it, with `ffmpeg`): per video and
language the release most like the file name (the same release group, source and resolution) is downloaded, synced to
the speech of the video by ffsubsync (moved, and stretched for another frame rate) and only kept if it then fits at least
`SUBTITLE_SYNC_MIN_FIT_PERCENT`. The fit compares how often subtitle and speech agree with how often they would by chance:
a subtitle of the same cut fits far better than one of another cut or video (the default is a first guess); the page
shows the fit of each synced subtitle, so the setting can be tuned. One which doesn't fit is not written and not downloaded again, one of OpenSubtitles counts
against the daily limit all the same. Its video is queued to be transcribed in that language (see below); those rejected
before boat did that are queued with a button on *Subtitle queues*. ffsubsync decodes the sound of the whole video, which on the mount means reading
the whole file, a minute or more per video.

The admin page *Subtitle fit* checks the `.srt` files which are in the library already the same way, for a folder of the
library (a show, a letter): nothing is changed, it lists those with a poor fit (another cut or video, or more than a minute off), those which only
have the wrong timing, with how far they are off, and the good ones. Only the timing is compared, not the text, and a
video with little speech or much music can make a good subtitle look poor. Forced subtitles and those inside the videos are left out. The
checks run one after the other in the background, the queue and the results are kept in MongoDB; a subtitle is only
checked again when it or its video changed, or the check failed.

### Transcribing with faster-whisper

A video without any subtitle to download can be transcribed with [faster-whisper](https://github.com/SYSTRAN/faster-whisper).
One without an audio track is not queued; if it is found out only when its sound is read, it fails at once, as does one which is gone (renamed or deleted) by then.
boat doesn't transcribe itself: clients on other machines (a faster cpu, a gpu) do, as many as there are, each on
another video. The page queues the videos, all of those without a downloadable subtitle or one by one; the queue is kept in
MongoDB over restarts. A client takes the next video from boat and gets its sound from boat: `ffmpeg` (in the Docker
image) sends the first audio track (or the first one tagged with a language it was queued for) as 16 kHz mono FLAC as it reads the video, what whisper listens to, about 150–200 MB
for a two hour film whatever the track. A track with a center channel (5.1, 7.1) is mixed from the dialogue: the
center with some of the front left and right, without the surround and LFE. boat extracts the sound of three videos at
once (`TRANSCRIPTION_MAX_EXTRACTIONS`), further clients ask again every 10 s until it is their turn. A video is only transcribed in the spoken languages it was queued for
(`SUBTITLE_LANGUAGES`, English by default, or the language the page is filtered by; those queued before take
`SUBTITLE_LANGUAGES`): the client listens to five stretches of 30 s of speech spread over the video first and skips it
when it speaks another language, nothing, or it isn't sure which. A language it was queued for only has to be heard with 25 %,
unless another one is at 80 % or more: whisper takes e.g. Japanese for Korean at times. A skipped video isn't offered again,
unless the page is filtered by the language it speaks. Those the client wasn't sure of (below 80 %) can be queued once more, in the
languages they were queued for, with a button on *Subtitle queues*, e.g. after an update of the client. The client sends a heartbeat every minute and uploads the subtitle when
done, which boat writes next to the video as `Video.en.srt` (an existing subtitle is never
replaced). A transcription may take as long as it needs while the heartbeats come; the video of a client silent
for 10 minutes is queued again (checked every minute; after 3 minutes if the client is back but doesn't work on it any more), after 3 tries the video counts as failed. It needs a local library (RCLONEDIR a folder,
e.g. a mount), where the subtitles are written.

When the client is at least 80 % sure which language it heard, transcribed or skipped, boat keeps it in MongoDB with the hash of
the file it was heard in, so it is still known when the video is renamed and isn't taken for another file which replaced it: the video isn't
listened to again for another language. With `TRANSCRIPTION_TAG_AUDIO=true` boat also writes the language into the first
audio track of the video, if that has none, so Plex and VLC show it.
The video itself is never edited, so a kill or a power cut can't damage it: the language goes into the new file written with the
[next subtitle](#adding-the-missing-subtitles), or, if the video gets none, into a copy which takes its place (it needs the space of the video
meanwhile; a file system which can clone blocks, e.g. a recent ZFS, Btrfs or XFS, may make the copy almost for free). A mkv needs `mkvpropedit` (of
[MKVToolNix](https://mkvtoolnix.download), in the Docker image; without it mkv files are left alone). An avi is left alone unless it gets a subtitle. This changes the hash OpenSubtitles knows the video by, so boat keeps the
one of before and looks the video up with that. Clients from before this feature don't tell how sure they are, update them.

The clients log in as a user of their own with the role `TRANSCRIBER` (admin panel, *Manage users*, *Add user* with the group *Transcription client*): it may
only use the transcription api (`/boat/api/transcription`), none of the pages, and it is not written to the htpasswd
file, so it can't read the webdav of the library either. The client is in
[`clients/transcriber`](clients/transcriber/README.md), with Docker images for the cpu, NVIDIA gpus and AMD gpus (ROCm);
`start_transcription_client.sh` there starts the one which fits the machine.

## Tests

`./gradlew test` runs the offline unit tests, `./gradlew integrationTest` the integration tests (`boat.app`,
`boat.repositories`), `./gradlew check` both. `./gradlew liveTest` runs those which need the internet (search engines,
TMDB, TVDB, trackers, the subtitle providers). `./gradlew jacocoTestReport` writes the coverage of unit and integration tests to
`build/reports/jacoco/test`. CI runs the integration tests in a job of their own, next to the build.

The tests in `boat.app` start the whole application offline: MongoDB runs in the test JVM, the internet is replaced by
a fake which answers the urls of the hosters, search engines and TMDB (`FakeWeb`) and rclone by a script working on a
temporary folder (`FakeRclone`). `boat.repositories` checks the storage against a real MongoDB with Testcontainers,
which needs Docker (skipped without it), and the same tests against the MongoDB of the test JVM.

## Development

How the code is structured is in [docs/architecture.md](docs/architecture.md), why it works the way it does and the
accepted limits in [docs/decisions.md](docs/decisions.md), open work in [docs/backlog.md](docs/backlog.md). The rules for
contributions, also those of coding agents, are in [AGENTS.md](AGENTS.md).

## Versions

Every push to `main` is tagged and released by CI (`mathieudutour/github-tag-action`), the version is the latest tag.
The bump follows [Conventional Commits](https://www.conventionalcommits.org): a patch by default, `feat: …` a minor
and `feat!: …` or a `BREAKING CHANGE: …` line in the message a major one (`#major` isn't read). With a squash merge the
title of the pull request is the subject of the commit, a `BREAKING CHANGE: …` line has to be in the message of the
squash commit (e.g. set when merging), not only in the commits of the branch.

tested with:

```
openjdk version "25" 2025-09-16 LTS
```


Build Status:

[![Java CI with Gradle](https://github.com/rarspace01/boat/actions/workflows/ci.yml/badge.svg)](https://github.com/rarspace01/boat/actions/workflows/ci.yml)
