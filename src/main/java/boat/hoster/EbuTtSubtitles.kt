package boat.hoster

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToLong
import org.xml.sax.InputSource

/** Turns the subtitles of the public broadcasters (EBU-TT-D, a kind of TTML) into srt, with the colours which tell the speakers apart as font tags. */
internal object EbuTtSubtitles {
    private const val STYLING = "http://www.w3.org/ns/ttml#styling"
    private val WITHOUT_TAG = setOf("#FFFFFF", "#000000")
    private val colourPattern = Regex("^#[0-9a-fA-F]{6}")
    private val clockTime = Regex("(\\d{2,}):(\\d{2}):(\\d{2})(?:[.,](\\d+))?")
    private val offsetTime = Regex("(\\d+(?:\\.\\d+)?)(ms|s)")

    /** The [xml] as srt, null if it isn't readable or has no text. */
    fun toSrt(xml: String): String? {
        val document = runCatching {
            DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                // nothing of another file or server is read
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }.newDocumentBuilder().apply { setErrorHandler(null) }.parse(InputSource(StringReader(xml.trim().removePrefix("\uFEFF"))))
        }.getOrNull() ?: return null
        val colours = coloursOf(document)
        val paragraphs = document.getElementsByTagNameNS("*", "p")
        val cues = (0 until paragraphs.length).map { paragraphs.item(it) as Element }.mapNotNull { paragraph ->
            val begin = millis(paragraph.getAttribute("begin")) ?: return@mapNotNull null
            val end = millis(paragraph.getAttribute("end"))?.takeIf { it > begin } ?: return@mapNotNull null
            val text = textOf(lettersOf(paragraph, colours, null))
            if (text.isEmpty()) null else Triple(begin, end, text)
        }.sortedBy { it.first }
        if (cues.isEmpty()) return null
        return cues.withIndex().joinToString("\n") { (index, cue) -> "${index + 1}\n${time(cue.first)} --> ${time(cue.second)}\n${cue.third}\n" }
    }

    /** A character of the text and its colour, null for the usual white. */
    private class Letter(val char: Char, val colour: String?)

    /** Only a br starts a new line, the line breaks of the xml are spaces. An element has the colour of the one around it unless it has its own. */
    private fun lettersOf(node: Node, colours: Map<String, String?>, around: String?): List<Letter> {
        val styles = (node as? Element)?.getAttribute("style").orEmpty().split(' ').filter { it in colours }
        val colour = if (styles.isEmpty()) around else colours[styles.last()]
        return (0 until node.childNodes.length).map { node.childNodes.item(it) }.flatMap { child ->
            when {
                child.nodeType == Node.TEXT_NODE || child.nodeType == Node.CDATA_SECTION_NODE ->
                    child.nodeValue.map { Letter(if (it.isWhitespace()) ' ' else it, colour) }
                child.nodeType == Node.ELEMENT_NODE && child.localName == "br" -> listOf(Letter('\n', colour))
                child.nodeType == Node.ELEMENT_NODE -> lettersOf(child, colours, colour)
                else -> emptyList()
            }
        }
    }

    /** The text without superfluous spaces and empty lines, what isn't white in a font tag. White space never starts or ends one. */
    private fun textOf(letters: List<Letter>): String {
        val text = StringBuilder()
        var open: String? = null
        var space = ""
        for (letter in letters) {
            if (letter.char.isWhitespace()) {
                space = if (letter.char == '\n' || space == "\n") "\n" else " "
                continue
            }
            if (letter.colour != open && open != null) text.append("</font>")
            if (text.isNotEmpty()) text.append(space)
            if (letter.colour != open && letter.colour != null) text.append("<font color=\"${letter.colour}\">")
            open = letter.colour
            space = ""
            text.append(letter.char)
        }
        if (open != null) text.append("</font>")
        return text.toString()
    }

    /** The colours of the styles by their id, null for white (it needs no tag) and black (not readable without its background). */
    private fun coloursOf(document: Document): Map<String, String?> {
        val styles = document.getElementsByTagNameNS("*", "style")
        return (0 until styles.length).map { styles.item(it) as Element }.mapNotNull { style ->
            val colour = colourPattern.find(style.getAttributeNS(STYLING, "color"))?.value?.uppercase()
            colour?.let { style.getAttribute("xml:id") to it.takeIf { it !in WITHOUT_TAG } }
        }.toMap()
    }

    private fun millis(time: String): Long? {
        clockTime.matchEntire(time.trim())?.destructured?.let { (hours, minutes, seconds, fraction) ->
            return ((hours.toLong() * 60 + minutes.toLong()) * 60 + seconds.toLong()) * 1000 + fraction.padEnd(3, '0').take(3).toLong()
        }
        return offsetTime.matchEntire(time.trim())?.destructured?.let { (value, unit) -> (value.toDouble() * if (unit == "s") 1000 else 1).roundToLong() }
    }

    private fun time(millis: Long): String =
        "%02d:%02d:%02d,%03d".format(Locale.ROOT, millis / 3_600_000, millis / 60_000 % 60, millis / 1000 % 60, millis % 1000)
}
