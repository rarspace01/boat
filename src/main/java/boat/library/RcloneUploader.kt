package boat.library

import boat.core.Formatting
import boat.core.LoggerDelegate
import com.google.gson.JsonParser
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.Files
import java.net.URI
import java.time.Duration
import kotlin.math.roundToLong

/** Progress snapshot parsed from rclone's `--stats-one-line` output (or [SKIPPED] when already complete). */
data class RcloneProgress(
    val transferredBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSecond: Long = 0L,
    val eta: Duration? = null,
    val skipped: Boolean = false,
) {
    companion object {
        val SKIPPED = RcloneProgress(skipped = true)
    }
}

/**
 * Copies a remote file into the rclone remote. The arguments are passed to rclone directly instead of through a
 * shell, so urls and paths can't break out of the command.
 */
@Component
class RcloneUploader internal constructor(
    private val statsInterval: String,
    // tests run a stand-in script instead of the real rclone
    private val rclone: RcloneClient = RcloneClient(),
) {
    @Autowired
    constructor(rclone: RcloneClient) : this(DEFAULT_STATS_INTERVAL, rclone)

    /** For tests, with the settings of boat.cfg. */
    constructor() : this(DEFAULT_STATS_INTERVAL)

    /**
     * rclone replaces a file which is already there. If the file is known to have [expectedSize] bytes and the target
     * already has that size, it is complete, so it isn't downloaded again. A file of another size (e.g. a partial
     * one) is replaced.
     */
    fun copyUrl(
        url: String,
        destinationPath: String,
        expectedSize: Long? = null,
        onProgress: (RcloneProgress) -> Unit = {},
    ): Boolean {
        if (expectedSize != null && expectedSize > 0 && existingFileSize(destinationPath) == expectedSize) {
            log.info("skipped, [{}] already exists with {} bytes", destinationPath, expectedSize)
            onProgress(RcloneProgress.SKIPPED)
            return true
        }
        log.info("D>[{}]", destinationPath)
        val arguments = listOf(
            "--retries", "1",
            "--stats", statsInterval,
            "--stats-log-level", "NOTICE",
            "--stats-one-line",
            "copyurl",
            url,
            destinationPath.replace("'", ""),
        )
        // the direct link of the hoster downloads the file without login until it expires, the log only gets its host
        log.info(withoutLink(rclone.commandLine(arguments).joinToString(" "), url))
        val exitCode = try {
            rclone.stream(arguments) { rawLine ->
                val line = withoutLink(rawLine, url)
                if (isErrorLine(line)) log.error("rclone: {}", line) else log.info("rclone: {}", line)
                parseProgress(line)?.let { progress ->
                    runCatching { onProgress(progress) }
                        .onFailure { log.warn("progress callback failed: {}", it.message) }
                }
            }
        } catch (e: IOException) {
            log.error("upload failed: {} - {}", destinationPath, e.message)
            return false
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            log.error("upload failed: {} - {}", destinationPath, e.message)
            return false
        }
        return if (exitCode != 0) {
            log.error("upload failed with exit code {}: {}", exitCode, destinationPath)
            false
        } else {
            log.info("DF>[{}]", destinationPath)
            true
        }
    }

    /** Writes [text] as the file [destinationPath], replacing one which is there. */
    fun copyText(text: String, destinationPath: String): Boolean {
        val file = Files.createTempFile("boat", ".txt")
        return try {
            Files.writeString(file, text)
            val result = rclone.run(listOf("--retries", "1", "copyto", file.toString(), destinationPath.replace("'", "")), COPY_TEXT_TIMEOUT_SECONDS)
            (result?.exitCode == 0).also { if (!it) log.error("could not write [{}]: {}", destinationPath, result?.error ?: "timeout") }
        } catch (e: IOException) {
            log.error("could not write [{}]: {}", destinationPath, e.message)
            false
        } finally {
            Files.deleteIfExists(file)
        }
    }

    /** Whether the rclone program can be run, by its version output. */
    fun isInstalled(): Boolean = rclone.isInstalled()

    /** The size of the file at [path], null if there is no file (or rclone can't tell). */
    /**
     * [path], or the first "name.dupN.ext" next to it (the mark of the rename run for a second version) if another file has
     * that name. A file of [size] bytes is the one of an earlier try. Fails if rclone can't tell, so nothing is overwritten.
     */
    fun freePathFor(path: String, size: Long): String {
        val stem = path.substringBeforeLast('.')
        val extension = path.substringAfterLast('.')
        return (0..MAX_VERSIONS).map { if (it == 0) path else "$stem.dup$it.$extension" }.firstOrNull { isFree(it, size) }
            ?: throw IOException("no free name for [$path]")
    }

    private fun isFree(path: String, size: Long): Boolean {
        val result = rclone.run(listOf("lsjson", "--stat", path.replace("'", "")), STAT_TIMEOUT_SECONDS)
        return when (result?.exitCode) {
            in CloudFileService.NOT_FOUND_EXIT_CODES -> true
            0 -> JsonParser.parseString(result.output).asJsonObject["Size"]?.asLong == size
            else -> throw IOException("rclone can't tell if [$path] exists: ${result?.error?.trim() ?: "it took too long"}")
        }
    }

    internal fun existingFileSize(path: String): Long? {
        return try {
            val result = rclone.run(listOf("lsjson", "--stat", path.replace("'", "")), STAT_TIMEOUT_SECONDS) ?: return null
            if (result.exitCode != 0) return null
            val json = JsonParser.parseString(result.output).asJsonObject
            if (json["IsDir"]?.asBoolean == true) null else json["Size"]?.asLong?.takeIf { it >= 0 }
        } catch (e: Exception) {
            log.warn("could not check if [{}] exists: {}", path, e.message)
            null
        }
    }

    companion object {
        private const val STAT_TIMEOUT_SECONDS = 30L
        private const val MAX_VERSIONS = 20
        private const val COPY_TEXT_TIMEOUT_SECONDS = 120L
        private const val DEFAULT_STATS_INTERVAL = "5s"
        private val log by LoggerDelegate()
        // rclone log lines look like "2026/10/21 07:08:55 ERROR : Attempt 1/3 failed ..."
        private val errorLinePattern = Regex("^\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)? (?:ERROR|CRITICAL)\\s*:")
        // rclone --stats-one-line looks like "2026/12/01 09:33:04 NOTICE:   100 KiB / 300 KiB, 33%, 199.982 KiB/s, ETA 1s"
        private val progressLinePattern = Regex(
            "^(?:\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)? (?:NOTICE|INFO)\\s*:|Transferred\\s*:)\\s*" +
                "(\\d+(?:\\.\\d+)?)\\s*([KMGTPE]?i?B)\\s*/\\s*(\\d+(?:\\.\\d+)?)\\s*([KMGTPE]?i?B),\\s*\\d+%(?:\\s*\\([^)]*\\))?,\\s*" +
                "(\\d+(?:\\.\\d+)?)\\s*([KMGTPE]?i?B)/s,\\s*ETA\\s+(\\S+)",
            RegexOption.IGNORE_CASE,
        )
        private val durationTokenPattern = Regex("(\\d+(?:\\.\\d+)?)(w|d|h|m(?!s)|s|ms)", RegexOption.IGNORE_CASE)

        internal fun isErrorLine(line: String): Boolean = errorLinePattern.containsMatchIn(line)

        /** Parses an rclone `--stats-one-line` (or `Transferred:`) line, or returns null for other log lines. */
        internal fun parseProgress(line: String): RcloneProgress? {
            val match = progressLinePattern.find(line) ?: return null
            val transferred = Formatting.parseByteSize(match.groupValues[1], match.groupValues[2]) ?: return null
            val total = Formatting.parseByteSize(match.groupValues[3], match.groupValues[4]) ?: return null
            val speed = Formatting.parseByteSize(match.groupValues[5], match.groupValues[6]) ?: return null
            val eta = parseDuration(match.groupValues[7])
            return RcloneProgress(
                transferredBytes = transferred,
                totalBytes = total,
                speedBytesPerSecond = speed,
                eta = eta,
            )
        }

        private fun parseDuration(text: String): Duration? {
            if (text == "-") return null
            val matches = durationTokenPattern.findAll(text).toList()
            if (matches.isEmpty()) return null
            var millis = 0.0
            for (match in matches) {
                val value = match.groupValues[1].toDoubleOrNull() ?: return null
                val unitMillis = when (match.groupValues[2].lowercase()) {
                    "w" -> 7.0 * 86_400_000.0
                    "d" -> 86_400_000.0
                    "h" -> 3_600_000.0
                    "m" -> 60_000.0
                    "s" -> 1_000.0
                    "ms" -> 1.0
                    else -> return null
                }
                millis += value * unitMillis
            }
            return Duration.ofMillis(millis.roundToLong())
        }

        /** [text] with the [url] replaced by its host, e.g. "https://cdn.example/…". */
        internal fun withoutLink(text: String, url: String): String {
            if (url.isEmpty()) return text
            val host = runCatching { URI.create(url) }.getOrNull()?.let { "${it.scheme}://${it.host}/…" } ?: "<link>"
            return text.replace(url, host)
        }
    }
}
