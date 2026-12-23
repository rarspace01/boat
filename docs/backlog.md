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
- **Import the backup of the titles** on the admin page *Backup*: read the file of `LibraryBackup` (the format is in its
  KDoc) and queue its entries, the ids are in it, so nothing has to be looked up. To decide: a selection before queueing
  (a library has more titles than the 1000 form parameters of the search list), and that a season the library only has in
  part comes back as a whole.
- **Show if AllDebrid had a magnet cached**: it tells so right after the upload (`ready`), the progress page could show it.
