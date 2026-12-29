package boat.reencode

import boat.rename.Ffprobe
import boat.rename.VideoInfo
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

/** A subtitle track of a file. [language] as the file tags it ("eng"), null if it doesn't ("und"). */
data class SubtitleStream(
    val codec: String?,
    val language: String?,
    /** shown only where the speech is in another language, not a subtitle of the whole video */
    val forced: Boolean = false,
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
    /** The bitrate the video stream itself tells (no tag), for [VideoInfo] like the duplicate cleanup always read it. */
    val videoStreamBitrate: Long? = null,
    /** The bitrate of the whole file (video and audio): what the container tells, else its size by its length. */
    val containerBitrate: Long? = null,
    /**
     * The subtitle tracks, for the check for videos without subtitles. Null if it wasn't read: what was kept of a file
     * before the subtitles were read, such a file is read again for the check.
     */
    val subtitles: List<SubtitleStream>? = null,
) {
    /**
     * What the duplicate cleanup compares: the bitrate of the video stream, else of the whole file, as
     * [boat.rename.FfprobeVideoProbe] reads it, and for [boat.rename.SpaceSaving] the bitrate of the video alone.
     */
    fun toVideoInfo(): VideoInfo =
        VideoInfo(
            videoCodec, width, height, videoStreamBitrate ?: containerBitrate, durationSeconds,
            videoBitrate = videoBitrate ?: containerBitrate?.let { ReencodeEstimate.videoBitrate(this, it.toDouble()).toLong() },
            audioLanguages = audio.map { it.language },
        )
}

/** What reading a file gave, like [boat.rename.ProbeResult] for the streams. */
sealed interface StreamProbeResult {
    data class Read(val streams: MediaStreams) : StreamProbeResult
    /** [broken] if ffprobe read the file and rejected it, otherwise it said nothing about the file (a timeout, the mount). */
    data class Unreadable(val reason: String, val broken: Boolean = false) : StreamProbeResult
}

fun interface StreamProbe {
    fun probe(file: File): StreamProbeResult
}

/** Reads the streams with `ffprobe`, the file itself is not decoded, only its header. */
class FfprobeStreamProbe(private val command: String = "ffprobe", private val timeoutSeconds: Long = 60) : StreamProbe {

    override fun probe(file: File): StreamProbeResult =
        when (val answer = Ffprobe.run(command, timeoutSeconds, file, listOf("-show_entries", ENTRIES))) {
            is Ffprobe.Answer.Json -> parse(answer.root)?.let { StreamProbeResult.Read(it) } ?: StreamProbeResult.Unreadable("no video stream", broken = true)
            is Ffprobe.Answer.Broken -> StreamProbeResult.Unreadable(answer.reason, broken = true)
            is Ffprobe.Answer.Failed -> StreamProbeResult.Unreadable(answer.reason)
        }

    companion object {
        // mkvmerge writes the bitrate of a stream as tag "BPS" (older versions "BPS-eng"), the mkv stream itself has none
        private const val ENTRIES = "stream=codec_type,codec_name,profile,width,height,bit_rate,channels:" +
                "stream_tags=language,BPS,BPS-eng:stream_disposition=attached_pic,forced:format=duration,bit_rate,size"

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
            val subtitles = streams.filter { it.type() == "subtitle" }.map { stream ->
                SubtitleStream(
                    codec = stream.text("codec_name"),
                    language = stream.obj("tags").text("language")?.takeIf { it != "und" },
                    forced = stream.obj("disposition").number("forced") == 1.0,
                )
            }
            val format = root.obj("format")
            val duration = format.number("duration")?.takeIf { it > 0 }
            return MediaStreams(
                videoCodec = video.text("codec_name"),
                width = video.number("width")?.toInt(),
                height = video.number("height")?.toInt(),
                videoBitrate = video.bitrate(),
                audio = audio,
                durationSeconds = duration,
                videoStreamBitrate = video.number("bit_rate")?.toLong(),
                containerBitrate = format.number("bit_rate")?.toLong()
                    ?: format.number("size")?.let { size -> duration?.let { (size * 8 / it).toLong() } },
                subtitles = subtitles,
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
