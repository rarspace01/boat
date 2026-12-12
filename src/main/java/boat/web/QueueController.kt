package boat.web

import boat.core.Workers
import boat.web.admin.AdminController
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.queue.QueueService
import boat.core.LoggerDelegate
import boat.web.TitleQueries.splitSearchListEntry
import boat.web.TitleQueries.splitSeasonEpisode
import boat.web.WebPages.describe
import boat.web.WebPages.mediaDatabaseLink
import boat.web.WebPages.redirectToInfo
import boat.web.WebPages.switchToProgress
import boat.web.WebPages.switchToSearch
import boat.web.WebPages.switchToSearchList
import boat.web.WebPages.urlEncode
import boat.web.WebPages.webPage
import com.google.gson.Gson
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.br
import kotlinx.html.checkBoxInput
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.label
import kotlinx.html.resetInput
import kotlinx.html.submitInput
import kotlinx.html.textArea
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.util.Base64

/** The search of a list of titles, whose selection is queued, and the queue buttons of the info page. */
@RestController
class QueueController(
    private val mediaProxyService: MediaProxyService,
    private val queueService: QueueService,
    private val workers: Workers = Workers.SHARED,
) {

    companion object {
        private val logger by LoggerDelegate()

        /** More lines than this are rather a pasted document than a list of titles. */
        const val MAX_SEARCH_LIST_LINES = 100

        /** Every selected title is a form parameter, see server.tomcat.max-parameter-count. */
        const val MAX_SEARCH_LIST_LINES_ADMIN = 1000

        private fun maxSearchListLines(authentication: Authentication?): Int =
            if (AdminController.isAdmin(authentication)) MAX_SEARCH_LIST_LINES_ADMIN else MAX_SEARCH_LIST_LINES
        private const val MAX_TITLE_LENGTH = 200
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
                !title.isNullOrBlank() && (it.type == boat.media.MediaType.Movie || it.type == boat.media.MediaType.Series) &&
                        it.id?.matches(remoteMediaIdPattern) == true &&
                        (it.season == null || (it.type == boat.media.MediaType.Series && it.season in 1..99 && (it.episode == null || it.episode in 1..999))) &&
                        (it.episode == null || it.season != null)
            }?.let {
                MediaItem(title = it.title, originalTitle = it.originalTitle, year = it.year, type = it.type, id = it.id, season = it.season, episode = it.episode)
            }
        }.getOrNull()
    }

    @GetMapping("/boat/searchList")
    fun searchList(authentication: Authentication? = null): String = webPage {
        h2 { +"Here to serve you" }
        form(action = "./queueList", method = FormMethod.post) {
            target = "_blank"
            +"Titles (one per line, at most ${maxSearchListLines(authentication)}), a series optionally with a season like S02, you select what is queued on the next page:"
            br()
            textArea(rows = "25", cols = "25") { id = "qqq"; name = "qqq" }
            br()
            resetInput { value = "Reset" }
            +" "
            submitInput { value = "Preview" }
        }
        br()
        switchToSearch()
        switchToProgress()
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
        page.webPage {
            if (error != null) return@webPage run { +"Error: $error" }
            val (titles, noTitles) = lines.partition { isPlausibleTitle(it) }
            +"Looking up ${titles.size} title(s), the button to queue them follows after the last one."
            br()
            form(action = "./queueConfirm", method = FormMethod.post) {
                page.flush()
                val found = lookUpAll(titles, page)
                if (page.checkError()) return@form
                if (noTitles.isNotEmpty()) { +"${noTitles.size} line(s) skipped which are no titles."; br() }
                if (found > 0) submitInput { value = "Queue selected" } else { +"Nothing to queue."; br() }
            }
            br()
            switchToSearchList()
            switchToProgress()
        }
    }

    /** Writes a row for every title as soon as it and the ones before it are looked up, the number of titles found. */
    private fun FlowContent.lookUpAll(titles: List<String>, page: PrintWriter): Int {
        val lookups = titles.map { line -> line to workers.mediaLookups.submit<MediaItem?> { lookUp(line) } }
        var found = 0
        try {
            val shown = HashSet<List<Any?>>()
            for ((line, lookup) in lookups) {
                val item = runCatching { lookup.get() }
                    .onFailure { logger.warn("couldn't look up [{}]", line, it) }
                    .getOrNull()
                    ?.takeIf { decodeSelection(encodeSelection(it)) != null }
                if (item == null) {
                    +"Not found, not queued: "
                    a(href = "./query?qq=${urlEncode(line)}", target = "_blank") { +line }
                    br()
                } else if (shown.add(listOf(item.id, item.type, item.season, item.episode))) {
                    found++
                    label { checkBoxInput(name = "item") { value = encodeSelection(item); checked = true }; +" ${describe(item)}" }
                    item.databaseUrl()?.let { +" "; mediaDatabaseLink(it) }
                    br()
                }
                // true if the browser is gone, the rest doesn't have to be looked up then
                if (page.checkError()) break
            }
        } finally {
            // the lookups of a list whose browser is gone, the executor is shared
            lookups.forEach { (_, lookup) -> lookup.cancel(true) }
        }
        return found
    }

    /** The movie or series of a line, with the season and episode if the line names one of a series. */
    private fun lookUp(line: String): MediaItem? {
        fun find(text: String) = splitSearchListEntry(text)?.let { (title, year) -> mediaProxyService.findExactMatch(title, year) }
        splitSeasonEpisode(line)?.let { (title, season, episode) ->
            find(title)?.takeIf { it.type == boat.media.MediaType.Series }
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
}
