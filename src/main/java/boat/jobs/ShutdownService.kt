package boat.jobs

import boat.transfer.TransferStatus
import boat.core.LoggerDelegate
import boat.core.ShutdownGuard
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
 * It waits until no transfer is uploading and no video is being written ([ShutdownGuard]), at most [maxWait]; meanwhile
 * none of them starts ([isShuttingDown]). Before that the next release is loaded ([UpdateDownload]), so boat isn't down for
 * the time of the download.
 */
@Service
class ShutdownService internal constructor(
    private val transferService: TransferService,
    private val exit: (Int) -> Unit,
    private val pollInterval: Duration,
    private val maxWait: Duration,
    private val guard: ShutdownGuard = ShutdownGuard(),
    private val downloadUpdate: () -> Unit = {},
) {
    @Autowired
    constructor(transferService: TransferService, guard: ShutdownGuard, updateDownload: UpdateDownload) :
            this(transferService, { exitProcess(it) }, Duration.ofSeconds(10), MAX_WAIT, guard, updateDownload::run)

    @Volatile
    private var shuttingDown = false

    /** Set once a shutdown was asked for, the uploads which wait don't start any more. */
    val isShuttingDown: Boolean get() = shuttingDown

    /** Starts the shutdown and tells what happens, a second request while one waits changes nothing. */
    @Synchronized
    fun shutdownWhenNoUploadIsRunning(reason: String): String {
        if (shuttingDown) return "a shutdown is already waiting for the running upload or video"
        shuttingDown = true
        guard.close()
        val uploading = isUploading()
        val busy = uploading || guard.isBusy
        val what = if (uploading) "upload" else "video"
        logger.info("shutdown ({}){}", reason, if (busy) ", waiting for the running $what, at most ${maxWait.toMinutes()} min" else "")
        thread(name = "shutdown") {
            // the answer of the request goes out first
            Thread.sleep(minOf(1000, pollInterval.toMillis()))
            runCatching { downloadUpdate() }.onFailure { logger.warn("loading the next release failed: {}", it.message) }
            val giveUpAt = System.nanoTime() + maxWait.toNanos()
            while ((isUploading() || guard.isBusy) && System.nanoTime() < giveUpAt) Thread.sleep(pollInterval.toMillis())
            if (isUploading() || guard.isBusy) logger.warn("the upload or video is still running after {} min, shutting down anyway", maxWait.toMinutes())
            exit(0)
        }
        return if (busy) "shutting down/restarting after the running $what (at most ${maxWait.toMinutes()} min)" else "shutting down/restarting"
    }

    /**
     * Ends the process right away, also while an upload runs or a shutdown waits for it: the upload is cut off and starts
     * again from 0 after the restart ([boat.download.DriveUploader.resumeInterruptedUploads]).
     */
    @Synchronized
    fun shutdownNow(reason: String): String {
        shuttingDown = true
        guard.close()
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
