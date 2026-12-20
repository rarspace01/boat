package boat.jobs

import boat.transfer.TransferStatus
import boat.core.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.time.Duration
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import boat.transfer.TransferService

/**
 * Ends the process for a restart (the deployment calls `/boat/shutdown`, the version check finds a new release, an admin
 * restarts it, see [boat.web.admin.RestartController]), but not
 * in the middle of an upload: the file would start again from 0 after the restart, which costs traffic at the hoster.
 * It waits until no transfer is uploading, at most [maxWait]; meanwhile no new upload starts ([isShuttingDown]).
 */
@Service
class ShutdownService internal constructor(
    private val transferService: TransferService,
    private val exit: (Int) -> Unit,
    private val pollInterval: Duration,
    private val maxWait: Duration,
) {
    @Autowired
    constructor(transferService: TransferService) :
            this(transferService, { exitProcess(it) }, Duration.ofSeconds(10), MAX_WAIT)

    @Volatile
    private var shuttingDown = false

    /** Set once a shutdown was asked for, the uploads which wait don't start any more. */
    val isShuttingDown: Boolean get() = shuttingDown

    /** Starts the shutdown and tells what happens, a second request while one waits changes nothing. */
    @Synchronized
    fun shutdownWhenNoUploadIsRunning(reason: String): String {
        if (shuttingDown) return "a shutdown is already waiting for the running upload"
        shuttingDown = true
        val uploading = isUploading()
        logger.info("shutdown ({}){}", reason, if (uploading) ", waiting for the running upload, at most ${maxWait.toMinutes()} min" else "")
        thread(name = "shutdown") {
            // the answer of the request goes out first
            Thread.sleep(minOf(1000, pollInterval.toMillis()))
            val giveUpAt = System.nanoTime() + maxWait.toNanos()
            while (isUploading() && System.nanoTime() < giveUpAt) Thread.sleep(pollInterval.toMillis())
            if (isUploading()) logger.warn("the upload is still running after {} min, shutting down anyway", maxWait.toMinutes())
            exit(0)
        }
        return if (uploading) "shutting down/restarting after the running upload (at most ${maxWait.toMinutes()} min)" else "shutting down/restarting"
    }

    /**
     * Ends the process right away, also while an upload runs or a shutdown waits for it: the upload is cut off and starts
     * again from 0 after the restart ([boat.download.DriveUploader.resumeInterruptedUploads]).
     */
    @Synchronized
    fun shutdownNow(reason: String): String {
        shuttingDown = true
        logger.warn("shutdown now ({}){}", reason, if (isUploading()) ", the running upload is cut off" else "")
        thread(name = "shutdown-now") {
            // the answer of the request goes out first
            Thread.sleep(minOf(1000, pollInterval.toMillis()))
            exit(0)
        }
        return "restarting now"
    }

    private fun isUploading(): Boolean =
        runCatching { transferService.getAll().any { it.transferStatus == TransferStatus.UPLOADING_TO_DRIVE } }
            .onFailure { logger.warn("can't tell if an upload is running: {}", it.message) }
            .getOrDefault(false)

    companion object {
        private val logger by LoggerDelegate()
        val MAX_WAIT: Duration = Duration.ofMinutes(60)
    }
}
