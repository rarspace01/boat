package boat.web

import boat.core.Workers
import boat.jobs.DownloadMonitor
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.mediathek.MediathekLanguage
import boat.mediathek.MediathekSearch
import boat.queue.MovieYearSearch
import boat.queue.QueueService
import boat.queue.SeriesRanking
import boat.queue.SeriesReleases
import boat.library.LibraryIndex
import boat.download.TransferCommands
import boat.rename.MovieNameParser
import boat.releases.MediathekLinks
import boat.releases.SeasonRelease
import boat.search.SearchHit
import boat.search.TorrentRating
import boat.releases.ReleaseNames.removeSpecialCharacters
import boat.releases.TorrentType
import boat.search.TorrentSearchEngineService
import boat.core.LoggerDelegate
import boat.core.Parallel
import boat.core.Parallel.await
import boat.transfer.TransferService
import boat.web.TitleQueries.splitSeasonEpisode
import boat.web.SubscriptionController.Companion.subscribeLink
import boat.web.WebPages.POSTER_HOSTS
import boat.web.html.Section
import boat.web.WebPages.describe
import boat.web.WebPages.mediaDatabaseLink
import boat.web.WebPages.parseMediaType
import boat.web.WebPages.seeOther
import boat.web.WebPages.urlEncode
import boat.web.WebPages.webPage
import jakarta.servlet.http.HttpServletResponse
import org.apache.logging.log4j.util.Strings
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.body
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.head
import kotlinx.html.hiddenInput
import kotlinx.html.html
import kotlinx.html.id
import kotlinx.html.img
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.stream.createHTML
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.textInput
import kotlinx.html.ul
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale

/** The search of a single title: the media lookup, the releases and the download of one to a hoster. */
@RestController
class SearchController(
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val mediaProxyService: MediaProxyService,
    private val libraryIndex: LibraryIndex,
    private val transferCommands: TransferCommands,
    private val queueService: QueueService,
    private val jobs: DownloadMonitor,
    private val workers: Workers = Workers.SHARED,
    /** For the summary of the progress on the search page, none without it. */
    private val transferService: TransferService? = null,
    /** What the public broadcasters have, shown among the releases, nothing without it. */
    private val mediathekSearch: MediathekSearch? = null,
) {
    private val seriesReleases = SeriesReleases(mediaProxyService)
    private val seriesRanking = SeriesRanking(mediaProxyService)
    private val movieYearSearch = MovieYearSearch(torrentSearchEngineService, mediaProxyService)

    companion object {
        private val logger by LoggerDelegate()

        private val EPISODE_NUMBER = Regex("[Ss](\\d{1,4})[Ee](\\d{1,4})")

        /** A media search with at most this many results shows their posters, more would make the page long and slow. */
        const val MAX_RESULTS_WITH_POSTER = 3

        /** The results shown at first, the others are behind "Show all". */
        const val FIRST_RESULTS = 25

        /** The poster of a media item to show, null if it has none or it is not on one of the [POSTER_HOSTS]. */
        internal fun posterUrl(mediaItem: MediaItem): String? =
            mediaItem.posterUrl?.takeIf { url -> POSTER_HOSTS.any { url.startsWith("$it/") } }

        /**
         * The aired episodes a season pack doesn't have by its files ([SeasonRelease.missingEpisodes]), null if it is no
         * season pack or that can't be told.
         */
        internal fun missingEpisodesOf(hit: SearchHit, airedEpisodes: Map<Int, List<Int>>?): List<Int>? {
            val season = SeasonRelease.seasonOf(hit.name) ?: return null
            val aired = airedEpisodes?.get(season) ?: return null
            return SeasonRelease.missingEpisodes(hit.fileNames, season, aired)
        }

        /**
         * The one to recommend of the [torrents], in their order: the first without a warning, a dubbed one only if there
         * is no other, null if all have a warning.
         */
        internal fun recommendedIndex(torrents: List<SearchHit>, mediaYear: Int?, airedEpisodes: Map<Int, List<Int>>? = null): Int? {
            val withoutWarning = torrents.indices.filter { index ->
                val hit = torrents[index]
                TorrentRating.yearMatchOf(hit.name, mediaYear) != TorrentRating.YearMatch.MISMATCH && !TorrentRating.isTooSmall(hit) &&
                    missingEpisodesOf(hit, airedEpisodes).isNullOrEmpty()
            }
            return withoutWarning.firstOrNull { !torrents[it].isDubbed } ?: withoutWarning.firstOrNull()
        }
    }

    /**
     * Answers without a login, the health check of the container asks it. A plain "ok" without the name of boat or a
     * link, so a bot probing the address learns nothing about what runs there; the pages are at `/boat/search`.
     */
    @GetMapping("/", produces = [MediaType.TEXT_PLAIN_VALUE])
    fun index(): String = "ok"

    @GetMapping("/boat")
    fun boat(): ResponseEntity<Void> = seeOther("./boat/search")

    @GetMapping("/search")
    fun searchRedirect(): String = createHTML(prettyPrint = false).html {
        head { meta { httpEquiv = "Refresh"; content = "0; url=./boat/search" } }
        body { p { +"Please follow "; a(href = "./boat/search") { +"this link" }; +"." } }
    }

    /** Not linked from the other pages. */
    @GetMapping("/boat/direct")
    fun direct(): String = webPage("Download links") {
        h1 { +"Download links" }
        form(action = "./download", method = FormMethod.post) {
            label { htmlFor = "dd"; +"Direct download URLs, separated by commas" }
            div(classes = "bar") {
                textInput(name = "dd") { id = "dd"; required = true; attributes["autocomplete"] = "off" }
                button(type = ButtonType.submit, classes = "primary") { +"Download" }
            }
        }
    }

    @GetMapping("/boat/search")
    fun search(@RequestParam(value = "message", required = false) message: String? = null): String {
        val summary = transferService?.let { transfers ->
            runCatching { ProgressController.summaryText(transfers.getAll(), queueService.getQueue().size) }
                .onFailure { logger.warn("the summary of the progress is unknown: {}", it.toString()) }
                .getOrNull()
        }
        return webPage("Search", Section.SEARCH, message) {
            h1 { +"Search" }
            titleSearchForm(null, autofocus = true)
            p(classes = "meta") { +"A title, a title with its year like \"Daca 2021\", or an episode like \"Dobi S01E02\"." }
            summary?.takeIf { it.isNotEmpty() }?.let { p { a(href = "./progress") { +it } } }
            p(classes = "meta") { +"Many titles at once? "; a(href = "./searchList") { +"Search a list" } }
        }
    }

    /** The search of a movie or series by its title, [value] to change an earlier one. */
    private fun FlowContent.titleSearchForm(value: String?, autofocus: Boolean = false) {
        form(action = "./query", method = FormMethod.get) {
            attributes["role"] = "search"
            label { htmlFor = "qq"; +"Movie or series" }
            div(classes = "bar") {
                input(type = InputType.search, name = "qq") {
                    id = "qq"; required = true
                    value?.let { this.value = it }
                    if (autofocus) this.autoFocus = true
                    attributes["autocomplete"] = "off"; attributes["enterkeyhint"] = "search"
                }
                button(type = ButtonType.submit, classes = "primary") { +"Search" }
            }
        }
    }

    /**
     * Media aware search flow:
     * 1. qq: look up the title via [MediaProxyService] and let the user pick a media item
     * 2. t (+ y) + mid + mt: check for already downloaded files of the selected media item
     * 3. q + mid + mt: search torrents, download links carry the remote media id (e.g. {tmdb-123}) and media type
     *
     * The torrent search takes seconds, so the page is written while it happens: the header and the search form first,
     * then the results (see [queryPage]).
     */
    @RequestMapping("/boat/query")
    fun searchTorrents(
        @RequestParam(value = "qq", required = false) mediaSearchString: String?,
        @RequestParam(value = "t", required = false) selectedTitle: String?,
        @RequestParam(value = "y", required = false) selectedYear: Int?,
        @RequestParam(value = "q", required = false) searchString: String?,
        @RequestParam(value = "mid", required = false) remoteMediaId: String?,
        @RequestParam(value = "mt", required = false) mediaTypeString: String?,
        @RequestParam(value = "s", required = false) selectedSeason: Int?,
        @RequestParam(value = "my", required = false) selectedMediaYear: Int? = null,
        @RequestParam(value = "e", required = false) selectedEpisode: Int? = null,
        @RequestParam(value = "message", required = false) message: String? = null,
        response: HttpServletResponse,
    ) {
        response.contentType = "text/html;charset=UTF-8"
        // nginx collects an answer before it passes it on unless told otherwise
        response.setHeader("X-Accel-Buffering", "no")
        val page = response.writer
        writeQuery(
            page, { page.flush() }, mediaSearchString, selectedTitle, selectedYear, searchString, remoteMediaId, mediaTypeString,
            selectedSeason, selectedMediaYear, selectedEpisode, message,
        )
    }

    /** The page of [searchTorrents] as a whole, as it is written. */
    internal fun queryPage(
        mediaSearchString: String?, selectedTitle: String?, selectedYear: Int?, searchString: String?, remoteMediaId: String?,
        mediaTypeString: String?, selectedSeason: Int?, selectedMediaYear: Int? = null, selectedEpisode: Int? = null,
        message: String? = null,
    ): String = buildString {
        writeQuery(
            this, {}, mediaSearchString, selectedTitle, selectedYear, searchString, remoteMediaId, mediaTypeString, selectedSeason,
            selectedMediaYear, selectedEpisode, message,
        )
    }

    private fun writeQuery(
        page: Appendable, flush: () -> Unit,
        mediaSearchString: String?, selectedTitle: String?, selectedYear: Int?, searchString: String?, remoteMediaId: String?,
        mediaTypeString: String?, selectedSeason: Int?, selectedMediaYear: Int?, selectedEpisode: Int?, message: String?,
    ) {
        val startTime = System.currentTimeMillis()
        // the same search again, for the block button of the results (without the message, which the block adds)
        val query = listOf(
            "qq" to mediaSearchString, "t" to selectedTitle, "y" to selectedYear?.toString(), "q" to searchString, "mid" to remoteMediaId,
            "mt" to mediaTypeString, "s" to selectedSeason?.toString(), "my" to selectedMediaYear?.toString(), "e" to selectedEpisode?.toString(),
        ).filter { !it.second.isNullOrBlank() }.joinToString("&") { (name, value) -> name + "=" + urlEncode(value!!) }
        val mediaId = remoteMediaId?.ifBlank { null }
        val mediaType = parseMediaType(mediaTypeString)
        val season = selectedSeason?.takeIf { it > 0 }
        val mediaYear = selectedMediaYear ?: selectedYear
        val midParam = mediaParams(mediaId, mediaType, mediaYear)
        if (!searchString.isNullOrBlank()) {
            page.torrentResults(flush, searchString, mediaId, mediaType, mediaYear, startTime, message = message, query = query)
        } else if (!selectedTitle.isNullOrBlank()) {
            val cleanedTitle = removeSpecialCharacters(selectedTitle)
            val episode = selectedEpisode?.takeIf { it > 0 && season != null }
            // the page of a season of a series offers to subscribe to it, the link asks before it subscribes
            val subscribe: FlowContent.() -> Unit = {
                if (mediaType == boat.media.MediaType.Series && mediaId != null && season != null && episode == null) {
                    subscribeLink(selectedTitle, mediaYear, mediaId, season)
                }
            }
            val torrentSearchString = cleanedTitle + (selectedYear?.let { " $it" } ?: "") + (season?.let { " S%02d".format(it) + (episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "")
            // like the queue: of a season only the files of that season (and episode) count
            // a file of another type or with another id is of another title of the same name
            val libraryType = when (mediaType) {
                boat.media.MediaType.Movie -> TorrentType.MOVIES
                boat.media.MediaType.Series -> TorrentType.SERIES_SHOWS
                else -> null
            }
            val existingFiles = libraryIndex.findExistingFilesOf(cleanedTitle, mediaId, season, episode, libraryType, withDubbed = true)
            if (existingFiles.isNotEmpty()) {
                page.webPage("Already in the library", Section.SEARCH) {
                    subscribe()
                    h1 { +"Already in the library" }
                    p { +"These files of $torrentSearchString are in the library:" }
                    ul { existingFiles.forEach { li { +it } } }
                    p { a(href = "?q=" + urlEncode(torrentSearchString) + midParam, classes = "button") { +"Search anyway" } }
                }
            } else {
                // like the queue: of a season of a series only its releases, the search box searches without this filter
                val ofTheSeason = season?.takeIf { mediaType == boat.media.MediaType.Series }?.let { ReleaseFilter(cleanedTitle, mediaId, it, episode) }
                page.torrentResults(flush, torrentSearchString, mediaId, mediaType, mediaYear, startTime, subscribe, ofTheSeason, message, query, selectedTitle)
            }
        } else if (!mediaSearchString.isNullOrBlank()) {
            page.mediaResults(flush, mediaSearchString, startTime)
        } else {
            page.webPage("Search", Section.SEARCH, "Nothing to search, enter a title.") { titleSearchForm(null, autofocus = true) }
        }
    }

    /** The movies and series [mediaSearchString] finds, to select one of them, below the search form to change it. */
    private fun Appendable.mediaResults(flush: () -> Unit, mediaSearchString: String, startTime: Long) = webPage("Select a title", Section.SEARCH) {
        titleSearchForm(mediaSearchString)
        p(classes = "searching muted") { +"Looking up “$mediaSearchString”…" }
        flush()
        // "Dobi S05E11" is a series with a season and an episode, not a title the databases know
        val seasonEpisode = splitSeasonEpisode(mediaSearchString)
        val seriesOfSeasonSearch = seasonEpisode?.let { (title, _, _) ->
            mediaProxyService.searchWithTrailingYear(title).filter { it.type == boat.media.MediaType.Series }
        }.orEmpty()
        val preselected = seasonEpisode?.takeIf { seriesOfSeasonSearch.isNotEmpty() }?.let { it.second to it.third }
        val mediaItems = if (preselected != null) seriesOfSeasonSearch else mediaProxyService.searchWithTrailingYear(mediaSearchString)
        logger.info(
            "Took: [{}]ms for media search [{}] found [{}]", System.currentTimeMillis() - startTime,
            mediaSearchString, mediaItems.size
        )
        // the searches don't tell the number of seasons of a series, its details do
        // in parallel, with the other requests to the media databases
        val seasonCounts = mediaItems.map { workers.mediaLookups.submit<Int?> { mediaProxyService.seasonCountOf(it) } }.map { it.get() }
        div(classes = "results") {
            if (mediaItems.isEmpty()) {
                p { +"No movie or series found for “$mediaSearchString”. Check the spelling, or try the original title." }
            } else {
                h1 { +"Select a title" }
                mediaItems.forEachIndexed { index, item ->
                    mediaItemLine(item, seasonCounts[index], preselected, withPoster = mediaItems.size <= MAX_RESULTS_WITH_POSTER)
                }
            }
        }
    }

    /**
     * The aired episodes of the series [mediaId] by season, to tell incomplete season packs ([missingEpisodesOf]). Only
     * asked if a season pack lists its files, null if TMDB/TVDB don't know them.
     */
    private fun airedEpisodesForPacks(torrents: List<SearchHit>, mediaId: String?, mediaType: boat.media.MediaType?): Map<Int, List<Int>>? {
        if (mediaType != boat.media.MediaType.Series || mediaId.isNullOrBlank()) return null
        if (torrents.none { SeasonRelease.seasonOf(it.name) != null && !it.fileNames.isNullOrEmpty() }) return null
        return runCatching { mediaProxyService.airedEpisodes(mediaId) }
            .onFailure { logger.warn("couldn't get the episodes of {}: {}", mediaId, it.message) }.getOrNull()
            ?.groupBy({ it.first }, { it.second })
    }

    /** The torrents and the files of the Mediatheken [searchString] finds in one list, below [header] and the search form to change it. */
    private fun Appendable.torrentResults(
        flush: () -> Unit, searchString: String, mediaId: String?, mediaType: boat.media.MediaType?, selectedYear: Int?, startTime: Long,
        header: FlowContent.() -> Unit = {},
        filter: ReleaseFilter? = null,
        message: String? = null,
        query: String? = null,
        /** The selected title, null for a search by hand: then it is the one of the [mediaId]. */
        title: String? = null,
    ) = webPage(searchString, Section.SEARCH, message) {
        // admins can block a fake, the search is shown again without it
        val blockSearch = query?.takeIf { WebPages.isAdminRequest() }
        header()
        torrentSearchForm(searchString, mediaId, mediaType, selectedYear)
        p(classes = "searching muted") { +"Searching the torrent sites for “$searchString”…" }
        flush()
        val mediathek = if (mediathekSearch == null || mediaId == null || mediaType == null) null
        else Parallel.async { searchMediathek(mediathekSearch, title, mediaId, mediaType, filter, selectedYear, searchString) }
        // looked up while the torrents are searched, to find the best release of the season
        val seasonLookup = filter?.let { Parallel.async { seriesRanking.seasonOf(it.remoteMediaId, it.season) } }
        val foundAtFirst = torrentSearchEngineService.searchTorrents(searchString, mediaProxyService.seriesImdbIdOf(mediaId, mediaType), selectedYear)
        // a selected movie is searched with its year, its releases may be named by another one
        val further = if (title == null || mediaType != boat.media.MediaType.Movie || selectedYear == null || filter != null) null
        else removeSpecialCharacters(title).takeUnless { movieYearSearch.isFound(foundAtFirst, it, selectedYear) }?.let { cleanedTitle ->
            p(classes = "searching muted") { +"Nothing found with the year $selectedYear, searching other years…" }
            flush()
            searchOtherYears(cleanedTitle, mediaId, selectedYear)
        }
        val allFound = if (further == null) foundAtFirst else (further.torrents + foundAtFirst).distinct()
        // the releases of another year TMDB has for the movie are the right ones
        val mediaYear = further?.year ?: selectedYear
        val filtered = filter?.let { seriesReleases.ofTheEntry(allFound, it.title, it.remoteMediaId, it.season, it.episode) }
        val shown = filtered?.releases ?: allFound
        val hidden = allFound.size - shown.size
        val aired = airedEpisodesForPacks(shown, mediaId, mediaType)
        // a search for a whole season wants all of its episodes, an incomplete pack is rated down
        val isSeasonSearch = filter != null && filter.episode == null
        val torrents = if (isSeasonSearch) TorrentRating.withIncompleteSeasonPenalty(shown) { missingEpisodesOf(it, aired) } else shown
        val fromBroadcasters = mediathek?.await()
        val rated = fromBroadcasters?.rated.orEmpty()
        val byRating = when {
            rated.isEmpty() -> torrents
            // the single episodes of the Mediatheken don't bury the packs of the season
            isSeasonSearch -> torrents + TorrentRating.bestFirst(rated, mediaYear)
            else -> TorrentRating.bestFirst(torrents + rated, mediaYear)
        }
        // like the queue: of a season or an episode the smallest good enough release is the best one
        val season = seasonLookup?.await()
        val torrentList = when {
            filter == null || season == null -> byRating
            isSeasonSearch -> SeriesRanking.bestFirst(torrents, season, null, searchString, mediaYear) + byRating.drop(torrents.size)
            else -> SeriesRanking.bestFirst(byRating, season, filter.episode, searchString, mediaYear)
        }
        val uncertain = fromBroadcasters?.uncertain.orEmpty()
        val count = torrentList.size + uncertain.size
        val millis = System.currentTimeMillis() - startTime
        logger.info("Took: [{}]ms for [{}]{} found [{}], hid [{}]", millis, searchString, mediaId ?: "", allFound.size, hidden)
        div(classes = "results") {
            // the relaxed search on request: the same search without the filter, the downloads keep the media id
            val showAll: FlowContent.() -> Unit = {
                if (filter != null) {
                    +" "
                    val what = if (filter.episode != null) "other episodes or series" else "single episodes or other series"
                    val more = if (hidden > 0) " ($hidden hidden, of $what)" else ""
                    a(href = "?q=" + urlEncode(searchString) + mediaParams(mediaId, mediaType, mediaYear)) { +"Search without the filter$more" }
                    if (filtered?.namesUnknown == true) +". TMDB/TVDB couldn't tell the names of the series, releases with a longer title are among the hidden ones"
                }
            }
            if (fromBroadcasters?.couldSearch == false) p(classes = "muted") { +"The Mediatheken couldn't be searched right now." }
            if (further != null) p(classes = "muted") {
                +if (further.year != null) "Nothing found with the year $selectedYear, but with ${further.year}: TMDB has the movie in the theaters in that year too."
                else "Nothing found with the year $selectedYear, these releases were found without it. Check that they are of this movie."
            }
            if (count == 0) {
                p {
                    +"No releases found for “$searchString”. A shorter search, without the year or the episode, may find more."
                    showAll()
                }
                return@div
            }
            p(classes = "muted") {
                +("$count releases in %.1f s, the best first".format(Locale.ROOT, millis / 1000.0))
                if (filter != null) +"."
                showAll()
            }
            val recommended = recommendedIndex(torrentList, mediaYear, aired)
            fun FlowContent.show(index: Int) {
                val hit = torrentList.getOrNull(index)
                if (hit == null) fromBroadcasters?.showUncertain(this, uncertain[index - torrentList.size])
                else if (fromBroadcasters?.show(this, hit, index == recommended) != true) searchHitEntry(
                    hit, mediaId, mediaType, mediaYear, recommended = index == recommended, missingEpisodes = missingEpisodesOf(hit, aired),
                    blockSearch = blockSearch,
                )
            }
            fromBroadcasters?.episodeSuggestions(this)
            (0 until minOf(count, FIRST_RESULTS)).forEach { show(it) }
            if (count > FIRST_RESULTS) {
                details {
                    summary { +"Show all $count releases" }
                    (FIRST_RESULTS until count).forEach { show(it) }
                }
            }
        }
    }

    /** The releases of the movie [title] by other years than its [year], null if there are none. A failure leaves what was found before. */
    private fun searchOtherYears(title: String, mediaId: String?, year: Int): MovieYearSearch.Found? = runCatching {
        val movie = MediaItem(title, mediaId?.let { mediaProxyService.findByRemoteMediaId(it, title, boat.media.MediaType.Movie) }?.originalTitle, year, boat.media.MediaType.Movie, mediaId)
        movieYearSearch.searchFurther(movie, title, isUnattended = false).takeIf { it.torrents.isNotEmpty() }
    }.onFailure { logger.warn("the search of [{}] by other years failed: {}", title, it.toString()) }.getOrNull()

    /** What the Mediatheken have of the title, null if its name is unknown. A failure doesn't take the releases with it. */
    private fun searchMediathek(
        search: MediathekSearch, title: String?, mediaId: String, mediaType: boat.media.MediaType, filter: ReleaseFilter?, year: Int?, searchString: String,
    ): MediathekHits? = runCatching {
        val name = title ?: mediaProxyService.findByRemoteMediaId(mediaId, mediaType = mediaType)?.title ?: return null
        // a search by hand tells the season in its words
        val (season, episode) = filter?.let { it.season to it.episode }
            ?: splitSeasonEpisode(searchString)?.takeIf { mediaType == boat.media.MediaType.Series }?.let { it.second to it.third } ?: (null to null)
        MediathekHits(search.search(name, mediaType, mediaId, season, episode, year), name, mediaId, mediaType, year, searchString)
    }.onFailure { logger.warn("the search of the Mediatheken failed: {}", it.toString()) }.getOrNull()

    /** The releases of a season ([episode] if not null) of a series to show, see [SeriesReleases]. */
    private data class ReleaseFilter(val title: String, val remoteMediaId: String?, val season: Int, val episode: Int?)

    private fun mediaParams(mediaId: String?, mediaType: boat.media.MediaType?, mediaYear: Int?): String =
        (mediaId?.let { "&mid=" + urlEncode(it) } ?: "") + (mediaType?.let { "&mt=${it.name}" } ?: "") + (mediaYear?.let { "&my=$it" } ?: "")

    /** The torrent search string to change before searching again, the media item (if any) stays with the downloads. */
    private fun FlowContent.torrentSearchForm(searchString: String, mediaId: String?, mediaType: boat.media.MediaType?, mediaYear: Int? = null) {
        form(action = "./query", method = FormMethod.get) {
            attributes["role"] = "search"
            label { htmlFor = "q"; +"Releases of" }
            div(classes = "bar") {
                input(type = InputType.search, name = "q") {
                    id = "q"; value = searchString; required = true
                    attributes["autocomplete"] = "off"; attributes["enterkeyhint"] = "search"
                }
                mediaId?.let { hiddenInput(name = "mid") { value = it } }
                mediaType?.let { hiddenInput(name = "mt") { value = it.name } }
                mediaYear?.let { hiddenInput(name = "my") { value = "$it" } }
                button(type = ButtonType.submit) { +"Search" }
            }
        }
    }

    /**
     * A title to select: the link of the title does the search for the whole series or the movie, then the link to the
     * page of the title at TMDB or TVDB (to check it is the one), and for a series the seasons to search for.
     */
    private fun FlowContent.mediaItemLine(mediaItem: MediaItem, seasonCount: Int?, preselected: Pair<Int, Int?>? = null, withPoster: Boolean = false) {
        val itemMidParam = (mediaItem.id?.let { "&mid=" + urlEncode(it) } ?: "") + (mediaItem.type?.let { "&mt=${it.name}" } ?: "")
        // the year of a movie is part of the search, the one of a series only rates the releases (most have none in their name)
        val itemYearParam = mediaItem.year?.let { if (mediaItem.type == boat.media.MediaType.Movie) "&y=$it" else "&my=$it" } ?: ""
        val searchLink = "?t=" + urlEncode(mediaItem.title) + itemYearParam + itemMidParam
        val isSeries = mediaItem.type == boat.media.MediaType.Series
        // a search with a season (and episode) like "Dobi S05E11" searches exactly that
        val preselectedText = preselected?.takeIf { isSeries }?.let { " S%02d".format(it.first) + (it.second?.let { e -> "E%02d".format(e) } ?: "") }
        val titleLink = if (preselectedText != null) "$searchLink&s=${preselected.first}" + (preselected.second?.let { "&e=$it" } ?: "") else searchLink
        div(classes = "item") {
            // a small poster left of the title, it also selects the title. No referrer: the poster hosts don't need to know what was searched
            posterUrl(mediaItem)?.takeIf { withPoster }?.let { poster ->
                a(href = titleLink) {
                    attributes["aria-hidden"] = "true"; attributes["tabindex"] = "-1"
                    img(src = poster, alt = "", classes = "poster") { attributes["loading"] = "lazy"; attributes["referrerpolicy"] = "no-referrer" }
                }
            }
            div(classes = "main") {
                a(href = titleLink) { strong { +(mediaItem.title + (mediaItem.year?.let { " ($it)" } ?: "") + (preselectedText ?: "")) } }
                div(classes = "meta") {
                    +listOfNotNull(mediaItem.type?.toString(), mediaItem.id).joinToString(" · ")
                    mediaItem.databaseUrl()?.let { +" · "; mediaDatabaseLink(it) }
                }
                if (isSeries && seasonCount != null && seasonCount > 0) {
                    div {
                        a(href = searchLink, classes = "chip") { +"All seasons" }
                        (1..seasonCount).forEach { season -> a(href = "$searchLink&s=$season", classes = "chip") { +"S$season" } }
                    }
                }
            }
        }
    }

    /**
     * Adds the torrent (or the direct download links) and goes on to the progress page, which tells what happened.
     * Only POST, a GET could come from a link a native app hands to the browser (see [boat.security.CrossSiteRequestFilter]).
     */
    @PostMapping("/boat/download")
    fun downloadTorrentToMultifileHoster(
        @RequestParam(value = "d", required = false) downloadUri: String?,
        @RequestParam(value = "dd", required = false) directDownloadUri: String?,
        @RequestParam(value = "mid", required = false) remoteMediaId: String?,
        @RequestParam(value = "mt", required = false) mediaTypeString: String?,
        @RequestParam(value = "size", required = false) sizeInBytes: Long? = null,
    ): ResponseEntity<String> {
        val uris = if (Strings.isNotEmpty(downloadUri)) {
            val decoded = runCatching { String(Base64.getUrlDecoder().decode(downloadUri!!.trim()), StandardCharsets.UTF_8) }.getOrNull()
                ?: return ResponseEntity.badRequest().contentType(MediaType.TEXT_PLAIN).body("d is not Base64")
            listOf(decoded)
        } else {
            // a comma separated list of urls
            directDownloadUri.orEmpty().split(",").map { it.trim() }
        }
        // the size is the one of the picked search result, there is none for direct links
        val size = sizeInBytes?.takeIf { Strings.isNotEmpty(downloadUri) } ?: 0
        // the form only has the magnet and the size: a cached torrent without seeders can only come from the hoster which has it
        val torrentsToBeDownloaded = torrentSearchEngineService.refreshCacheStateAndStats(uris.filter { it.isNotBlank() }.map { SearchHit.of(it, size) })
        val mediaId = remoteMediaId?.ifBlank { null }
        val mediaType = parseMediaType(mediaTypeString)
        val (added, notAdded) = torrentsToBeDownloaded.partition { transferCommands.addTorrentToTransfer(it, mediaId, mediaType) }
        val queued = notAdded.map { queueInstead(it, mediaId, mediaType) }
        // the sync job sends them to the hoster, not this request (docs/adr/0001-concurrency.md)
        jobs.requestSync()
        val message = listOfNotNull(
            added.takeIf { it.isNotEmpty() }?.let { hits -> "Added " + hits.joinToString(", ") { it.releaseName } },
            queued.takeIf { it.isNotEmpty() }?.let { items ->
                "No hoster can take it right now (cached without seeders and no traffic left where it is cached, or too big), queued instead: " +
                        items.joinToString(", ") { describe(it) }
            },
        ).joinToString(". ").ifEmpty { "Nothing to download" }
        return ResponseEntity.status(org.springframework.http.HttpStatus.SEE_OTHER)
            .header(org.springframework.http.HttpHeaders.LOCATION, "./progress?message=" + urlEncode(message)).build()
    }

    /**
     * Uploads a file of a Mediathek ([MediathekSearch]) to the library, as the episode [episodeNumber] ("S01E05") of the
     * series or as the movie [remoteMediaId]. Only takes files of the public broadcasters.
     */
    @PostMapping("/boat/mediathek")
    fun downloadFromMediathek(
        @RequestParam(value = "u") uri: String,
        @RequestParam(value = "t") title: String,
        @RequestParam(value = "mid") remoteMediaId: String,
        @RequestParam(value = "mt") mediaTypeString: String,
        @RequestParam(value = "my", required = false) mediaYear: Int? = null,
        @RequestParam(value = "e", required = false) episodeNumber: String? = null,
        @RequestParam(value = "sub", required = false) subtitleUri: String? = null,
        @RequestParam(value = "size", required = false) sizeInBytes: Long? = null,
        /** The language of the sound, two letters. */
        @RequestParam(value = "l", required = false) language: String? = null,
    ): ResponseEntity<String> {
        fun refused(reason: String) = ResponseEntity.badRequest().contentType(MediaType.TEXT_PLAIN).body(reason)
        if (!MediathekLinks.isVideoFile(uri)) return refused("u is no file of a public broadcaster")
        val mediaType = parseMediaType(mediaTypeString) ?: return refused("mt is no media type")
        val numbers = episodeNumber?.let { EPISODE_NUMBER.matchEntire(it.trim()) }?.destructured?.let { (season, episode) -> season.toInt() to episode.toInt() }
        if (mediaType == boat.media.MediaType.Series && numbers == null) return refused("e is no episode like S01E05")
        val spoken = language?.takeIf { it in MediathekLanguage.NAMES }
        // marked only if the original language is known and another one
        val original = spoken?.let { mediaProxyService.originalLanguageOf(remoteMediaId, mediaType) }
        val name = MediathekSearch.releaseName(
            title, mediaYear, numbers?.first, numbers?.second, MediathekLinks.heightOf(uri), spoken, isDubbed = original != null && original != spoken,
        )
        val file = SearchHit.of(uri, sizeInBytes ?: 0).copy(source = "Mediathek", name = name, isVerified = true)
        val added = transferCommands.addTorrentToTransfer(file, remoteMediaId, mediaType, subtitleUri?.takeIf(MediathekLinks::isSubtitle))
        jobs.requestSync()
        val message = if (added) "Added $name" else "$name can't be added"
        return ResponseEntity.status(org.springframework.http.HttpStatus.SEE_OTHER)
            .header(org.springframework.http.HttpHeaders.LOCATION, "./progress?message=" + urlEncode(message)).build()
    }

    /** Queues the title of a torrent which can't be added now, the queue looks for it again later. */
    private fun queueInstead(torrent: SearchHit, mediaId: String?, mediaType: boat.media.MediaType?): MediaItem {
        val name = torrent.releaseName
        val mediaItem = mediaId?.let { mediaProxyService.findByRemoteMediaId(it, name, mediaType) }
            ?: MovieNameParser.parseMovieName(name).let { (title, year) -> MediaItem(title = title, year = year, type = mediaType, id = mediaId) }
        logger.info("[{}] can't be downloaded now, queued {}", name, mediaItem)
        queueService.add(mediaItem)
        return mediaItem
    }
}
