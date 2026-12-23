package boat.subtitles

import boat.core.LoggerDelegate
import boat.rename.Ffprobe
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Reads the [VideoNote] of a video, and writes it into a mkv in place, beside the tags it has. A mp4 can only be written
 * as a whole, it gets its note when a subtitle is put into it ([SubtitleEmbedder]).
 */
class VideoNotes(private val ffprobe: String = "ffprobe", private val mkvextract: String = "mkvextract", private val mkvpropedit: String = "mkvpropedit") {

    fun read(video: File): VideoNote? {
        val answer = Ffprobe.run(ffprobe, PROBE_SECONDS, video, listOf("-show_entries", "format_tags")) as? Ffprobe.Answer.Json ?: return null
        val tags = runCatching { answer.root.getAsJsonObject("format").getAsJsonObject("tags") }.getOrNull() ?: return null
        return tags.entrySet().filter { it.key.equals(VideoNote.TAG, ignoreCase = true) || it.key.equals("comment", ignoreCase = true) }
            .firstNotNullOfOrNull { (_, value) -> VideoNote.parse(runCatching { value.asString }.getOrNull()) }
    }

    /** False if the note wasn't written: no mkv, it has it already, or it can't be. */
    fun write(video: File, note: VideoNote): Boolean {
        if (!video.extension.equals("mkv", ignoreCase = true) || read(video) == note) return false
        return put(video, note)
    }

    /** Writes [note] into [video], a mkv of whatever name. False if it can't be. */
    fun put(video: File, note: VideoNote): Boolean {
        val work = Files.createTempDirectory("boat-video-tags").toFile()
        try {
            val tags = File(work, "tags.xml")
            val extracted = MediaTool.run(listOf(mkvextract, video.absolutePath, "tags", tags.absolutePath)) ?: return false
            // all tags are replaced at once: without knowing those it has nothing is written
            if (extracted.exit != 0) return false.also { logger.warn("the tags of {} can't be read: {}", video, extracted.output.takeLast(300)) }
            if (!add(tags, note)) return false
            val written = MediaTool.run(listOf(mkvpropedit, video.absolutePath, "--tags", "all:${tags.absolutePath}")) ?: return false
            if (written.exit > 1) logger.warn("the tags of {} can't be written: {}", video, written.output.takeLast(300))
            return written.exit <= 1
        } catch (e: Exception) {
            logger.warn("the tags of {} can't be written: {}", video, e.message)
            return false
        } finally {
            work.deleteRecursively()
        }
    }

    /** Puts [note] into the [tags] of mkvextract (no file or an empty one: the video has none), in place of an older one. */
    private fun add(tags: File, note: VideoNote): Boolean {
        val factory = DocumentBuilderFactory.newInstance().apply {
            // the file has a DOCTYPE, which must not be fetched
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            isExpandEntityReferences = false
        }
        val document = if (tags.length() > 0) factory.newDocumentBuilder().parse(tags) else factory.newDocumentBuilder().newDocument().apply { appendChild(createElement("Tags")) }
        val root = document.documentElement
        if (root.tagName != "Tags") return false
        val old = document.getElementsByTagName("Name").let { names -> (0 until names.length).map { names.item(it) as Element } }
            .filter { it.textContent.trim() == VideoNote.TAG }.mapNotNull { it.parentNode as? Element }
        old.forEach { simple ->
            val tag = simple.parentNode as Element
            tag.removeChild(simple)
            if (tag.getElementsByTagName("Simple").length == 0) tag.parentNode.removeChild(tag)
        }
        fun element(name: String, text: String? = null) = document.createElement(name).apply { text?.let { textContent = it } }
        root.appendChild(element("Tag").apply {
            appendChild(element("Targets"))
            appendChild(element("Simple").apply {
                appendChild(element("Name", VideoNote.TAG))
                appendChild(element("String", note.text()))
            })
        })
        TransformerFactory.newInstance().newTransformer().transform(DOMSource(document), StreamResult(tags))
        return true
    }

    companion object {
        private val logger by LoggerDelegate()
        private const val PROBE_SECONDS = 60L
    }
}
