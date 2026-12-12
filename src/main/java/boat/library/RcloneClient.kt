package boat.library

import boat.config.BoatSettings
import boat.utilities.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs rclone, for everything boat does with the library (listings, moves, deletes, uploads). The arguments are passed
 * to rclone directly instead of through a shell, so urls and paths can't break out of the command. rclone verifies
 * certificates unless `RCLONE_NO_CHECK_CERTIFICATE=true`, e.g. for a webdav remote with a self-signed certificate.
 */
@Component
class RcloneClient internal constructor(
    /** The rclone program, a stand-in script in tests. */
    private val executable: String,
    private val settings: BoatSettings,
) {
    @Autowired
    constructor(settings: BoatSettings) : this("rclone", settings)

    /** With the settings of boat.cfg, e.g. for tests with a stand-in [executable]. */
    constructor(executable: String = "rclone") : this(executable, BoatSettings())

    /** What rclone printed and its exit code. */
    class Result(val output: String, val error: String, val exitCode: Int)

    /** The whole command for [arguments], e.g. to log it. */
    fun commandLine(arguments: List<String>): List<String> =
        listOf(executable) + certificateArguments(settings.rcloneNoCheckCertificate) + arguments

    /**
     * Runs rclone and reads its output and errors while it runs: a listing is several MB, with nobody reading, rclone
     * would wait on the full pipe. Null if rclone didn't finish within [timeoutSeconds], then it is stopped with its
     * children (they would keep the output open). Throws if rclone can't be started.
     */
    fun run(arguments: List<String>, timeoutSeconds: Long): Result? {
        val command = commandLine(arguments)
        val process = start(command, mergeErrors = false)
        val output = CompletableFuture.supplyAsync({ process.inputStream.readAllBytes().toString(Charsets.UTF_8) }, outputReaders)
        val error = CompletableFuture.supplyAsync({ process.errorStream.readAllBytes().toString(Charsets.UTF_8) }, outputReaders)
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            logger.warn("rclone took more than {}s, stopped it: {}", timeoutSeconds, command.joinToString(" "))
            return null
        }
        return Result(output.get(5, TimeUnit.SECONDS), error.get(5, TimeUnit.SECONDS), process.exitValue())
    }

    /**
     * Runs rclone until it ends (an upload takes hours), its output and errors line by line to [onLine] while it runs.
     * Returns the exit code, throws if rclone can't be started or the thread is interrupted.
     */
    fun stream(arguments: List<String>, onLine: (String) -> Unit): Int {
        val process = start(commandLine(arguments), mergeErrors = true)
        process.inputStream.bufferedReader().useLines { lines -> lines.forEach(onLine) }
        return process.waitFor()
    }

    /** Whether the rclone program can be run, by its version output. */
    fun isInstalled(): Boolean = runCatching {
        run(listOf("version"), VERSION_TIMEOUT_SECONDS)?.output?.contains("rclone v") == true
    }.getOrDefault(false)

    private fun start(command: List<String>, mergeErrors: Boolean): Process =
        ProcessBuilder(command)
            .directory(File(System.getProperty("user.home")))
            .redirectErrorStream(mergeErrors)
            .start()

    companion object {
        private val logger by LoggerDelegate()
        private const val VERSION_TIMEOUT_SECONDS = 30L

        /** Reading the output blocks until rclone ends, so not on the common pool, where it would hold threads others need. */
        private val outputReaders = Executors.newVirtualThreadPerTaskExecutor()

        fun certificateArguments(noCheckCertificate: Boolean): List<String> =
            if (noCheckCertificate) listOf("--no-check-certificate") else emptyList()
    }
}
