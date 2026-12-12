package boat.web

import boat.info.MediaItem
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.util.HtmlUtils
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** What the pages of boat share: the page frame, the links between them, the scripts and the redirects. */
object WebPages {
    // the scripts of the pages are confirmations, the Content-Security-Policy allows them by their hashes (boat.SecurityConfiguration)
    const val CONFIRM_DELETE_SCRIPT = "return confirm('Delete this transfer and its files on the multifilehoster?')"

    /** On the download button of a release of another year, see [toHtml]. */
    const val CONFIRM_OTHER_YEAR_SCRIPT = "return confirm('The year in the name of this release is not the one of the selected title, it is probably another title. Download anyway?')"

    const val CONFIRM_CLEAR_QUEUE_SCRIPT = "return confirm('Remove all entries from the queue?')"

    /** The hosts the posters may come from, the Content-Security-Policy allows images only from them ([SecurityConfiguration]). */
    val POSTER_HOSTS = listOf("https://image.tmdb.org", "https://artworks.thetvdb.com")

    const val BREAK_LINK_HTML = "  <br>\n"
    internal const val SWITCH_TO_PROGRESS = "<a href=\"./info\">Show Progress</a> "
    internal const val SWITCH_TO_SEARCH_LIST = "<a href=\"./searchList\">Search a List</a> "
    internal const val SWITCH_TO_SEARCH = "<a href=\"./search\">Search a single Title</a> "
    internal const val BACK_TO_SEARCH_BUTTON = "<form action=\"./search\" method=\"get\"><button type=\"submit\">Back to search</button></form>\n"

internal val HTML_HEADER = """<!DOCTYPE html>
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

internal val HTML_FOOTER = """</body>
</html>
"""

internal fun urlEncode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

// 303, so reloading the info page doesn't send the form again
internal fun redirectToInfo(message: String): ResponseEntity<Void> {
    return ResponseEntity.status(HttpStatus.SEE_OTHER)
        .header(HttpHeaders.LOCATION, "./info?message=" + urlEncode(message))
        .build()
}

internal fun mediaDatabaseLink(url: String): String =
    "<a href=\"${HtmlUtils.htmlEscape(url)}\" target=\"_blank\" rel=\"noopener noreferrer\">${if (url.contains("themoviedb")) "TMDB" else "TVDB"}</a>"

    /** The id of the title, e.g. {tmdb-27205}, as a link to its page if it is one of TMDB or TVDB, empty if the entry has none. */
    internal fun mediaIdHtml(mediaItem: MediaItem): String {
        val id = mediaItem.id?.takeIf { it.isNotBlank() } ?: return ""
        val escapedId = HtmlUtils.htmlEscape(id)
        return " " + (mediaItem.databaseUrl()?.let {
            "<a href=\"${HtmlUtils.htmlEscape(it)}\" target=\"_blank\" rel=\"noopener noreferrer\">$escapedId</a>"
        } ?: escapedId)
    }

    internal fun describe(mediaItem: MediaItem, yearInBrackets: Boolean = false): String =
        mediaItem.title + (mediaItem.year?.let { if (yearInBrackets) " [$it]" else " ($it)" } ?: "") +
                (mediaItem.type?.takeIf { it != boat.info.MediaType.Other }?.let { " [$it]" } ?: "") +
                (mediaItem.season?.let { " S%02d".format(it) + (mediaItem.episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "")

    /** The page of a title at TMDB or TVDB, from its id like `{tmdb-27205}`. */
    internal fun parseMediaType(mediaType: String?): boat.info.MediaType? {
        return boat.info.MediaType.entries.firstOrNull { it.name.equals(mediaType, ignoreCase = true) }
    }
}
