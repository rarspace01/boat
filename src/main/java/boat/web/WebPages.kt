package boat.web

import boat.media.MediaItem
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import boat.web.html.page
import kotlinx.html.BODY
import kotlinx.html.FlowContent
import kotlinx.html.MAIN
import kotlinx.html.a
import kotlinx.html.div
import kotlinx.html.header
import kotlinx.html.main
import kotlinx.html.nav
import kotlinx.html.role
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * What the pages of boat share: the page frame with its header and stylesheet, the links between them, the scripts and
 * the redirects. The pages load as one request (no scripts, fonts or stylesheets of their own), so they are quick on
 * a slow connection too, and the one stylesheet suits a phone and a PC.
 */
object WebPages {
    // the scripts of the pages are confirmations, the Content-Security-Policy allows them by their hashes (boat.SecurityConfiguration)
    const val CONFIRM_DELETE_SCRIPT = "return confirm('Delete this transfer and its files on the multifilehoster?')"

    /** On the download button of a release of another year, see [searchHitEntry]. */
    const val CONFIRM_OTHER_YEAR_SCRIPT = "return confirm('The year in the name of this release is not the one of the selected title, it is probably another title. Download anyway?')"

    const val CONFIRM_CLEAR_QUEUE_SCRIPT = "return confirm('Remove all entries from the queue?')"

    /** On the remove button of a subscription of the progress page, the episodes it queued stay in the queue. */
    const val CONFIRM_STOP_SUBSCRIPTION_SCRIPT = "return confirm('Stop this subscription? Episodes it already queued stay in the queue.')"

    /** The hosts the posters may come from, the Content-Security-Policy allows images only from them ([SecurityConfiguration]). */
    val POSTER_HOSTS = listOf("https://image.tmdb.org", "https://artworks.thetvdb.com")

    /** The pages of the header, the one a page belongs to is marked in it. */
    enum class Section(val label: String, val href: String) {
        SEARCH("Search", "./search"),
        LIST("List", "./searchList"),
        PROGRESS("Progress", "./progress"),
    }

    private const val CSS = """
:root{color-scheme:light dark;--fg:#1b1c1f;--bg:#fff;--muted:#5d6168;--line:#dfe1e5;--chip:#eef1f5;--accent:#0b57d0;--on-accent:#fff;--warn:#b3261e;--ok:#146c2e}
@media(prefers-color-scheme:dark){:root{--fg:#e4e5e8;--bg:#131416;--muted:#a3a7ae;--line:#34363a;--chip:#24262a;--accent:#8ab4f8;--on-accent:#0b1d3a;--warn:#f2b8b5;--ok:#86d58a}}
*{box-sizing:border-box}
body{margin:0 auto;max-width:56rem;padding:0 .75rem 3rem;font:16px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;color:var(--fg);background:var(--bg);overflow-wrap:anywhere}
a{color:var(--accent)}
header nav{display:flex;flex-wrap:wrap;gap:.25rem;padding:.4rem 0;margin-bottom:.5rem;border-bottom:1px solid var(--line)}
header a{padding:.55rem .8rem;border-radius:.5rem;color:var(--fg);text-decoration:none}
header a[aria-current]{background:var(--chip);font-weight:600}
h1{font-size:1.35rem;margin:.6rem 0}
h2{font-size:1.1rem;margin:1.4rem 0 .3rem}
input,button,textarea{font:inherit;color:inherit}
input[type=search],input[type=text],textarea{width:100%;padding:.6rem;border:1px solid var(--line);border-radius:.5rem;background:var(--bg)}
button,input[type=submit],a.button{display:inline-block;min-height:44px;padding:.55rem 1rem;border:1px solid var(--line);border-radius:.5rem;background:var(--chip);text-decoration:none;color:var(--fg);cursor:pointer;line-height:1.4}
.primary,button.primary{background:var(--accent);border-color:var(--accent);color:var(--on-accent)}
.icon{min-width:44px;padding:.55rem .6rem}
.bar{display:flex;gap:.5rem}
.bar>input{flex:1}
.banner{margin:.5rem 0;padding:.65rem .8rem;border-radius:.5rem;background:var(--chip)}
.muted,.meta{color:var(--muted)}
.meta{font-size:.9rem}
.item{display:flex;flex-wrap:wrap;gap:.4rem .75rem;align-items:center;padding:.65rem 0;border-bottom:1px solid var(--line)}
.item>.main{flex:1 1 14rem;min-width:0}
.item>.actions{display:flex;gap:.4rem}
.chip{display:inline-block;margin:.1rem .2rem .1rem 0;padding:0 .45rem;border-radius:.35rem;background:var(--chip);font-size:.85rem;color:var(--fg)}
a.chip{min-height:2.2rem;padding:.35rem .7rem;font-size:1rem;text-decoration:none}
.chip.ok{color:var(--ok);font-weight:600}
.warn{color:var(--warn)}
.ok{color:var(--ok)}
form.inline{display:inline}
progress{width:100%;max-width:24rem;height:.6rem;display:block;margin-top:.25rem}
details>summary{cursor:pointer;color:var(--accent);padding:.25rem 0}
img.poster{display:block;height:5.5rem;width:auto;border-radius:.3rem}
.searching:has(~.results){display:none}
@media(max-width:40rem){.item>.actions:not(:has(.icon)){width:100%}.item>.actions:not(:has(.icon))>form{flex:1}.item>.actions:not(:has(.icon)) button{width:100%}}
"""

    /**
     * A page of boat: the header with the [section] it belongs to marked, the [message] of the last action, then the
     * [content]. See [boat.web.html.page] for [refreshSeconds].
     */
    internal fun webPage(
        title: String, section: Section? = null, message: String? = null, refreshSeconds: Int? = null, refreshUrl: String? = null,
        content: MAIN.() -> Unit,
    ): String = page(CSS, "$title · boat", refreshSeconds, refreshUrl) { frame(section, message, content) }

    /** A page of boat written while it is built, see [boat.web.html.page]. */
    internal fun Appendable.webPage(title: String, section: Section? = null, message: String? = null, content: MAIN.() -> Unit) =
        page(CSS, "$title · boat") { frame(section, message, content) }

    private fun BODY.frame(section: Section?, message: String?, content: MAIN.() -> Unit) {
        header {
            nav {
                attributes["aria-label"] = "boat"
                Section.entries.forEach { entry ->
                    a(href = entry.href) { if (entry == section) attributes["aria-current"] = "page"; +entry.label }
                }
            }
        }
        main {
            message?.takeIf { it.isNotBlank() }?.let { div(classes = "banner") { role = "status"; +it } }
            content()
        }
    }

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
                (mediaItem.season?.let { " S%02d".format(it) + (mediaItem.episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "")

    internal fun parseMediaType(mediaType: String?): boat.media.MediaType? {
        return boat.media.MediaType.entries.firstOrNull { it.name.equals(mediaType, ignoreCase = true) }
    }
}
