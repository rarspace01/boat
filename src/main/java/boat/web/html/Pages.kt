package boat.web.html

import kotlinx.html.BODY
import kotlinx.html.Tag
import kotlinx.html.body
import kotlinx.html.head
import kotlinx.html.html
import kotlinx.html.lang
import kotlinx.html.link
import kotlinx.html.meta
import kotlinx.html.title
import kotlinx.html.stream.appendHTML
import kotlinx.html.style
import kotlinx.html.unsafe

/**
 * The frame of the pages: the doctype, the head with its [title], its [css] and the [content] of the body. Text and
 * attribute values in [content] are escaped by kotlinx.html, only `unsafe { }` writes HTML as it is. A page with
 * [refreshSeconds] loads [refreshUrl] again after that long.
 */
fun page(css: String, title: String = DEFAULT_TITLE, refreshSeconds: Int? = null, refreshUrl: String? = null, content: BODY.() -> Unit): String =
    buildString { page(css, title, refreshSeconds, refreshUrl, content) }

/**
 * Writes the page to this as it is built, so a page which lists the library while it is written is shown while it
 * grows. Leaving [content] early with `return@page` still closes the body and the page.
 */
fun Appendable.page(
    css: String, title: String = DEFAULT_TITLE, refreshSeconds: Int? = null, refreshUrl: String? = null, content: BODY.() -> Unit,
) {
    append("<!DOCTYPE html>\n")
    appendHTML(prettyPrint = false).html {
        lang = "en"
        head {
            meta(charset = "utf-8")
            meta(name = "viewport", content = "width=device-width, initial-scale=1")
            title { +title }
            // an empty icon, so the browser doesn't ask for /favicon.ico on every page (a round trip on a slow connection)
            link(rel = "icon", href = "data:,")
            refreshSeconds?.let { seconds -> meta { httpEquiv = "refresh"; this.content = seconds.toString() + (refreshUrl?.let { "; url=$it" } ?: "") } }
            style { unsafe { raw(css) } }
        }
        body(block = content)
    }
    append("\n")
}

const val DEFAULT_TITLE = "boat"

/**
 * A comment with [text], which only the source of the page shows. `&`, `<` and `>` are escaped like in text, so the
 * text can't end the comment early. kotlinx.html's own `sourceComment()` is not used: it fails with an exception on text with
 * "--" in it (0.12.0), which a release name can have.
 */
fun Tag.sourceComment(text: String) {
    val escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    consumer.onTagContentUnsafe { +"<!--$escaped-->" }
}
