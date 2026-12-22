package boat.subtitles

import boat.core.LoggerDelegate
import boat.reencode.FfprobeStreamProbe
import boat.reencode.StreamProbeResult
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** What syncing a subtitle gave. */
sealed interface SyncResult {
    /**
     * The subtitle was moved by [offsetSeconds] and stretched by [scale] (another frame rate). [fit] tells how well its
     * lines then lie on the speech of the video, beyond chance: 1 all of them, 0 no better than a subtitle of another video.
     */
    data class Synced(val fit: Double, val offsetSeconds: Double, val scale: Double) : SyncResult

    data class Failed(val reason: String) : SyncResult
}

/**
 * Fits the timing of a subtitle to its video with `ffsubsync` (https://github.com/smacke/ffsubsync, a python tool, it has
 * to be installed, the Docker image has it): it finds where the video has speech and moves (and stretches, for another
 * frame rate) the subtitle so its lines lie on it. For a subtitle of another release, found by id rather than by the
 * hash of the very file. It decodes the whole sound of the video, which on the rclone mount means reading the whole file.
 *
 * Always against the sound (`--vad webrtc`): by default ffsubsync takes the subtitles inside the video if there are any,
 * then it doesn't tell how much speech it found, which the fit needs, and those may only be the forced ones.
 *
 * ffsubsync takes the best timing it finds also for a subtitle of another video, so the result is checked: [fit]
 * compares how often subtitle and speech agree with how often they would by chance.
 */
@Component
class SubtitleSync internal constructor(
    private val command: String,
    private val timeoutMinutes: Long,
    private val duration: (File) -> Double?,
) {
    @Autowired
    constructor() : this(DEFAULT_COMMAND, DEFAULT_TIMEOUT_MINUTES, ::probedDuration)

    /** Whether ffsubsync can be run, asked once. */
    val isAvailable: Boolean by lazy {
        runCatching {
            val process = ProcessBuilder(command, "--version").redirectErrorStream(true).start()
            process.inputStream.readAllBytes()
            process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false).also { if (!it) logger.info("{} is not installed, subtitles found by id can't be synced", command) }
    }

    /** Syncs the subtitle [input] to the [video] and writes it as [output] (srt). */
    fun sync(video: File, input: File, output: File): SyncResult {
        val seconds = duration(video) ?: return SyncResult.Failed("the length of the video can't be read")
        val text = try {
            // no shell: a file name can't break out of the arguments
            val process = ProcessBuilder(command, video.absolutePath, "-i", input.absolutePath, "-o", output.absolutePath, "--vad", "webrtc")
                .redirectErrorStream(true)
                .apply { environment()["COLUMNS"] = "250" }
                .start()
            val answer = CompletableFuture.supplyAsync({ process.inputStream.readAllBytes().toString(Charsets.UTF_8) }, outputReaders)
            if (!process.waitFor(timeoutMinutes, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                return SyncResult.Failed("ffsubsync took more than $timeoutMinutes minutes")
            }
            val output = answer.get(10, TimeUnit.SECONDS)
            if (process.exitValue() != 0) return SyncResult.Failed("ffsubsync failed: ${output.trim().lines().lastOrNull().orEmpty().take(200)}")
            output
        } catch (e: Exception) {
            return SyncResult.Failed("ffsubsync can't be run: ${e.message}")
        }
        val alignment = parse(text) ?: return SyncResult.Failed("the answer of ffsubsync can't be read")
        val cues = output.takeIf { it.isFile }?.let { cues(it.readText()) }?.takeIf { it.isNotEmpty() }
            ?: return SyncResult.Failed("ffsubsync wrote no subtitle")
        return SyncResult.Synced(fit(alignment, seconds, cues), alignment.offsetSeconds, alignment.scale)
    }

    /** What ffsubsync tells of its alignment. [speechFrames]: the 10 ms frames of the video with speech. */
    internal data class Alignment(val speechFrames: Double, val score: Double, val offsetSeconds: Double, val scale: Double)

    companion object {
        private val logger by LoggerDelegate()
        private val outputReaders = Executors.newVirtualThreadPerTaskExecutor()

        const val DEFAULT_COMMAND = "ffsubsync"
        const val DEFAULT_TIMEOUT_MINUTES = 30L

        /** ffsubsync looks at the speech in steps of 10 ms. */
        private const val FRAMES_PER_SECOND = 100.0

        private fun probedDuration(video: File): Double? =
            (FfprobeStreamProbe().probe(video) as? StreamProbeResult.Read)?.streams?.durationSeconds

        private fun number(text: String, label: String): Double? =
            Regex("""${Regex.escape(label)}:\s*(-?[0-9]+(?:\.[0-9]+)?)""").findAll(text).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()

        /** The log of ffsubsync ("score: 10544.000", "offset seconds: -2.430", ...), null if it doesn't tell them. */
        internal fun parse(text: String): Alignment? {
            return Alignment(
                speechFrames = number(text, "total of speech segments") ?: return null,
                score = number(text, "score") ?: return null,
                offsetSeconds = number(text, "offset seconds") ?: return null,
                scale = number(text, "framerate scale factor") ?: 1.0,
            )
        }

        private val timePattern = Regex("""(\d+):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d+):(\d{2}):(\d{2})[,.](\d{1,3})""")

        /** The lines of a srt subtitle as (start, end) in seconds. */
        internal fun cues(srt: String): List<Pair<Double, Double>> = timePattern.findAll(srt).map { match ->
            val v = match.groupValues
            fun seconds(h: String, m: String, s: String, ms: String) = h.toDouble() * 3600 + m.toDouble() * 60 + s.toDouble() + ms.padEnd(3, '0').toDouble() / 1000
            seconds(v[1], v[2], v[3], v[4]) to seconds(v[5], v[6], v[7], v[8])
        }.filter { (start, end) -> end > start }.toList()

        /**
         * How well the synced subtitle ([cues]) lies on the speech of the video ([durationSeconds] long), beyond chance.
         * ffsubsync's score is the agreement of the two speech signals (+1 per frame both have speech or both have none,
         * -1 otherwise) over the frames of the subtitle; two unrelated signals agree as often as their shares of speech
         * make likely. 1 is a perfect fit, 0 no better than chance.
         */
        internal fun fit(alignment: Alignment, durationSeconds: Double, cues: List<Pair<Double, Double>>): Double {
            val end = cues.maxOf { it.second }
            val frames = end * FRAMES_PER_SECOND
            if (frames <= 0 || durationSeconds <= 0) return 0.0
            val agreement = ((1 + alignment.score / frames) / 2).coerceIn(0.0, 1.0)
            val subtitleSpeech = (cues.sumOf { it.second - it.first } / end).coerceIn(0.0, 1.0)
            val videoSpeech = (alignment.speechFrames / (durationSeconds * FRAMES_PER_SECOND)).coerceIn(0.0, 1.0)
            val chance = videoSpeech * subtitleSpeech + (1 - videoSpeech) * (1 - subtitleSpeech)
            if (chance >= 1) return 0.0
            return ((agreement - chance) / (1 - chance)).coerceIn(0.0, 1.0)
        }
    }
}
