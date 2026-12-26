package boat.hoster

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.StringReader
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.roundToLong
import org.xml.sax.InputSource

/** Turns the subtitles of the public broadcasters (EBU-TT-D, a kind of TTML) into srt. The colours of the speakers are lost. */
internal object EbuTtSubtitles {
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
        val paragraphs = document.getElementsByTagNameNS("*", "p")
        val cues = (0 until paragraphs.length).map { paragraphs.item(it) as Element }.mapNotNull { paragraph ->
            val begin = millis(paragraph.getAttribute("begin")) ?: return@mapNotNull null
            val end = millis(paragraph.getAttribute("end"))?.takeIf { it > begin } ?: return@mapNotNull null
            val text = textOf(paragraph).lines().map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            if (text.isEmpty()) null else Triple(begin, end, text)
        }.sortedBy { it.first }
        if (cues.isEmpty()) return null
        return cues.withIndex().joinToString("\n") { (index, cue) -> "${index + 1}\n${time(cue.first)} --> ${time(cue.second)}\n${cue.third}\n" }
    }

    /** Only a br starts a new line, the line breaks of the xml are spaces. */
    private fun textOf(node: Node): String = (0 until node.childNodes.length).joinToString("") { index ->
        val child = node.childNodes.item(index)
        when {
            child.nodeType == Node.TEXT_NODE || child.nodeType == Node.CDATA_SECTION_NODE -> child.nodeValue.replace(Regex("\\s+"), " ")
            child.nodeType == Node.ELEMENT_NODE && child.localName == "br" -> "\n"
            child.nodeType == Node.ELEMENT_NODE -> textOf(child)
            else -> ""
        }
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
