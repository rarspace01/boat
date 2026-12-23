package boat.subtitles

/**
 * What boat writes into a video about itself, so it is still known without the database: the [language] a transcription
 * client heard, the whisper [model] it used, and the [hash] and [size] the video had before boat changed it, which the
 * subtitle services know it by. A mkv has it as the tag [TAG], a mp4 in its comment. The hash of the file as it is
 * can't be in it, writing it would change it.
 */
data class VideoNote(val language: String?, val model: String?, val hash: String, val size: Long) {

    fun text(): String = "boat: " + listOfNotNull(
        language?.let { "spoken=$it" },
        if (language != null) "by=whisper" + (model?.let { " $it" } ?: "") else null,
        "osdb=$hash",
        "size=$size",
    ).joinToString("; ")

    companion object {
        const val TAG = "BOAT"
        private val NOTE = Regex("""boat: (?:spoken=([a-z]{2}); by=whisper(?: ([\w./-]+))?; )?osdb=([0-9a-f]{16}); size=(\d{1,18})""")
        private val IN_COMMENT = Regex("""\s*\[boat: [^\[\]]*]""")
        private val MODEL = Regex("""[\w./-]{1,80}""")

        /** The note in [text], null if there is none. */
        fun parse(text: String?): VideoNote? {
            val (language, model, hash, size) = text?.let(NOTE::find)?.destructured ?: return null
            return VideoNote(language.ifEmpty { null }, model.ifEmpty { null }, hash, size.toLong())
        }

        /** [comment] with [note] behind it, in place of an older one. */
        fun comment(comment: String?, note: VideoNote): String =
            (comment.orEmpty().replace(IN_COMMENT, "") + " [${note.text()}]").trim()

        /** The [model] a client names if it looks like one, it is written into the videos. */
        fun model(model: String?): String? = model?.trim()?.takeIf { MODEL.matches(it) }
    }
}
