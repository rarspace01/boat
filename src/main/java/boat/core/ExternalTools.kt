package boat.core

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The programs boat runs (the Docker image has them all), and whether they can be run here, for the status page: a
 * missing one only turns off what needs it. Each is asked for its version, all at the same time; the answer is kept for
 * [keepFor] so the status page stays quick.
 */
@Component
class ExternalTools internal constructor(
    private val tools: List<Tool>,
    private val clock: () -> Instant,
    private val keepFor: Duration,
) {
    @Autowired
    constructor() : this(TOOLS, Instant::now, Duration.ofMinutes(5))

    /** A program, run as `[command] [versionArguments]`, and what of boat needs it. */
    data class Tool(val command: String, val versionArguments: List<String>, val neededFor: String)

    /** [version] the first line of its answer, null if it can't be run. */
    data class Check(val tool: Tool, val version: String?) {
        val isInstalled: Boolean get() = version != null
    }

    private class Checked(val at: Instant, val checks: List<Check>)

    @Volatile
    private var last: Checked? = null

    /** The tools and whether they can be run, from the last check if it is recent. */
    fun checks(): List<Check> {
        val now = clock()
        last?.takeIf { Duration.between(it.at, now) < keepFor }?.let { return it.checks }
        return Parallel.all(tools.map { tool -> { Check(tool, version(tool)) } }).also { last = Checked(now, it) }
    }

    companion object {
        private val logger by LoggerDelegate()
        private const val TIMEOUT_SECONDS = 10L
        private const val MAX_VERSION_LENGTH = 80

        val TOOLS = listOf(
            Tool("ffprobe", listOf("-version"), "duplicates, the re-encode estimate, missing subtitles"),
            Tool("ffmpeg", listOf("-version"), "syncing subtitles (ffsubsync decodes the sound with it)"),
            Tool("ffsubsync", listOf("--version"), "syncing the subtitles found by id"),
            Tool("mkvpropedit", listOf("--version"), "writing the spoken language into mkv videos (mkvmerge of the same package: the subtitles)"),
            Tool("rclone", listOf("version"), "the library"),
        )

        /** The first line of the answer to the version arguments, null if the tool can't be run or fails. */
        internal fun version(tool: Tool): String? = try {
            val process = ProcessBuilder(listOf(tool.command) + tool.versionArguments).redirectErrorStream(true).start()
            // all of it (a few KiB), a tool whose answer isn't read to the end may fail writing it
            val answer = Parallel.async { process.inputStream.readAllBytes().toString(Charsets.UTF_8) }
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                null
            } else {
                val firstLine = answer.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                firstLine?.takeIf { process.exitValue() == 0 }?.let { shorten(it) }
            }
        } catch (e: Exception) {
            logger.debug("{} can't be run: {}", tool.command, e.message)
            null
        }

        /** "ffprobe version 9.1 Copyright (c) 2007-2026 the FFmpeg developers" → "ffprobe version 9.1". */
        internal fun shorten(line: String): String =
            line.substringBefore(" Copyright").take(MAX_VERSION_LENGTH)
    }
}
