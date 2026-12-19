package boat.web

import boat.core.Workers
import boat.jobs.DownloadMonitor
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.queue.QueueService
import boat.library.LibraryIndex
import boat.download.TransferCommands
import boat.rename.MovieNameParser
import boat.search.SearchHit
import boat.releases.ReleaseNames
import boat.releases.ReleaseNames.removeSpecialCharacters
import boat.search.TorrentSearchEngineService
import boat.core.LoggerDelegate
import boat.web.TitleQueries.splitSeasonEpisode
import boat.web.SubscriptionController.Companion.subscribeLink
import boat.web.WebPages.POSTER_HOSTS
import boat.web.WebPages.mediaDatabaseLink
import boat.web.WebPages.parseMediaType
import boat.web.WebPages.switchToProgress
import boat.web.WebPages.switchToSearch
import boat.web.WebPages.switchToSearchList
import boat.web.WebPages.urlEncode
import boat.web.WebPages.webPage
import org.apache.logging.log4j.util.Strings
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.body
import kotlinx.html.br
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.head
import kotlinx.html.hiddenInput
import kotlinx.html.html
import kotlinx.html.img
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.resetInput
import kotlinx.html.stream.createHTML
import kotlinx.html.submitInput
import kotlinx.html.textInput
import java.nio.charset.StandardCharsets
import java.util.Base64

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
) {

    companion object {
        private val logger by LoggerDelegate()

        /** A media search with at most this many results shows their posters, more would make the page long and slow. */
        const val MAX_RESULTS_WITH_POSTER = 3

        /** The poster of a media item to show, null if it has none or it is not on one of the [POSTER_HOSTS]. */
        internal fun posterUrl(mediaItem: MediaItem): String? =
            mediaItem.posterUrl?.takeIf { url -> POSTER_HOSTS.any { url.startsWith("$it/") } }
    }

    @GetMapping("/")
    fun index(): String {
        return "Greetings from Spring Boot!"
    }

    @GetMapping("/search")
    fun searchRedirect(): String = createHTML(prettyPrint = false).html {
        head { meta { httpEquiv = "Refresh"; content = "0; url=./boat/search" } }
        body { p { +"Please follow "; a(href = "./boat/search") { +"this link" }; +"." } }
    }

    /** Not linked from the other pages. */
    @GetMapping("/boat/direct")
    fun direct(): String = webPage {
        h2 { +"Here to serve you" }
        form(action = "./download", method = FormMethod.post) {
            target = "_blank"
            +"Direct download URL (multiple seperate by comma):"
            br()
            textInput(name = "dd")
            br()
            resetInput { value = "Reset" }
            +" "
            submitInput { value = "Download" }
        }
        br()
        switchToSearch()
        switchToSearchList()
        switchToProgress()
    }

    @GetMapping("/boat/search")
    fun search(): String = webPage {
        h2 { +"Here to serve you" }
        form(action = "./query", method = FormMethod.get) {
            target = "_blank"
            +"Title:"
            br()
            textInput(name = "qq")
            br()
            resetInput { value = "Reset" }
            +" "
            submitInput { value = "Search" }
        }
        br()
        switchToSearchList()
        switchToProgress()
    }

    /**
     * Media aware search flow:
     * 1. qq: look up the title via [MediaProxyService] and let the user pick a media item
     * 2. t (+ y) + mid + mt: check for already downloaded files of the selected media item
     * 3. q + mid + mt: search torrents, download links carry the remote media id (e.g. {tmdb-123}) and media type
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
    ): String {
        val startTime = System.currentTimeMillis()
        val mediaId = remoteMediaId?.ifBlank { null }
        val mediaType = parseMediaType(mediaTypeString)
        val season = selectedSeason?.takeIf { it > 0 }
        val mediaYear = selectedMediaYear ?: selectedYear
        val midParam = (if (mediaId != null) "&mid=" + urlEncode(mediaId) else "") + (mediaType?.let { "&mt=${it.name}" } ?: "") +
                (mediaYear?.let { "&my=$it" } ?: "")
        return if (!searchString.isNullOrBlank()) {
            torrentResults(searchString, mediaId, mediaType, mediaYear, startTime)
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
            val existingFiles = libraryIndex.findExistingFilesOf(cleanedTitle, mediaId, season, episode)
            if (existingFiles.isNotEmpty()) {
                webPage {
                    subscribe()
                    +"We already found some files:"
                    existingFiles.forEach { br(); +it }
                    br()
                    +"Still want to search? "
                    a(href = "?q=" + urlEncode(torrentSearchString) + midParam) { +"Yes" }
                }
            } else {
                torrentResults(torrentSearchString, mediaId, mediaType, mediaYear, startTime, subscribe)
            }
        } else if (!mediaSearchString.isNullOrBlank()) {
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
            webPage {
                +(if (mediaItems.isEmpty()) "No media found." else "Select a title:")
                br()
                mediaItems.forEachIndexed { index, item ->
                    mediaItemLine(item, seasonCounts[index], preselected, withPoster = mediaItems.size <= MAX_RESULTS_WITH_POSTER)
                }
            }
        } else {
            webPage { +"Error: nothing to search" }
        }
    }

    /** The torrents [searchString] finds, below the search form to change it and [header]. */
    private fun torrentResults(
        searchString: String, mediaId: String?, mediaType: boat.media.MediaType?, mediaYear: Int?, startTime: Long,
        header: FlowContent.() -> Unit = {},
    ): String {
        val torrentList = torrentSearchEngineService.searchTorrents(searchString, mediaProxyService.seriesImdbIdOf(mediaId, mediaType), mediaYear)
        logger.info(
            "Took: [{}]ms for [{}]{} found [{}]", System.currentTimeMillis() - startTime, searchString,
            mediaId ?: "", torrentList.size
        )
        return webPage {
            header()
            torrentSearchForm(searchString, mediaId, mediaType, mediaYear)
            torrentList.forEach { searchHitEntry(it, mediaId, mediaType, mediaYear) }
        }
    }

    /** The torrent search string to change before searching again, the media item (if any) stays with the downloads. */
    private fun FlowContent.torrentSearchForm(searchString: String, mediaId: String?, mediaType: boat.media.MediaType?, mediaYear: Int? = null) {
        form(action = "./query", method = FormMethod.get) {
            textInput(name = "q") { value = searchString }
            mediaId?.let { hiddenInput(name = "mid") { value = it } }
            mediaType?.let { hiddenInput(name = "mt") { value = it.name } }
            mediaYear?.let { hiddenInput(name = "my") { value = "$it" } }
            +" "
            submitInput { value = "Search torrents" }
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
        // a search with a season (and episode) like "Dobi S05E11" searches exactly that
        val titleLink = if (mediaItem.type == boat.media.MediaType.Series && preselected != null) {
            "$searchLink&s=${preselected.first}" + (preselected.second?.let { "&e=$it" } ?: "")
        } else searchLink
        fun FlowContent.line() {
            a(href = titleLink) {
                +(mediaItem.title +
                        (mediaItem.year?.let { " ($it)" } ?: "") +
                        (mediaItem.type?.let { " [$it]" } ?: "") +
                        (mediaItem.id?.let { " $it" } ?: "") +
                        (preselected?.takeIf { mediaItem.type == boat.media.MediaType.Series }
                            ?.let { " S%02d".format(it.first) + (it.second?.let { e -> "E%02d".format(e) } ?: "") } ?: ""))
            }
            mediaItem.databaseUrl()?.let { +" "; mediaDatabaseLink(it) }
            if (seasonCount != null && seasonCount > 0) {
                (1..seasonCount).forEach { season -> +" "; a(href = "$searchLink&s=$season") { +"S$season" } }
            }
        }
        // a small poster left of the title, it also selects the title. No referrer: the poster hosts don't need to know what was searched
        val poster = posterUrl(mediaItem)?.takeIf { withPoster }
        if (poster == null) {
            line()
            br()
        } else {
            div(classes = "media-result") {
                a(href = titleLink) {
                    img(src = poster, alt = "", classes = "poster") { attributes["loading"] = "lazy"; attributes["referrerpolicy"] = "no-referrer" }
                }
                div { line() }
            }
        }
    }

    /** Only POST, a GET could come from a link a native app hands to the browser (see [boat.security.CrossSiteRequestFilter]). */
    @PostMapping("/boat/download")
    fun downloadTorrentToMultifileHoster(
        @RequestParam(value = "d", required = false) downloadUri: String?,
        @RequestParam(value = "dd", required = false) directDownloadUri: String?,
        @RequestParam(value = "mid", required = false) remoteMediaId: String?,
        @RequestParam(value = "mt", required = false) mediaTypeString: String?,
    ): ResponseEntity<String> {
        val uris = if (Strings.isNotEmpty(downloadUri)) {
            val decoded = runCatching { String(Base64.getUrlDecoder().decode(downloadUri!!.trim()), StandardCharsets.UTF_8) }.getOrNull()
                ?: return ResponseEntity.badRequest().contentType(MediaType.TEXT_PLAIN).body("d is not Base64")
            listOf(decoded)
        } else {
            // a comma separated list of urls
            directDownloadUri.orEmpty().split(",").map { it.trim() }
        }
        // the link only has the magnet: a cached torrent without seeders can only come from the hoster which has it
        val torrentsToBeDownloaded = torrentSearchEngineService.refreshCacheStateAndStats(uris.filter { it.isNotBlank() }.map { SearchHit.of(it) })
        val mediaId = remoteMediaId?.ifBlank { null }
        val mediaType = parseMediaType(mediaTypeString)
        val queued = torrentsToBeDownloaded.filterNot { transferCommands.addTorrentToTransfer(it, mediaId, mediaType) }
            .map { queueInstead(it, mediaId, mediaType) }
        // the sync job sends them to the hoster, not this request (docs/adr/0001-concurrency.md)
        jobs.requestSync()
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(webPage {
            if (queued.isNotEmpty()) {
                b { +"no hoster can take it now (cached without seeders and no traffic left where it is cached, or too big), queued instead: $queued" }
                br()
            }
            switchToProgress()
        })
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
