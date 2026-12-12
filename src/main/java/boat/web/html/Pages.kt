package boat.web.html

import kotlinx.html.BODY
import kotlinx.html.Tag
import kotlinx.html.body
import kotlinx.html.head
import kotlinx.html.html
import kotlinx.html.meta
import kotlinx.html.stream.appendHTML
import kotlinx.html.style
import kotlinx.html.unsafe

/**
 * The frame of the pages: the doctype, the head with its [css] and the [content] of the body. Text and attribute
 * values in [content] are escaped by kotlinx.html, only `unsafe { }` writes HTML as it is.
 */
fun page(css: String, content: BODY.() -> Unit): String = buildString { page(css, content) }

/**
 * Writes the page to this as it is built, so a page which lists the library while it is written is shown while it
 * grows. Leaving [content] early with `return@page` still closes the body and the page.
 */
fun Appendable.page(css: String, content: BODY.() -> Unit) {
    append("<!DOCTYPE html>\n")
    appendHTML(prettyPrint = false).html {
        head {
            meta(name = "viewport", content = "width=device-width, initial-scale=1")
            style { unsafe { raw(css) } }
        }
        body(block = content)
    }
    append("\n")
}

/**
 * A comment with [text], which only the source of the page shows. `&`, `<` and `>` are escaped like in text, so the
 * text can't end the comment early. kotlinx.html's own `sourceComment()` is not used: it fails with an exception on text with
 * "--" in it (0.12.0), which a release name can have.
 */
fun Tag.sourceComment(text: String) {
    val escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    consumer.onTagContentUnsafe { +"<!--$escaped-->" }
}
