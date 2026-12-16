package boat.reencode

import boat.rename.Ffprobe
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File

/** An audio track of a file. [bitrate] is null if neither the stream nor its tags tell it (lossless tracks often). */
data class AudioStream(
    val codec: String?,
    val channels: Int?,
    val bitrate: Long?,
    val language: String?,
    /** e.g. "DTS-HD MA", which needs far more than the core "DTS" */
    val profile: String? = null,
)

/**
 * What the re-encode analysis needs to know about a video file: its first real video stream (no cover picture), its
 * audio tracks and its length. [videoBitrate] is only what the file tells, see [ReencodeEstimate] for the guess.
 */
data class MediaStreams(
    val videoCodec: String?,
    val width: Int?,
    val height: Int?,
    val videoBitrate: Long?,
    val audio: List<AudioStream>,
    val durationSeconds: Double?,
)

/** What reading a file gave, like [boat.rename.ProbeResult] for the streams. */
sealed interface StreamProbeResult {
    data class Read(val streams: MediaStreams) : StreamProbeResult
    data class Unreadable(val reason: String) : StreamProbeResult
}

fun interface StreamProbe {
    fun probe(file: File): StreamProbeResult
}

/** Reads the streams with `ffprobe`, the file itself is not decoded, only its header. */
class FfprobeStreamProbe(private val command: String = "ffprobe", private val timeoutSeconds: Long = 60) : StreamProbe {

    override fun probe(file: File): StreamProbeResult =
        when (val answer = Ffprobe.run(command, timeoutSeconds, file, listOf("-show_entries", ENTRIES))) {
            is Ffprobe.Answer.Json -> parse(answer.root)?.let { StreamProbeResult.Read(it) } ?: StreamProbeResult.Unreadable("no video stream")
            is Ffprobe.Answer.Broken -> StreamProbeResult.Unreadable(answer.reason)
            is Ffprobe.Answer.Failed -> StreamProbeResult.Unreadable(answer.reason)
        }

    companion object {
        // mkvmerge writes the bitrate of a stream as tag "BPS" (older versions "BPS-eng"), the mkv stream itself has none
        private const val ENTRIES = "stream=codec_type,codec_name,profile,width,height,bit_rate,channels:" +
                "stream_tags=language,BPS,BPS-eng:stream_disposition=attached_pic:format=duration"

        /** The answer of `ffprobe -of json`, null without a video stream or if the answer is not what we expect. */
        internal fun parse(json: String): MediaStreams? =
            runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()?.let { parse(it) }

        private fun parse(root: JsonObject): MediaStreams? {
            val streams = root["streams"]?.takeIf { it.isJsonArray }?.asJsonArray
                ?.filter { it.isJsonObject }?.map { it.asJsonObject } ?: return null
            fun JsonObject.type() = this["codec_type"]?.takeIf { it.isJsonPrimitive }?.asString
            // a cover picture of a mkv or mp4 is a video stream as well
            val video = streams.firstOrNull { it.type() == "video" && it.obj("disposition").number("attached_pic") != 1.0 } ?: return null
            val audio = streams.filter { it.type() == "audio" }.map { stream ->
                AudioStream(
                    codec = stream.text("codec_name"),
                    channels = stream.number("channels")?.toInt(),
                    bitrate = stream.bitrate(),
                    language = stream.obj("tags").text("language")?.takeIf { it != "und" },
                    profile = stream.text("profile"),
                )
            }
            return MediaStreams(
                videoCodec = video.text("codec_name"),
                width = video.number("width")?.toInt(),
                height = video.number("height")?.toInt(),
                videoBitrate = video.bitrate(),
                audio = audio,
                durationSeconds = root["format"]?.takeIf { it.isJsonObject }?.asJsonObject.number("duration")?.takeIf { it > 0 },
            )
        }

        private fun JsonObject.bitrate(): Long? {
            val tags = obj("tags")
            return (number("bit_rate") ?: tags.number("BPS") ?: tags.number("BPS-eng"))?.toLong()?.takeIf { it > 0 }
        }

        private fun JsonObject?.obj(name: String): JsonObject? = this?.get(name)?.takeIf { it.isJsonObject }?.asJsonObject

        private fun JsonObject?.text(name: String): String? =
            this?.get(name)?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() && it != "unknown" }

        private fun JsonObject?.number(name: String): Double? = Ffprobe.number(this, name)
    }
}
