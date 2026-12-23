package boat.subtitles

import boat.reencode.MissingSubtitles
import boat.rename.Ffprobe
import java.io.File

/**
 * Which audio track of a video is listened to: the first one tagged with a language wanted (the original one of a
 * release with a dub in front), else the first.
 */
class AudioTracks(private val ffprobe: String = "ffprobe") {

    /** The number of the track among the audio tracks, 0 for the first. */
    fun pick(video: File, wanted: List<String>): Int = if (wanted.isEmpty()) 0 else pick(languages(video), wanted)

    private fun languages(video: File): List<String?> {
        val answer = Ffprobe.run(ffprobe, PROBE_SECONDS, video, listOf("-select_streams", "a", "-show_entries", "stream=index:stream_tags=language"))
        val streams = (answer as? Ffprobe.Answer.Json)?.root?.get("streams")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return streams.map { stream -> runCatching { stream.asJsonObject.getAsJsonObject("tags")["language"].asString }.getOrNull() }
    }

    companion object {
        private const val PROBE_SECONDS = 60L

        internal fun pick(languages: List<String?>, wanted: List<String>): Int =
            languages.indexOfFirst { MissingSubtitles.language(it) in wanted }.coerceAtLeast(0)
    }
}
