package boat.web

import boat.media.MediaItem
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import boat.web.html.page
import kotlinx.html.BODY
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.form
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** What the pages of boat share: the page frame, the links between them, the scripts and the redirects. */
object WebPages {
    // the scripts of the pages are confirmations, the Content-Security-Policy allows them by their hashes (boat.SecurityConfiguration)
    const val CONFIRM_DELETE_SCRIPT = "return confirm('Delete this transfer and its files on the multifilehoster?')"

    /** On the download button of a release of another year, see [toHtml]. */
    const val CONFIRM_OTHER_YEAR_SCRIPT = "return confirm('The year in the name of this release is not the one of the selected title, it is probably another title. Download anyway?')"

    const val CONFIRM_CLEAR_QUEUE_SCRIPT = "return confirm('Remove all entries from the queue?')"

    /** On the remove button of a subscription of the info page, the episodes it queued stay in the queue. */
    const val CONFIRM_STOP_SUBSCRIPTION_SCRIPT = "return confirm('Stop this subscription? Episodes it already queued stay in the queue.')"

    /** The hosts the posters may come from, the Content-Security-Policy allows images only from them ([SecurityConfiguration]). */
    val POSTER_HOSTS = listOf("https://image.tmdb.org", "https://artworks.thetvdb.com")

    internal fun FlowContent.switchToProgress() { a(href = "./info") { +"Show Progress" }; +" " }
    internal fun FlowContent.switchToSearchList() { a(href = "./searchList") { +"Search a List" }; +" " }
    internal fun FlowContent.switchToSearch() { a(href = "./search") { +"Search a single Title" }; +" " }

    internal fun FlowContent.backToSearchButton() {
        form(action = "./search", method = FormMethod.get) { button(type = ButtonType.submit) { +"Back to search" } }
    }

    private const val CSS = """
body { font-size: 1.5em; overflow-wrap: break-word; word-wrap: break-word; }
input[type="text"], textarea { font-size: 1em; width: 95%; box-sizing: border-box; }
form.transfer-control, form.download { display: inline; margin-left: 4px; }
div.media-result { display: flex; align-items: center; gap: 0.5em; margin: 0.3em 0; }
img.poster { display: block; height: 5em; width: auto; }
@media (min-width: 800px) {
    body { font-size: 1em; }
    input[type="text"], textarea { width: auto; }
}
"""

    /** A page of boat, see [boat.web.html.page]. */
    internal fun webPage(content: BODY.() -> Unit): String = page(CSS, content)

    /** A page of boat written while it is built, see [boat.web.html.page]. */
    internal fun Appendable.webPage(content: BODY.() -> Unit) = page(CSS, content)

internal fun urlEncode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

// 303, so reloading the info page doesn't send the form again
internal fun redirectToInfo(message: String): ResponseEntity<Void> {
    return ResponseEntity.status(HttpStatus.SEE_OTHER)
        .header(HttpHeaders.LOCATION, "./info?message=" + urlEncode(message))
        .build()
}

internal fun FlowContent.mediaDatabaseLink(url: String) {
    a(href = url, target = "_blank") { rel = "noopener noreferrer"; +(if (url.contains("themoviedb")) "TMDB" else "TVDB") }
}

    /** The id of the title, e.g. {tmdb-27205}, as a link to its page if it is one of TMDB or TVDB, nothing if the entry has none. */
    internal fun FlowContent.mediaId(mediaItem: MediaItem) {
        val id = mediaItem.id?.takeIf { it.isNotBlank() } ?: return
        +" "
        mediaItem.databaseUrl()?.let { a(href = it, target = "_blank") { rel = "noopener noreferrer"; +id } } ?: +id
    }

    internal fun describe(mediaItem: MediaItem, yearInBrackets: Boolean = false): String =
        mediaItem.title + (mediaItem.year?.let { if (yearInBrackets) " [$it]" else " ($it)" } ?: "") +
                (mediaItem.type?.takeIf { it != boat.media.MediaType.Other }?.let { " [$it]" } ?: "") +
                (mediaItem.season?.let { " S%02d".format(it) + (mediaItem.episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "")

    /** The page of a title at TMDB or TVDB, from its id like `{tmdb-27205}`. */
    internal fun parseMediaType(mediaType: String?): boat.media.MediaType? {
        return boat.media.MediaType.entries.firstOrNull { it.name.equals(mediaType, ignoreCase = true) }
    }
}
