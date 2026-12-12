package boat.web.html

import kotlinx.html.FlowContent

/** The HTML of a part of a page, without the frame around it. */
fun html(content: FlowContent.() -> Unit): String =
    page("") { content() }.substringAfter("<body>").substringBefore("</body>")
