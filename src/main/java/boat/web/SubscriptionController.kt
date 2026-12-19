package boat.web

import boat.core.LoggerDelegate
import boat.media.MediaItem
import boat.media.MediaType
import boat.subscription.SeasonProgress
import boat.subscription.Subscription
import boat.subscription.SubscriptionProcessor
import boat.subscription.SubscriptionProcessor.CheckResult
import boat.subscription.SubscriptionService
import boat.web.WebPages.describe
import boat.web.WebPages.mediaId
import boat.web.WebPages.redirectToInfo
import boat.web.WebPages.switchToProgress
import boat.web.WebPages.switchToSearch
import boat.web.WebPages.urlEncode
import boat.web.WebPages.webPage
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.submitInput
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.LocalDate

/**
 * The subscriptions to seasons: the link on the page of a season leads to a page which asks first ([subscribe]), only
 * its button subscribes ([subscribeConfirm]). The info page lists them with a button to stop each.
 */
@RestController
class SubscriptionController(
    private val subscriptionService: SubscriptionService,
    private val subscriptionProcessor: SubscriptionProcessor,
    private val today: () -> LocalDate = LocalDate::now,
) {
    companion object {
        private val logger by LoggerDelegate()
        private const val MAX_TITLE_LENGTH = 200
        private val remoteMediaIdPattern = "\\{(tmdb|tvdb)-\\d+}".toRegex()

        /** The season of a series to subscribe to, null unless the parameters name one. */
        internal fun seasonOf(title: String?, year: Int?, mediaId: String?, season: Int?): MediaItem? {
            if (title.isNullOrBlank() || title.length > MAX_TITLE_LENGTH) return null
            if (mediaId == null || !mediaId.matches(remoteMediaIdPattern)) return null
            if (season == null || season !in 1..99) return null
            return MediaItem(title = title.trim(), year = year?.takeIf { it in 1800..3000 }, type = MediaType.Series, id = mediaId, season = season)
        }

        /** The link to subscribe to [season] of the series [title] [mediaId], on the page of the season. */
        internal fun FlowContent.subscribeLink(title: String, year: Int?, mediaId: String, season: Int) {
            val href = "./subscribe?t=" + urlEncode(title) + (year?.let { "&y=$it" } ?: "") + "&mid=" + urlEncode(mediaId) + "&s=$season"
            a(href = href) { +"🔔 Subscribe to S%02d".format(season) }
            +": download its new and missing episodes automatically"
            br()
        }

        /** "6/10 aired, 5 in the library", the episodes of a check. */
        internal fun progressText(episodes: Int, aired: Int, inLibrary: Int): String = "$aired/$episodes aired, $inLibrary in the library"
    }

    /** Asks before subscribing: what the season has and what would be queued now. */
    @GetMapping("/boat/subscribe")
    fun subscribe(
        @RequestParam(value = "t", required = false) title: String?,
        @RequestParam(value = "y", required = false) year: Int?,
        @RequestParam(value = "mid", required = false) mediaId: String?,
        @RequestParam(value = "s", required = false) season: Int?,
    ): String {
        val item = seasonOf(title, year, mediaId, season) ?: return webPage { +"Error: no season of a series to subscribe to" }
        val subscription = Subscription.of(item)!!
        val existing = subscriptionService.get(subscription.id)
        val progress = if (existing == null) subscriptionProcessor.progressOf(subscription) else null
        return webPage {
            h2 { +"Subscribe to S%02d of %s?".format(subscription.season, describe(item.copy(season = null))) }
            +"Series:"
            mediaId(item)
            br()
            when {
                existing != null -> {
                    +"This season is already subscribed to, the "; a(href = "./info") { +"info page" }; +" lists it."
                    br()
                }
                progress != null && progress.isComplete(today()) -> {
                    +"The library already has all ${progress.listed.size} episodes of the season, there is nothing to subscribe to."
                    br()
                }
                else -> {
                    progressLines(progress)
                    +"New episodes are searched every few hours until the season is complete in the library."
                    br()
                    form(action = "./subscribeConfirm", method = FormMethod.post) {
                        hiddenInput(name = "t") { value = item.title }
                        item.year?.let { hiddenInput(name = "y") { value = "$it" } }
                        hiddenInput(name = "mid") { value = subscription.mediaId }
                        hiddenInput(name = "s") { value = "${subscription.season}" }
                        submitInput { value = "Subscribe" }
                    }
                }
            }
            br()
            switchToSearch()
            switchToProgress()
        }
    }

    private fun FlowContent.progressLines(progress: SeasonProgress?) {
        if (progress == null) {
            +"TMDB/TVDB can't tell the episodes of the season right now, they are checked again after subscribing."
            br()
            return
        }
        +progressText(progress.listed.size, progress.aired.size, progress.inLibrary.size)
        if (progress.downloading.isNotEmpty()) +", ${progress.downloading.size} downloading"
        br()
        val missing = progress.missing
        if (missing.isEmpty()) +"Nothing is missing right now." else { b { +"${missing.size}" }; +" missing episode(s) would be queued now: ${missing.joinToString(", ") { "E%02d".format(it) }}" }
        br()
    }

    @PostMapping("/boat/subscribeConfirm")
    fun subscribeConfirm(
        @RequestParam(value = "t", required = false) title: String?,
        @RequestParam(value = "y", required = false) year: Int?,
        @RequestParam(value = "mid", required = false) mediaId: String?,
        @RequestParam(value = "s", required = false) season: Int?,
    ): ResponseEntity<Void> {
        val item = seasonOf(title, year, mediaId, season) ?: return redirectToInfo("no season of a series to subscribe to")
        val subscription = Subscription.of(item)!!
        val name = "S%02d of %s".format(subscription.season, subscription.title)
        if (!subscriptionService.add(subscription)) return redirectToInfo("$name is already subscribed to")
        logger.info("subscribed to {}", subscription.id)
        val result = runCatching { subscriptionProcessor.check(subscription) }
            .onFailure { logger.warn("couldn't check the new subscription {}", subscription.id, it) }
            .getOrNull()
        val message = when (result) {
            is CheckResult.Checked -> "subscribed to $name, ${result.queued} episode(s) queued"
            is CheckResult.Ended -> "${result.reason}, no subscription needed"
            else -> "subscribed to $name, its episodes are checked later"
        }
        return redirectToInfo(message)
    }

    @PostMapping("/boat/subscriptionRemove")
    fun removeSubscription(@RequestParam(value = "id") id: String): ResponseEntity<Void> {
        logger.info("remove subscription request received: {}", id)
        return redirectToInfo(if (subscriptionService.remove(id)) "stopped the subscription $id" else "there is no subscription $id")
    }
}
