package boat.web

import boat.media.MediaItem
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import kotlinx.html.FlowContent
import kotlinx.html.MAIN
import boat.web.html.Section
import boat.web.html.layoutPage
import kotlinx.html.a
import kotlinx.html.div
import org.springframework.security.core.context.SecurityContextHolder
import boat.web.admin.AdminController
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * What the pages of boat share: the page in their layout ([layoutPage]), the links between them, the scripts and the
 * redirects. The pages load as one request (no scripts, fonts or stylesheets of their own), so they are quick on
 * a slow connection too, and the one stylesheet suits a phone and a PC.
 */
object WebPages {
    // the scripts of the pages are confirmations, the Content-Security-Policy allows them by their hashes (boat.SecurityConfiguration)
    const val CONFIRM_DELETE_SCRIPT = "return confirm('Delete this transfer and its files on the multifilehoster?')"

    /** On the download button of a release of another year, see [searchHitEntry]. */
    const val CONFIRM_OTHER_YEAR_SCRIPT = "return confirm('The year in the name of this release is not the one of the selected title, it is probably another title. Download anyway?')"

    const val CONFIRM_CLEAR_QUEUE_SCRIPT = "return confirm('Remove all entries from the queue?')"

    /** On the block button of a search result: the search leaves the release out from then on. */
    const val CONFIRM_BLOCK_FAKE_SCRIPT = "return confirm('Block this release as a fake? The search leaves it out from then on, it can be unblocked on the admin page of the blocked releases.')"

    /** On the remove button of a subscription of the progress page, the episodes it queued stay in the queue. */
    const val CONFIRM_STOP_SUBSCRIPTION_SCRIPT = "return confirm('Stop this subscription? Episodes it already queued stay in the queue.')"

    /** The hosts the posters may come from, the Content-Security-Policy allows images only from them ([SecurityConfiguration]). */
    val POSTER_HOSTS = listOf("https://image.tmdb.org", "https://artworks.thetvdb.com")

    /**
     * A page of boat in the layout of all pages ([layoutPage]), the admin section shown in the header if the user of
     * the request is an admin.
     */
    internal fun webPage(
        title: String, section: Section? = null, message: String? = null, refreshSeconds: Int? = null, refreshUrl: String? = null,
        isAdmin: Boolean = isAdminRequest(), content: MAIN.() -> Unit,
    ): String = layoutPage(title, section, message, isAdmin, refreshSeconds = refreshSeconds, refreshUrl = refreshUrl, content = content)

    /** A page of boat written while it is built, see [boat.web.html.page]. */
    internal fun Appendable.webPage(title: String, section: Section? = null, message: String? = null, content: MAIN.() -> Unit) =
        layoutPage(title, section, message, isAdminRequest(), content = content)

    /** Whether the user of the request being answered is an admin, false outside of a request. */
    internal fun isAdminRequest(): Boolean = AdminController.isAdmin(SecurityContextHolder.getContext().authentication)

    internal fun urlEncode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)

    /** 303 to the progress page, which shows [message]: reloading it doesn't send the form again. */
    internal fun redirectToProgress(message: String): ResponseEntity<Void> = seeOther("./progress?message=" + urlEncode(message))

    internal fun seeOther(location: String): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, location).build()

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
                (mediaItem.season?.let { " S%02d".format(it) + (mediaItem.episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "") +
                (mediaItem.minimumHeight?.let { " in ${it}p or better" } ?: "")

    internal fun parseMediaType(mediaType: String?): boat.media.MediaType? {
        return boat.media.MediaType.entries.firstOrNull { it.name.equals(mediaType, ignoreCase = true) }
    }
}
