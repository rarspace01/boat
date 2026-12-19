package boat.subscription

import boat.core.LoggerDelegate
import boat.library.LibraryIndex
import boat.media.MediaProxyService
import boat.queue.QueueService
import boat.releases.ReleaseNames.removeSpecialCharacters
import boat.transfer.TransferService
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.LocalDate

/**
 * Checks the subscriptions ([checkAll]; the job of `DownloadMonitor` runs it): the aired episodes of a subscribed
 * season which the library doesn't have and no transfer downloads are queued, the queue searches and adds them like
 * any other entry. One the queue finds no torrent for leaves the queue, the next check queues it again. A subscription
 * ends when its season is complete in the library.
 */
@Component
class SubscriptionProcessor(
    private val subscriptionService: SubscriptionService,
    private val mediaProxyService: MediaProxyService,
    private val libraryIndex: LibraryIndex,
    private val transferService: TransferService,
    private val queueService: QueueService,
    private val today: () -> LocalDate = LocalDate::now,
    private val now: () -> Instant = Instant::now,
) {
    sealed interface CheckResult {
        /** TMDB/TVDB couldn't tell the episodes of the season, it is checked again the next time. */
        data object Unknown : CheckResult

        /** The library doesn't know its files yet, everything would look missing. */
        data object LibraryNotReady : CheckResult

        /** The subscription was removed: the season is complete, or its missing episodes were given up. */
        data class Ended(val reason: String) : CheckResult

        /** [queued] episodes were queued (the whole season counts as its missing episodes). */
        data class Checked(val progress: SeasonProgress, val queued: Int) : CheckResult
    }

    /** True if the library knows its files, a check before that would queue every episode. */
    val isReady: Boolean get() = libraryIndex.isFilled

    /** Checks every subscription, oldest first. */
    fun checkAll() {
        if (!isReady) {
            logger.info("the library isn't read yet, the subscriptions are checked later")
            return
        }
        subscriptionService.getAll().forEach { subscription ->
            runCatching { check(subscription) }
                .onFailure { logger.warn("couldn't check the subscription {}", subscription.id, it) }
        }
    }

    /** The progress of the season of [subscription], null if TMDB/TVDB couldn't tell its episodes. */
    fun progressOf(subscription: Subscription): SeasonProgress? {
        val table = try {
            mediaProxyService.episodeTable(subscription.mediaId)
        } catch (e: Exception) {
            logger.warn("couldn't get the episodes of {}: {}", subscription.mediaId, e.message)
            null
        } ?: return null
        val files = libraryIndex.findExistingFilesOf(removeSpecialCharacters(subscription.title), subscription.mediaId, subscription.season)
        val transfers = transferService.getAll().filter { it.remoteMediaId == subscription.mediaId }
        return SeasonProgress.of(table, subscription.season, files, transfers, today())
    }

    /** Queues the missing episodes of [subscription], or ends it, and keeps what was found for the progress page. */
    fun check(subscription: Subscription): CheckResult {
        if (!isReady) return CheckResult.LibraryNotReady
        val progress = progressOf(subscription) ?: run {
            logger.warn("TMDB/TVDB couldn't tell the episodes of {}, it is checked again later", subscription.id)
            return CheckResult.Unknown
        }
        val day = today()
        if (progress.isComplete(day)) {
            subscriptionService.remove(subscription.id)
            logger.info("season {} of {} is complete in the library ({} episodes), the subscription {} ended",
                subscription.season, subscription.title, progress.listed.size, subscription.id)
            return CheckResult.Ended("season ${subscription.season} of ${subscription.title} is complete")
        }
        if (progress.isGivenUp(day)) {
            subscriptionService.remove(subscription.id)
            logger.warn("season {} of {} ended on {} and episodes {} are still missing, the subscription {} ended",
                subscription.season, subscription.title, progress.lastAired, progress.missing, subscription.id)
            return CheckResult.Ended("season ${subscription.season} of ${subscription.title} ended long ago, episodes ${progress.missing} were never found")
        }
        val queued = queueMissing(subscription, progress)
        subscriptionService.update(subscription.copy(
            lastCheckedAt = now(), episodes = progress.listed.size, aired = progress.aired.size, inLibrary = progress.inLibrary.size,
        ))
        return CheckResult.Checked(progress, queued)
    }

    /**
     * Queues the missing episodes which aren't queued yet, the number of them. Without any episode of the season in the
     * library or downloading, the season is queued instead: the queue takes a season pack then, or the episodes.
     */
    private fun queueMissing(subscription: Subscription, progress: SeasonProgress): Int {
        val queued = queueService.getQueue().filter { it.id == subscription.mediaId && it.season == subscription.season }
        // the queued season brings its episodes
        if (queued.any { it.episode == null }) return 0
        val missing = progress.missing.filter { episode -> queued.none { it.episode == episode } }
        if (missing.isEmpty()) return 0
        val season = subscription.toMediaItem()
        if (missing.size > 1 && progress.missing.size == progress.aired.size) {
            queueService.add(season)
            logger.info("subscription {}: nothing of the season yet, queued the season for its {} aired episodes", subscription.id, missing.size)
        } else {
            queueService.addAll(missing.map { season.copy(episode = it) })
            logger.info("subscription {}: queued the missing episodes {}", subscription.id, missing)
        }
        return missing.size
    }

    companion object {
        private val logger by LoggerDelegate()
    }
}
