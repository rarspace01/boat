package boat.jobs

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Loads the next release while boat still runs, with the script that started it (`runBoat.sh --download`, it also checks
 * the checksum). The script takes the jar after the end of boat, and loads it itself if this failed. Does nothing if
 * boat wasn't started by the script.
 */
@Component
class UpdateDownload internal constructor(private val settings: BoatSettings, private val maxWait: Duration) {
    @Autowired
    constructor(settings: BoatSettings) : this(settings, MAX_WAIT)

    fun run() {
        val script = settings.updateScript ?: return
        logger.info("loading the next release before the restart")
        // its messages go where those of the script go which started boat
        val process = ProcessBuilder(script, "--download").inheritIO().start()
        if (!process.waitFor(maxWait.toMillis(), TimeUnit.MILLISECONDS)) {
            logger.warn("the next release isn't loaded after {} s, restarting without it", maxWait.toSeconds())
            // the script doesn't end its wget
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
        } else if (process.exitValue() != 0) {
            logger.warn("the next release could not be loaded, it is tried again after the end of boat")
        }
    }

    companion object {
        private val logger by LoggerDelegate()
        private val MAX_WAIT: Duration = Duration.ofMinutes(5)
    }
}
