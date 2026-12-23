package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * The sound of a video for the transcription clients ([TranscriptionService]): one audio track ([AudioTracks]) as 16 kHz mono
 * FLAC, what whisper listens to, lossless. A two hour film is about 150-200 MB whatever the track (a 5.1 track of several
 * GB as well), instead of the whole video, and the client gets it from boat itself (no webdav to set up). A track with
 * a center channel (5.1, 7.1) is mixed from the dialogue: the center and some of the front left and right, without the
 * surround and LFE. A plain downmix adds their music and effects (and more of the front) to the speech. ffmpeg reads the whole file all the same (the sound is spread over
 * it), at most [maxRunning] at a time (`TRANSCRIPTION_MAX_EXTRACTIONS`), so many clients don't load the server too much.
 */
@Component
class TranscriptionAudio internal constructor(
    private val command: String,
    private val probe: String,
    private val maxRunning: Int,
    private val track: (File, List<String>) -> Int = AudioTracks(probe)::pick,
) {

    @Autowired
    constructor(settings: BoatSettings) : this("ffmpeg", "ffprobe", settings.transcriptionMaxExtractions)

    internal constructor() : this("ffmpeg", "ffprobe", BoatSettings.DEFAULT_TRANSCRIPTION_MAX_EXTRACTIONS)

    sealed interface Result {
        data object Streamed : Result

        /** All of them are running, the client asks again later. */
        data object Busy : Result

        /** Nothing was sent: the video was read and has no audio track. */
        data object NoAudio : Result

        /** Nothing was sent: the file can't be read. */
        data class Failed(val reason: String) : Result
    }

    private val running = Semaphore(maxRunning)

    val isAvailable: Boolean by lazy {
        runCatching {
            val process = ProcessBuilder(command, "-version").redirectErrorStream(true).start()
            process.inputStream.readAllBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false).also { if (!it) logger.info("{} is not installed, videos can't be transcribed", command) }
    }

    internal fun arguments(video: File, channels: Int?, track: Int = 0): List<String> = listOf(
        command, "-nostdin", "-hide_banner", "-loglevel", "error", "-i", video.absolutePath, "-map", "0:a:$track", "-vn", "-sn", "-dn",
    ) + (if (channels != null && channels >= SURROUND_CHANNELS) listOf("-af", DIALOGUE_MIX) else listOf("-ac", "1")) +
            listOf("-ar", "16000", "-c:a", "flac", "-f", "flac", "pipe:1")

    /** The channels of the audio [track], null if ffprobe can't tell (it is mixed down plainly then). */
    internal fun channels(video: File, track: Int = 0): Int? = runCatching {
        val process = ProcessBuilder(probe, "-v", "error", "-select_streams", "a:$track", "-show_entries", "stream=channels", "-of", "csv=p=0", video.absolutePath)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0) output.trim().lineSequence().firstOrNull()?.trim()?.toIntOrNull()
        else null.also { process.destroyForcibly() }
    }.getOrNull()

    /** Whether ffprobe read [video] and found no audio track, false if it couldn't read it. */
    private fun hasNoAudio(video: File): Boolean = runCatching {
        val process = ProcessBuilder(probe, "-v", "error", "-select_streams", "a", "-show_entries", "stream=index", "-of", "csv=p=0", video.absolutePath)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (process.waitFor(PROBE_SECONDS, TimeUnit.SECONDS)) process.exitValue() == 0 && output.isBlank()
        else false.also { process.destroyForcibly() }
    }.getOrDefault(false)

    /**
     * Streams the sound of [video] (the track in one of the [wanted] languages, else the first) to what [open] gives, which is only asked for once ffmpeg sent its first bytes: a
     * video ffmpeg can't read gives [Result.Failed] with nothing sent (an error status can still be answered).
     */
    fun stream(video: File, wanted: List<String> = emptyList(), open: () -> OutputStream): Result {
        if (!running.tryAcquire()) return Result.Busy
        try {
            val number = track(video, wanted)
            val process = ProcessBuilder(arguments(video, channels(video, number), number)).redirectError(ProcessBuilder.Redirect.PIPE).start()
            val errors = StringBuilder()
            val errorReader = Thread.ofVirtual().start {
                process.errorStream.bufferedReader().useLines { lines -> lines.forEach { if (errors.length < MAX_ERROR_LENGTH) errors.appendLine(it) } }
            }
            try {
                val sent = copy(process.inputStream, open)
                val exit = process.waitFor()
                errorReader.join()
                return when {
                    exit == 0 && sent > 0 -> Result.Streamed
                    sent == 0L && hasNoAudio(video) -> Result.NoAudio
                    sent == 0L -> Result.Failed(errors.toString().trim().ifEmpty { "ffmpeg ended with $exit" }.take(MAX_ERROR_LENGTH))
                    // cut off: the client finds the end missing and tells it failed
                    else -> Result.Failed("ffmpeg ended with $exit after $sent bytes: ${errors.toString().trim()}".take(MAX_ERROR_LENGTH))
                }
            } finally {
                // a client which went away mid stream: ffmpeg stops reading the video
                process.destroyForcibly()
            }
        } finally {
            running.release()
        }
    }

    /** Copies [input] to the stream [open] gives on the first bytes, how many were copied. */
    private fun copy(input: InputStream, open: () -> OutputStream): Long {
        val buffer = ByteArray(BUFFER_BYTES)
        var output: OutputStream? = null
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            val out = output ?: open().also { output = it }
            out.write(buffer, 0, read)
            total += read
        }
        output?.flush()
        return total
    }

    companion object {
        private val logger by LoggerDelegate()
        /** 5.1 and up have a center channel, where the dialogue is. */
        private const val SURROUND_CHANNELS = 6
        internal const val DIALOGUE_MIX = "pan=mono|c0=FC+0.3*FL+0.3*FR"
        private const val PROBE_SECONDS = 60L
        private const val BUFFER_BYTES = 64 * 1024
        private const val MAX_ERROR_LENGTH = 500
    }
}
