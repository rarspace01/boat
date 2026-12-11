package boat

import boat.info.MediaProxyService
import boat.info.CloudFileService
import boat.info.CloudService
import boat.info.findExistingFilesOf
import boat.info.MediaItem
import boat.info.QueueService
import boat.model.QueueEntry
import boat.model.Transfer
import boat.model.TransferStatus
import boat.multifileHoster.MultifileHosterService
import boat.rename.MovieNameParser
import boat.services.ConfigurationService
import boat.services.TransferService
import boat.torrent.Torrent
import boat.torrent.TorrentHelper
import boat.torrent.TorrentHelper.humanReadableByteCountBinary
import boat.torrent.TorrentHelper.removeSpecialCharacters
import boat.torrent.TorrentSearchEngineService
import boat.utilities.LoggerDelegate
import boat.utilities.Parallel
import boat.utilities.Parallel.await
import boat.utilities.PropertiesHelper
import com.google.gson.Gson
import jakarta.servlet.http.HttpServletResponse
import org.apache.logging.log4j.util.Strings
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.HttpMediaTypeNotAcceptableException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils
import java.lang.management.ManagementFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.*
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.system.exitProcess

@RestController
class BoatController @Autowired constructor(
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val cloudService: CloudService,
    private val mediaProxyService: MediaProxyService,
    private val multifileHosterService: MultifileHosterService,
    private val queueService: QueueService,
    private val cloudFileService: CloudFileService,
    private val transferService: TransferService,
    private val configurationService: ConfigurationService,
) {

    companion object {
        /** The titles of older entries and of releases are not from TMDB/TVDB, so everything is escaped. */
        internal fun queueHtml(queue: List<MediaItem>): String {
            val clearButton = if (queue.isEmpty()) "" else
                """ <form method="post" action="./queueClear" class="transfer-control" onsubmit="$CONFIRM_CLEAR_QUEUE_SCRIPT">""" +
                        """<button type="submit">Clear queue</button></form>"""
            return "<br/>Queue [${queue.size}]:$clearButton" + queue.joinToString(separator = "") {
                "<br/>" + HtmlUtils.htmlEscape(describe(it, yearInBrackets = true)) + mediaIdHtml(it) +
                        """ <form method="post" action="./queueRemove" class="transfer-control">""" +
                        """<input type="hidden" name="id" value="${HtmlUtils.htmlEscape(QueueEntry.idOf(it))}">""" +
                        """<button type="submit" title="remove">🗑</button></form>"""
            }
        }

        /** The id of the title, e.g. {tmdb-27205}, as a link to its page if it is one of TMDB or TVDB, empty if the entry has none. */
        private fun mediaIdHtml(mediaItem: MediaItem): String {
            val id = mediaItem.id?.takeIf { it.isNotBlank() } ?: return ""
            val escapedId = HtmlUtils.htmlEscape(id)
            return " " + (mediaDatabaseUrl(mediaItem)?.let {
                "<a href=\"${HtmlUtils.htmlEscape(it)}\" target=\"_blank\" rel=\"noopener noreferrer\">$escapedId</a>"
            } ?: escapedId)
        }

        private fun describe(mediaItem: MediaItem, yearInBrackets: Boolean = false): String =
            mediaItem.title + (mediaItem.year?.let { if (yearInBrackets) " [$it]" else " ($it)" } ?: "") +
                    (mediaItem.type?.takeIf { it != boat.info.MediaType.Other }?.let { " [$it]" } ?: "") +
                    (mediaItem.season?.let { " S%02d".format(it) + (mediaItem.episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "")

        /** More lines than this are rather a pasted document than a list of titles. */
        const val MAX_SEARCH_LIST_LINES = 100

        /** A media search with at most this many results shows their posters, more would make the page long and slow. */
        const val MAX_RESULTS_WITH_POSTER = 3

        /** The hosts the posters may come from, the Content-Security-Policy allows images only from them ([SecurityConfiguration]). */
        val POSTER_HOSTS = listOf("https://image.tmdb.org", "https://artworks.thetvdb.com")

        /** The poster of a media item to show, null if it has none or it is not on one of the [POSTER_HOSTS]. */
        internal fun posterUrl(mediaItem: MediaItem): String? =
            mediaItem.posterUrl?.takeIf { url -> POSTER_HOSTS.any { url.startsWith("$it/") } }
        /** Every selected title is a form parameter, see server.tomcat.max-parameter-count. */
        const val MAX_SEARCH_LIST_LINES_ADMIN = 1000

        private fun maxSearchListLines(authentication: Authentication?): Int =
            if (AdminController.isAdmin(authentication)) MAX_SEARCH_LIST_LINES_ADMIN else MAX_SEARCH_LIST_LINES
        private const val MAX_TITLE_LENGTH = 200
        private const val PARALLEL_LOOKUPS = 8
        private val webPagePattern = "<!doctype|<html[\\s>]".toRegex(RegexOption.IGNORE_CASE)
        private val codePattern = "[<>{}]|://|;$|^//".toRegex()
        private val remoteMediaIdPattern = "\\{(tmdb|tvdb)-\\d+}".toRegex()
        private val gson = Gson()

        /** False for lines of markup, scripts and urls. They are not searched, the search would ignore the punctuation and find a title for a tag. */
        internal fun isPlausibleTitle(line: String): Boolean =
            line.length <= MAX_TITLE_LENGTH && line.any { it.isLetterOrDigit() } && !codePattern.containsMatchIn(line)

        /** A title of the preview as the value of its checkbox. */
        internal fun encodeSelection(mediaItem: MediaItem): String {
            val selection = MediaItem(
                title = mediaItem.title, originalTitle = mediaItem.originalTitle, year = mediaItem.year,
                type = mediaItem.type, id = mediaItem.id, season = mediaItem.season, episode = mediaItem.episode,
            )
            return Base64.getUrlEncoder().encodeToString(gson.toJson(selection).toByteArray(StandardCharsets.UTF_8))
        }

        /** Null unless it is a movie or series with its TMDB/TVDB id. */
        internal fun decodeSelection(value: String): MediaItem? = runCatching {
            val item = gson.fromJson(String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8), MediaItem::class.java)
            // gson doesn't care that the title can't be null
            val title: String? = item.title
            item.takeIf {
                !title.isNullOrBlank() && (it.type == boat.info.MediaType.Movie || it.type == boat.info.MediaType.Series) &&
                        it.id?.matches(remoteMediaIdPattern) == true &&
                        (it.season == null || (it.type == boat.info.MediaType.Series && it.season in 1..99 && (it.episode == null || it.episode in 1..999))) &&
                        (it.episode == null || it.season != null)
            }?.let {
                MediaItem(title = it.title, originalTitle = it.originalTitle, year = it.year, type = it.type, id = it.id, season = it.season, episode = it.episode)
            }
        }.getOrNull()

        private val logger by LoggerDelegate()
        const val BREAK_LINK_HTML = "  <br>\n"
        private val trailingYearPattern = "^(.+?)[\\s.(\\[]+((?:19|20)[0-9]{2})[)\\]]?$".toRegex()

        /**
         * Splits a line of the search list into title and year, a trailing year ("Daca 1984", "Daca (2021)") is used as
         * year. Null for a blank line.
         */
        internal fun splitSearchListEntry(line: String): Pair<String, Int?>? {
            val entry = line.trim()
            if (entry.isEmpty()) return null
            val match = trailingYearPattern.find(entry)
            val year = match?.groupValues?.get(2)?.toInt()?.takeIf { it <= Calendar.getInstance().get(Calendar.YEAR) + 1 }
            return (if (year != null) match.groupValues[1].trim() else entry) to year
        }

        // "S07" or "Season 7" at the end of a line
        private val trailingSeasonPattern = "(?i)^(.+?)[\\s.\\-]+[(\\[]?(?:S([0-9]{2})|Season[\\s.]*([0-9]{1,2}))[)\\]]?$".toRegex()

        /** Splits "Title S07" into the title and the season, null if the line names none. */
        internal fun splitSeason(line: String): Pair<String, Int>? {
            val match = trailingSeasonPattern.find(line.trim()) ?: return null
            val season = (match.groupValues[2].ifEmpty { match.groupValues[3] }).toInt()
            return if (season > 0) match.groupValues[1].trim() to season else null
        }

        // "S05E11", "S05", "Season 5" or "5x11" at the end of a search
        private val trailingSeasonEpisodePattern = ("(?i)^(.+?)[\\s._\\-]+[(\\[]?(?:S([0-9]{1,2})(?:[\\s._\\-]?E([0-9]{1,3}))?|Season[\\s._]*([0-9]{1,2})|([0-9]{1,2})x([0-9]{1,3}))[)\\]]?$").toRegex()

        /** The title, season and episode (if there is one) of a search like "Dobi S05E11" or "Dobi S05", null if it names no season. */
        internal fun splitSeasonEpisode(query: String): Triple<String, Int, Int?>? {
            val match = trailingSeasonEpisodePattern.find(query.trim()) ?: return null
            val groups = match.groupValues
            val season = (groups[2].ifEmpty { groups[4].ifEmpty { groups[5] } }).toInt()
            val episode = groups[3].ifEmpty { groups[6] }.toIntOrNull()
            return if (season > 0 && episode != 0) Triple(groups[1].trim(), season, episode) else null
        }

        /** The page of a title at TMDB or TVDB, from its id like `{tmdb-27205}`. */
        internal fun mediaDatabaseUrl(mediaItem: MediaItem): String? {
            val match = Regex("\\{(tmdb|tvdb)-(\\d+)}", RegexOption.IGNORE_CASE).find(mediaItem.id ?: return null) ?: return null
            val (provider, id) = match.destructured
            val isSeries = mediaItem.type == boat.info.MediaType.Series
            return when (provider.lowercase()) {
                "tmdb" -> "https://www.themoviedb.org/${if (isSeries) "tv" else "movie"}/$id"
                else -> "https://thetvdb.com/dereferrer/${if (isSeries) "series" else "movie"}/$id"
            }
        }

        private fun parseMediaType(mediaType: String?): boat.info.MediaType? {
            return boat.info.MediaType.entries.firstOrNull { it.name.equals(mediaType, ignoreCase = true) }
        }

        /** The scripts of the pages are confirmations, the Content-Security-Policy allows them by their hashes ([SecurityConfiguration]). */
        const val CONFIRM_DELETE_SCRIPT = "return confirm('Delete this transfer and its files on the multifilehoster?')"

        const val CONFIRM_OTHER_YEAR_SCRIPT = "return confirm('The year in the name of this release is not the one of the selected title, it is probably another title. Download anyway?')"

        const val CONFIRM_CLEAR_QUEUE_SCRIPT = "return confirm('Remove all entries from the queue?')"

        /**
         * Restart and delete buttons of a transfer on the info page, not while it is uploading to the drive.
         */
        internal fun transferControls(transfer: Transfer): String {
            if (transfer.transferStatus == TransferStatus.UPLOADING_TO_DRIVE) return ""
            val id = HtmlUtils.htmlEscape(transfer.id)
            return """ <form method="post" action="./transferRestart" class="transfer-control">""" +
                    """<input type="hidden" name="id" value="$id"><button type="submit" title="restart">↻</button></form>""" +
                    """<form method="post" action="./transferDelete" class="transfer-control" """ +
                    """onsubmit="$CONFIRM_DELETE_SCRIPT">""" +
                    """<input type="hidden" name="id" value="$id"><button type="submit" title="delete">🗑</button></form>"""
        }
    }

    private val switchToProgress = "<a href=\"./info\">Show Progress</a> "
    private val switchToSearchList = "<a href=\"./searchList\">Search a List</a> "
    private val switchToSearch = "<a href=\"./search\">Search a single Title</a> "

    private val backToSearchButton = "<form action=\"./search\" method=\"get\"><button type=\"submit\">Back to search</button></form>\n"

    private val htmlHeader = """<!DOCTYPE html>
<html>
<head>
<meta name="viewport" content="width=device-width, initial-scale=1">
<style>
    body { font-size: 1.5em; overflow-wrap: break-word; word-wrap: break-word; }
    input[type="text"], textarea { font-size: 1em; width: 95%; box-sizing: border-box; }
    form.transfer-control, form.download { display: inline; margin-left: 4px; }
    div.media-result { display: flex; align-items: center; gap: 0.5em; margin: 0.3em 0; }
    img.poster { display: block; height: 5em; width: auto; }
    @media (min-width: 800px) {
        body { font-size: 1em; }
        input[type="text"], textarea { width: auto; }
    }
</style>
</head>
<body>
"""

    private val htmlFooter = """</body>
</html>
"""

    @GetMapping("/")
    fun index(): String {
        return "Greetings from Spring Boot!"
    }

    @ResponseBody
    @ExceptionHandler(HttpMediaTypeNotAcceptableException::class)
    fun handleHttpMediaTypeNotAcceptableException(): String {
        return "acceptable MIME type:" + MediaType.TEXT_HTML
    }

    @GetMapping("/search")
    fun searchRedirect(): String {
        return """<html>
<head>
  <meta http-equiv="Refresh" content="0; url=./boat/search" />
</head>
<body>
  <p>Please follow <a href="./boat/search">this link</a>.</p>
</body>
</html>
"""
    }

    /** Not linked from the other pages. */
    @GetMapping("/boat/direct")
    fun direct(): String {
        return htmlHeader + """
<h2>Here to serve you</h2>
<form action="./download" target="_blank" method="POST">
  Direct download URL (multiple seperate by comma):<br>
  <input type="text" name="dd" value="">
$BREAK_LINK_HTML  <input type="reset" value="Reset">
  <input type="submit" value="Download">
</form>
<br/>
$switchToSearch$switchToSearchList$switchToProgress""" + htmlFooter
    }

    @GetMapping("/boat/searchList")
    fun searchList(authentication: Authentication? = null): String {
        return htmlHeader + """
<h2>Here to serve you</h2>
<form action="./queueList" target="_blank" method="POST">
Titles (one per line, at most ${maxSearchListLines(authentication)}), a series optionally with a season like S02, you select what is queued on the next page:<br>
<textarea id="qqq" name="qqq" rows="25" cols="25">
</textarea>
$BREAK_LINK_HTML  <input type="reset" value="Reset">
  <input type="submit" value="Preview">
</form>
<br/>
$switchToSearch${switchToProgress}""" + htmlFooter
    }

    /**
     * Shows the movie or series of every line of a list (one title per line, optionally with its year). Nothing is
     * queued before [queueConfirm] gets the selected ones.
     *
     * Looking up a long list takes minutes, so the page is written while it happens: a row as soon as its line is looked
     * up, in the order of the list. A connection which is silent that long would be closed by a proxy. It is written to
     * the response on the request thread, an asynchronous answer would have a timeout of its own.
     */
    @PostMapping("/boat/queueList")
    fun queueList(
        @RequestParam(value = "qqq", required = false) searchList: String?,
        response: HttpServletResponse,
        authentication: Authentication? = null,
    ) {
        response.contentType = "text/html;charset=UTF-8"
        // nginx collects an answer before it passes it on unless told otherwise
        response.setHeader("X-Accel-Buffering", "no")
        val page = response.writer

        val maxLines = maxSearchListLines(authentication)
        val lines = searchList.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val error = when {
            lines.isEmpty() -> "nothing to search"
            webPagePattern.containsMatchIn(searchList.orEmpty()) -> "this is the source of a web page, not a list of titles"
            lines.size > maxLines -> "${lines.size} lines, at most $maxLines titles at once"
            else -> null
        }
        if (error != null) {
            page.write(htmlHeader + "Error: $error" + htmlFooter)
            return
        }

        val (titles, noTitles) = lines.partition { isPlausibleTitle(it) }
        page.write(htmlHeader + "Looking up ${titles.size} title(s), the button to queue them follows after the last one.<br/>\n" +
                "<form method=\"post\" action=\"./queueConfirm\">\n")
        page.flush()
        val executor = Executors.newFixedThreadPool(PARALLEL_LOOKUPS)
        var found = 0
        try {
            val lookups = titles.map { line ->
                line to executor.submit<MediaItem?> { lookUp(line) }
            }
            val shown = HashSet<List<Any?>>()
            for ((line, lookup) in lookups) {
                val item = runCatching { lookup.get() }
                    .onFailure { logger.warn("couldn't look up [{}]", line, it) }
                    .getOrNull()
                    ?.takeIf { decodeSelection(encodeSelection(it)) != null }
                if (item == null) {
                    page.write("Not found, not queued: <a href=\"./query?qq=${urlEncode(line)}\" target=\"_blank\">${HtmlUtils.htmlEscape(line)}</a><br/>\n")
                } else if (shown.add(listOf(item.id, item.type, item.season, item.episode))) {
                    found++
                    page.write("<label><input type=\"checkbox\" name=\"item\" value=\"${encodeSelection(item)}\" checked> " +
                            HtmlUtils.htmlEscape(describe(item)) + "</label>" +
                            (mediaDatabaseUrl(item)?.let { " " + mediaDatabaseLink(it) } ?: "") + "<br/>\n")
                }
                // true if the browser is gone, the rest doesn't have to be looked up then
                if (page.checkError()) return
            }
        } finally {
            executor.shutdownNow()
        }
        if (noTitles.isNotEmpty()) page.write("${noTitles.size} line(s) skipped which are no titles.<br/>\n")
        page.write(if (found > 0) "<input type=\"submit\" value=\"Queue selected\">\n" else "Nothing to queue.<br/>\n")
        page.write("</form>\n<br/>$switchToSearchList$switchToProgress" + htmlFooter)
    }

    /** The movie or series of a line, with the season and episode if the line names one of a series. */
    private fun lookUp(line: String): MediaItem? {
        fun find(text: String) = splitSearchListEntry(text)?.let { (title, year) -> mediaProxyService.findExactMatch(title, year) }
        splitSeasonEpisode(line)?.let { (title, season, episode) ->
            find(title)?.takeIf { it.type == boat.info.MediaType.Series }
                ?.let { return MediaItem(it.title, it.originalTitle, it.year, it.type, it.id, season, episode) }
        }
        // no series of that name, the season might be part of the title
        return find(line)
    }

    /** Queues the titles selected on the preview of [queueList]. */
    @PostMapping("/boat/queueConfirm")
    fun queueConfirm(
        @RequestParam(value = "item", required = false) selections: List<String>?,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        val mediaItems = selections.orEmpty().take(maxSearchListLines(authentication)).mapNotNull { decodeSelection(it) }
        queueService.addAll(mediaItems)
        logger.info("queued {} titles of a list: {}", mediaItems.size, mediaItems)
        return redirectToInfo("queued ${mediaItems.size} title(s)")
    }

    @PostMapping("/boat/queueRemove")
    fun removeFromQueue(@RequestParam(value = "id") id: String): ResponseEntity<Void> {
        logger.info("remove from queue request received: {}", id)
        queueService.removeById(id)
        return redirectToInfo("removed $id from the queue")
    }

    @PostMapping("/boat/queueClear")
    fun clearQueue(): ResponseEntity<Void> {
        val removed = queueService.clear()
        logger.info("cleared the queue, {} entries removed", removed)
        return redirectToInfo("removed $removed entries from the queue")
    }

    private fun mediaDatabaseLink(url: String): String =
        "<a href=\"${HtmlUtils.htmlEscape(url)}\" target=\"_blank\" rel=\"noopener noreferrer\">${if (url.contains("themoviedb")) "TMDB" else "TVDB"}</a>"

    /**
     * A title to select: the link of the title does the search for the whole series or the movie, then the link to the
     * page of the title at TMDB or TVDB (to check it is the one), and for a series the seasons to search for.
     */
    private fun mediaItemLine(mediaItem: MediaItem, seasonCount: Int?, preselected: Pair<Int, Int?>? = null, withPoster: Boolean = false): String {
        val itemMidParam = (mediaItem.id?.let { "&mid=" + urlEncode(it) } ?: "") + (mediaItem.type?.let { "&mt=${it.name}" } ?: "")
        // the year of a movie is part of the search, the one of a series only rates the releases (most have none in their name)
        val itemYearParam = mediaItem.year?.let { if (mediaItem.type == boat.info.MediaType.Movie) "&y=$it" else "&my=$it" } ?: ""
        val searchLink = "?t=" + urlEncode(mediaItem.title) + itemYearParam + itemMidParam
        // a search with a season (and episode) like "Dobi S05E11" searches exactly that
        val titleLink = if (mediaItem.type == boat.info.MediaType.Series && preselected != null) {
            "$searchLink&s=${preselected.first}" + (preselected.second?.let { "&e=$it" } ?: "")
        } else searchLink
        val line = StringBuilder()
        // a small poster left of the title, it also selects the title. No referrer: the poster hosts don't need to know what was searched
        val poster = posterUrl(mediaItem)?.takeIf { withPoster }
        poster?.let {
            line.append("<div class=\"media-result\"><a href=\"$titleLink\"><img class=\"poster\" src=\"${HtmlUtils.htmlEscape(it)}\" alt=\"\" loading=\"lazy\" referrerpolicy=\"no-referrer\"></a><div>")
        }
        line.append("<a href=\"$titleLink\">" + HtmlUtils.htmlEscape(mediaItem.title) +
                (mediaItem.year?.let { " ($it)" } ?: "") +
                (mediaItem.type?.let { " [$it]" } ?: "") +
                (mediaItem.id?.let { " " + HtmlUtils.htmlEscape(it) } ?: "") +
                (preselected?.takeIf { mediaItem.type == boat.info.MediaType.Series }?.let { " S%02d".format(it.first) + (it.second?.let { e -> "E%02d".format(e) } ?: "") } ?: "") + "</a>")
        mediaDatabaseUrl(mediaItem)?.let { line.append(" ").append(mediaDatabaseLink(it)) }
        if (seasonCount != null && seasonCount > 0) {
            line.append(" ")
            line.append((1..seasonCount).joinToString(" ") { season -> "<a href=\"$searchLink&s=$season\">S$season</a>" })
        }
        return line.append(if (poster != null) "</div></div>\n" else "<br/>\n").toString()
    }

    @GetMapping("/boat/search")
    fun search(): String {
        return htmlHeader + """
<h2>Here to serve you</h2>

<form action="./query" target="_blank" method="GET">
  Title:<br>
  <input type="text" name="qq" value="">
$BREAK_LINK_HTML  <input type="reset" value="Reset">
  <input type="submit" value="Search">
</form>
<br/>
$switchToSearchList$switchToProgress""" + htmlFooter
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
            val torrentList = torrentSearchEngineService.searchTorrents(searchString, mediaProxyService.seriesImdbIdOf(mediaId, mediaType), mediaYear)
            logger.info(
                "Took: [{}]ms for [{}]{} found [{}]", System.currentTimeMillis() - startTime, searchString,
                mediaId ?: "", torrentList.size
            )
            htmlHeader + torrentSearchForm(searchString, mediaId, mediaType, mediaYear) + torrentList.joinToString(separator = "") { it.toHtml(mediaId, mediaType, mediaYear) } + htmlFooter
        } else if (!selectedTitle.isNullOrBlank()) {
            val cleanedTitle = removeSpecialCharacters(selectedTitle)
            val episode = selectedEpisode?.takeIf { it > 0 && season != null }
            val torrentSearchString = cleanedTitle + (selectedYear?.let { " $it" } ?: "") + (season?.let { " S%02d".format(it) + (episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "")
            // like the queue: of a season only the files of that season (and episode) count
            val existingFiles = cloudService.findExistingFilesOf(cleanedTitle, mediaId, season, episode)
            if (existingFiles.isNotEmpty()) {
                htmlHeader + ("We already found some files:<br/>" + existingFiles.joinToString("<br/>") { HtmlUtils.htmlEscape(it) }
                        + "<br/>Still want to search? <a href=\"?q=" + urlEncode(torrentSearchString) + midParam + "\">Yes</a>") + htmlFooter
            } else {
                searchTorrents(null, null, null, torrentSearchString, mediaId, mediaType?.name, null, mediaYear)
            }
        } else if (!mediaSearchString.isNullOrBlank()) {
            // "Dobi S05E11" is a series with a season and an episode, not a title the databases know
            val seasonEpisode = splitSeasonEpisode(mediaSearchString)
            val seriesOfSeasonSearch = seasonEpisode?.let { (title, _, _) ->
                mediaProxyService.searchWithTrailingYear(title).filter { it.type == boat.info.MediaType.Series }
            }.orEmpty()
            val preselected = seasonEpisode?.takeIf { seriesOfSeasonSearch.isNotEmpty() }?.let { it.second to it.third }
            val mediaItems = if (preselected != null) seriesOfSeasonSearch else mediaProxyService.searchWithTrailingYear(mediaSearchString)
            logger.info(
                "Took: [{}]ms for media search [{}] found [{}]", System.currentTimeMillis() - startTime,
                mediaSearchString, mediaItems.size
            )
            // the searches don't tell the number of seasons of a series, its details do
            // in parallel on threads of their own, not on the common pool (cores - 1 threads, the requests only wait)
            val seasonCounts = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                mediaItems.map { executor.submit<Int?> { mediaProxyService.seasonCountOf(it) } }.map { it.get() }
            }
            val mediaList = mediaItems.indices.joinToString(separator = "") { index -> mediaItemLine(mediaItems[index], seasonCounts[index], preselected, withPoster = mediaItems.size <= MAX_RESULTS_WITH_POSTER) }
            htmlHeader + (if (mediaItems.isEmpty()) "No media found.<br/>" else "Select a title:<br/>$mediaList") +
                    htmlFooter
        } else {
            htmlHeader + "Error: nothing to search" + htmlFooter
        }
    }

    /** The torrent search string to change before searching again, the media item (if any) stays with the downloads. */
    private fun torrentSearchForm(searchString: String, mediaId: String?, mediaType: boat.info.MediaType?, mediaYear: Int? = null): String =
        "<form action=\"./query\" method=\"GET\">\n" +
                "  <input type=\"text\" name=\"q\" value=\"${HtmlUtils.htmlEscape(searchString)}\">\n" +
                (mediaId?.let { "  <input type=\"hidden\" name=\"mid\" value=\"${HtmlUtils.htmlEscape(it)}\">\n" } ?: "") +
                (mediaType?.let { "  <input type=\"hidden\" name=\"mt\" value=\"${it.name}\">\n" } ?: "") +
                (mediaYear?.let { "  <input type=\"hidden\" name=\"my\" value=\"$it\">\n" } ?: "") +
                "  <input type=\"submit\" value=\"Search torrents\">\n</form>\n"

    private fun urlEncode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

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
        val torrentsToBeDownloaded = uris.filter { it.isNotBlank() }.map { Torrent.of(magnetUri = it) }
        // the link only has the magnet: a cached torrent without seeders can only come from the hoster which has it
        torrentSearchEngineService.refreshCacheStateAndStats(torrentsToBeDownloaded)
        val mediaId = remoteMediaId?.ifBlank { null }
        val mediaType = parseMediaType(mediaTypeString)
        val queued = torrentsToBeDownloaded.filterNot { multifileHosterService.addTorrentToTransfer(it, mediaId, mediaType) }
            .map { queueInstead(it, mediaId, mediaType) }
        multifileHosterService.addTransfersToDownloadQueue()
        val queuedHtml = if (queued.isEmpty()) "" else "<b>" + HtmlUtils.htmlEscape(
            "cached without seeders and no traffic left at the hoster which has it, queued instead: $queued"
        ) + "</b><br/>"
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML).body(queuedHtml + switchToProgress)
    }

    /** Queues the title of a torrent which can't be added now, the queue looks for it again later. */
    private fun queueInstead(torrent: Torrent, mediaId: String?, mediaType: boat.info.MediaType?): MediaItem {
        val name = TorrentHelper.extractTorrentName(torrent)
        val mediaItem = mediaId?.let { mediaProxyService.findByRemoteMediaId(it, name, mediaType) }
            ?: MovieNameParser.parseMovieName(name).let { (title, year) -> MediaItem(title = title, year = year, type = mediaType, id = mediaId) }
        logger.info("[{}] can't be downloaded now, queued {}", name, mediaItem)
        queueService.add(mediaItem)
        return mediaItem
    }

    @GetMapping("/boat/info")
    fun info(@RequestParam(value = "message", required = false) message: String?, authentication: Authentication? = null): String {
        // the hosters and the drive are asked at the same time
        val torrentRefresh = Parallel.async { multifileHosterService.refreshTorrents() }
        val traffic = Parallel.async { multifileHosterService.getRemainingTrafficInMBByHoster() }
        val targetFolderReady = Parallel.async { cloudService.isTargetFolderReady }
        val freeSpace = Parallel.async { cloudService.freeSpaceInBytes }
        torrentRefresh.await()
        val remoteTorrents: List<Torrent> = multifileHosterService.activeTorrents
        val runtimeBean = ManagementFactory.getRuntimeMXBean()
        val startTime = runtimeBean.startTime
        val startDate = Date(startTime)
        val transfers = transferService.getAll()
        val blockedSearchEngines = torrentSearchEngineService.blockedSearchEngines
        return htmlHeader + backToSearchButton + (message?.takeIf { it.isNotBlank() }?.let { "<b>" + HtmlUtils.htmlEscape(it) + "</b><br/>" } ?: "") +
                ("v:" + PropertiesHelper.version + " started: " + startDate
                + "<br/>MODE: " + configurationService.getServiceMode()
                + "<br/>target folder: " + (if (targetFolderReady.await()) "✅" else "❌")
                + "<br/>search Cache: " + (if (cloudFileService.isCacheFilled) "✅" else "❌")
                + (if (AdminController.isAdmin(authentication)) " <a href=\"./admin\">Admin</a>" else "")
                + "<br/>ActiveSearchEngines: " + torrentSearchEngineService.getActiveSearchEngines()
                + "<br/>InActiveSearchEngines: " + (torrentSearchEngineService.inActiveSearchEngines - blockedSearchEngines.toSet())
                + "<br/>BlockedSearchEngines: " + blockedSearchEngines
                + "<br/>Active MultifileHoster: " + multifileHosterService.getActiveMultifileHosters()
                + "<br/>Active DL MultifileHoster: " + multifileHosterService.getActiveMultifileHosterForDownloads()
                + "<br/>TrafficLeft: " + traffic.await().entries
                    .joinToString(", ") { (hoster, trafficInMB) -> hoster + ": " + humanReadableByteCountBinary(trafficInMB.toLong() * 1024 * 1024) }
                + "<br/>SpaceLeft: " + (freeSpace.await()?.let { humanReadableByteCountBinary(it) } ?: "unknown")
                + String.format(
            "<br/>Transfers [%d]: %s",
            transfers.size,
            transfers.joinToString(separator = ", ", prefix = "[", postfix = "]") { it.toString() + transferControls(it) }
        ) + String.format("<br/><!-- D [%d]: %s -->", remoteTorrents.size, remoteTorrents) + queueHtml(queueService.getQueue())) + htmlFooter
    }

    @PostMapping("/boat/transferDelete")
    fun deleteTransfer(@RequestParam(value = "id") transferId: String): ResponseEntity<Void> {
        logger.info("delete transfer request received: {}", transferId)
        return redirectToInfo(multifileHosterService.deleteTransfer(transferId))
    }

    @PostMapping("/boat/transferRestart")
    fun restartTransfer(@RequestParam(value = "id") transferId: String): ResponseEntity<Void> {
        logger.info("restart transfer request received: {}", transferId)
        return redirectToInfo(multifileHosterService.restartTransfer(transferId))
    }

    // 303, so reloading the info page doesn't send the form again
    private fun redirectToInfo(message: String): ResponseEntity<Void> {
        return ResponseEntity.status(HttpStatus.SEE_OTHER)
            .header(HttpHeaders.LOCATION, "./info?message=" + urlEncode(message))
            .build()
    }

    /** The former name of the info page, for bookmarks and links. */
    @GetMapping("/boat/debug")
    fun debugRedirect(@RequestParam(value = "message", required = false) message: String?): ResponseEntity<Void> {
        return ResponseEntity.status(HttpStatus.MOVED_PERMANENTLY)
            .header(HttpHeaders.LOCATION, "./info" + (message?.let { "?message=" + urlEncode(it) } ?: ""))
            .build()
    }

    @GetMapping("/boat/shutdown")
    fun shutdownServer(): String {
        logger.info("shutdown request received")
        thread(start = true) {
            Thread.sleep(1000)
            exitProcess(0)
        }
        return "shutting down/restarting"
    }
}
