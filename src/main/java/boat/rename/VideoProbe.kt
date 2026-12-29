package boat.rename

import boat.core.LoggerDelegate
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What is known about a video file: the first video stream and the length of the file. */
data class VideoInfo(
    val codec: String?,
    val width: Int?,
    val height: Int?,
    /** bits per second of the whole file if the stream doesn't tell */
    val bitrate: Long?,
    val durationSeconds: Double?,
    /** bits per second of the video alone, guessed from the size without the sound if the file doesn't tell; null if unknown */
    val videoBitrate: Long? = null,
    /** the language of each audio track, null for a track without one; the list is null if the tracks weren't read */
    val audioLanguages: List<String?>? = null,
)

/** What reading a file gave: the video, a file ffprobe rejects, or no answer which tells something about the file. */
sealed interface ProbeResult {
    data class Read(val info: VideoInfo) : ProbeResult

    /** ffprobe read the file and rejected it (not a video, damaged): it is broken. */
    data class Broken(val reason: String) : ProbeResult

    /** No answer about the file itself: a timeout, an I/O error on the mount, ffprobe not there. Says nothing about the file. */
    data class Failed(val reason: String) : ProbeResult
}

fun interface VideoProbe {
    fun probe(file: File): ProbeResult
}

/** Reads the video metadata with `ffprobe`, see [Ffprobe]. */
class FfprobeVideoProbe(private val command: String = "ffprobe", private val timeoutSeconds: Long = 60) : VideoProbe {

    override fun probe(file: File): ProbeResult =
        result(Ffprobe.run(command, timeoutSeconds, file, listOf("-select_streams", "v:0", "-show_entries", ENTRIES)))

    companion object {
        private const val ENTRIES = "stream=codec_name,width,height,bit_rate:format=duration,bit_rate,size"

        /**
         * Only a file ffprobe really rejects is broken. Any other error (an I/O error of the mount, a missing file) and an
         * answer which can't be parsed say nothing about the file.
         */
        internal fun classify(exitCode: Int, output: String, error: String): ProbeResult = result(Ffprobe.answer(exitCode, output, error))

        private fun result(answer: Ffprobe.Answer): ProbeResult =
            when (answer) {
                is Ffprobe.Answer.Json -> parse(answer.root)?.let { ProbeResult.Read(it) } ?: ProbeResult.Broken("no video stream")
                is Ffprobe.Answer.Broken -> ProbeResult.Broken(answer.reason)
                is Ffprobe.Answer.Failed -> ProbeResult.Failed(answer.reason)
            }

        /** The answer of `ffprobe -of json`, null if there is no video stream or the answer is not what we expect. */
        internal fun parse(json: String): VideoInfo? =
            runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull()?.let { parse(it) }

        private fun parse(root: JsonObject): VideoInfo? {
            val stream = root["streams"]?.takeIf { it.isJsonArray }?.asJsonArray?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                ?: return null
            val format = root["format"]?.takeIf { it.isJsonObject }?.asJsonObject
            val duration = format.number("duration")?.takeIf { it > 0 }
            val bitrate = stream.number("bit_rate")?.toLong()
                ?: format.number("bit_rate")?.toLong()
                ?: format.number("size")?.let { size -> duration?.let { (size * 8 / it).toLong() } }
            return VideoInfo(
                codec = stream["codec_name"]?.takeIf { !it.isJsonNull }?.asString,
                width = stream.number("width")?.toInt(),
                height = stream.number("height")?.toInt(),
                bitrate = bitrate,
                durationSeconds = duration,
            )
        }

        private fun JsonObject?.number(name: String): Double? = Ffprobe.number(this, name)
    }
}

/**
 * Runs `ffprobe` (part of ffmpeg, it has to be installed) for one file and tells what it answered. The command gets its
 * arguments directly, there is no shell, so a file name can't break out of it. The files are downloads from strangers:
 * ffprobe may only open local files, a "video" which is a playlist or a concat list can't get it to fetch urls (ffmpeg
 * refuses that by default as well, the whitelist doesn't depend on the build).
 */
internal object Ffprobe {
    private val logger by LoggerDelegate()

    private val outputReaders = Executors.newVirtualThreadPerTaskExecutor()

    /** What ffprobe writes for a file it read and doesn't take, as opposed to one it couldn't read (I/O error, missing). */
    private val rejectedMarkers = listOf("Invalid data found when processing input", "moov atom not found")

    sealed interface Answer {
        /** The answer of `-of json`. */
        data class Json(val root: JsonObject) : Answer

        /** ffprobe read the file and rejected it (not a video, damaged). */
        data class Broken(val reason: String) : Answer

        /** No answer about the file itself: a timeout, an I/O error on the mount, ffprobe not there. */
        data class Failed(val reason: String) : Answer
    }

    /** Runs [command] with the [selection] (`-show_entries` and the like) for the [file], the answer as json. */
    fun run(command: String, timeoutSeconds: Long, file: File, selection: List<String>): Answer {
        return try {
            val process = ProcessBuilder(
                listOf(command, "-v", "error", "-protocol_whitelist", "file") + selection + listOf("-of", "json", "-i", file.absolutePath)
            ).start()
            // the answer is read while waiting on threads of its own, a ffprobe which hangs must not hold us longer than the timeout
            val output = CompletableFuture.supplyAsync({ process.inputStream.readAllBytes().toString(Charsets.UTF_8) }, outputReaders)
            val error = CompletableFuture.supplyAsync({ process.errorStream.readAllBytes().toString(Charsets.UTF_8) }, outputReaders)
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                logger.warn("ffprobe took more than {}s for {}", timeoutSeconds, file)
                return Answer.Failed("timeout after ${timeoutSeconds}s")
            }
            answer(process.exitValue(), output.get(5, TimeUnit.SECONDS), error.get(5, TimeUnit.SECONDS))
        } catch (e: Exception) {
            logger.warn("could not run {} for {}: {}", command, file, e.message)
            Answer.Failed("could not run ffprobe: ${e.message}")
        }
    }

    /**
     * Only a file ffprobe really rejects is broken. Any other error (an I/O error of the mount, a missing file) and an
     * answer which can't be parsed say nothing about the file.
     */
    fun answer(exitCode: Int, output: String, error: String): Answer {
        val message = error.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty()
        if (exitCode != 0) {
            return if (rejectedMarkers.any { error.contains(it) }) Answer.Broken(message)
            else Answer.Failed("ffprobe exited with $exitCode: $message")
        }
        return runCatching { JsonParser.parseString(output).asJsonObject }.getOrNull()?.let { Answer.Json(it) }
            ?: Answer.Failed("unexpected answer of ffprobe")
    }

    // ffprobe writes numbers like bit_rate and duration as strings
    fun number(json: JsonObject?, name: String): Double? =
        json?.get(name)?.takeIf { !it.isJsonNull && it.isJsonPrimitive }?.asString?.toDoubleOrNull()
}
