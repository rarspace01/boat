# Backlog

Open work which isn't decided or started. Remove an entry with the change that does it; if the change settles a
question that would come up again, add the answer to [decisions.md](decisions.md).

- **Movies the renamer is unsure about are still moved** (logged as "unsure, title differs"). To decide: the same flag
  covers the wanted fuzzy matches (typos, roman numerals, see `ContentRenamerMovieTest`), not moving them would undo
  those. Only the fallback which takes any title of the year (`MovieMatcher.searchMovieExact`) is really unsure.
- **Check the newest releases against the library**, e.g. once a day those of this and the last month from
  `BluRayComService.getReleasesForMonthAndYear` (kept for this, not used yet): look each up with `MediaProxyService`,
  check it with `CloudService.findExistingFiles`, then list or queue the missing ones. To decide: list only or queue,
  the filters (year, genre, rating), and the source (blu-ray.com or e.g. the digital releases of TMDB).
- **Put the subtitles into the videos as the last step** (`SUBTITLE_EMBED`, built and tested, but off by default). To decide: how the
  srt files written while it was off are taken in. Turning it on only takes those written from then on; which ones boat wrote is in
  the download and the transcription queue, by the name they had then.
  The same step should write the languages heard while `TRANSCRIPTION_TAG_AUDIO` was off into the audio tracks without one, for Plex and
  Jellyfin: they are in `spoken_languages` by the hash of the file, but turning it on only writes those heard from then on. A video which gets
  a subtitle as well is written only once, with both.
- **Show if AllDebrid had a magnet cached**: it tells so right after the upload (`ready`), the progress page could show it.
