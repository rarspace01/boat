package boat.web

import boat.media.MediaItem
import boat.media.MediaType
import boat.subscription.SeasonProgress
import boat.subscription.Subscription
import boat.subscription.SubscriptionProcessor
import boat.subscription.SubscriptionProcessor.CheckResult
import boat.subscription.SubscriptionService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

/** The page which asks before subscribing to a season, and the buttons which subscribe and stop. */
internal class SubscriptionControllerTest {

    private val today = LocalDate.of(2026, 12, 19)
    private val subscriptionService: SubscriptionService = mockk<SubscriptionService>(relaxed = true).also { every { it.get(any()) } returns null }
    private val subscriptionProcessor: SubscriptionProcessor = mockk(relaxed = true)
    private val controller = SubscriptionController(subscriptionService, subscriptionProcessor) { today }

    private val season2 = Subscription.of(MediaItem("Dobi", year = 2017, type = MediaType.Series, id = "{tvdb-1}", season = 2))!!

    private fun progress(listed: Int, aired: Int, inLibrary: List<Int>, laterSeason: Boolean = false) = SeasonProgress(
        listed = (1..listed).toList(), aired = (1..aired).toList(), inLibrary = inLibrary, downloading = emptyList(),
        laterSeasonListed = laterSeason, lastAired = today,
    )

    @Test
    fun shouldAskBeforeSubscribingAndTellWhatWouldBeQueued() {
        every { subscriptionProcessor.progressOf(match { it.id == season2.id }) } returns progress(listed = 10, aired = 6, inLibrary = listOf(1, 2, 3, 5))

        val page = controller.subscribe("Dobi", 2017, "{tvdb-1}", 2)

        assertThat(page).contains("Subscribe to S02 of Dobi (2017) [Series]?", "6/10 aired, 4 in the library", "<b>2</b> missing episode(s) would be queued now: E04, E06")
        assertThat(page).contains(
            "<form action=\"./subscribeConfirm\" method=\"post\"><input type=\"hidden\" name=\"t\" value=\"Dobi\"><input type=\"hidden\" name=\"y\" value=\"2017\">" +
                    "<input type=\"hidden\" name=\"mid\" value=\"{tvdb-1}\"><input type=\"hidden\" name=\"s\" value=\"2\"><input type=\"submit\" class=\"primary\" value=\"Subscribe\">",
        )
        // asking changes nothing
        verify(exactly = 0) { subscriptionService.add(any()) }
        verify(exactly = 0) { subscriptionProcessor.check(any()) }
    }

    @Test
    fun shouldOfferToSubscribeIfTmdbOrTvdbCanNotTellTheEpisodes() {
        every { subscriptionProcessor.progressOf(any()) } returns null

        assertThat(controller.subscribe("Dobi", null, "{tvdb-1}", 2)).contains("can't tell the episodes", "value=\"Subscribe\"")
    }

    @Test
    fun shouldNotOfferToSubscribeTwiceOrToACompleteSeason() {
        every { subscriptionService.get(season2.id) } returns season2
        assertThat(controller.subscribe("Dobi", 2017, "{tvdb-1}", 2)).contains("already subscribed").doesNotContain("value=\"Subscribe\"")

        every { subscriptionService.get(season2.id) } returns null
        every { subscriptionProcessor.progressOf(any()) } returns progress(listed = 3, aired = 3, inLibrary = listOf(1, 2, 3), laterSeason = true)
        assertThat(controller.subscribe("Dobi", 2017, "{tvdb-1}", 2)).contains("already has all 3 episodes").doesNotContain("value=\"Subscribe\"")
    }

    @Test
    fun shouldRejectWhatIsNoSeasonOfASeries() {
        for (page in listOf(
            controller.subscribe(null, null, "{tvdb-1}", 2),
            controller.subscribe("Dobi", null, "tvdb-1", 2),
            controller.subscribe("Dobi", null, "{tvdb-1}\"><b>", 2),
            controller.subscribe("Dobi", null, "{tvdb-1}", null),
            controller.subscribe("Dobi", null, "{tvdb-1}", 0),
        )) {
            assertThat(page).contains("Error: no season of a series to subscribe to")
        }
        assertThat(controller.subscribeConfirm("Dobi", null, "{tvdb-1}", 100).headers.location.toString()).contains("no+season")
        verify(exactly = 0) { subscriptionService.add(any()) }
    }

    @Test
    fun shouldSubscribeAndQueueTheMissingEpisodesRightAway() {
        every { subscriptionService.add(any()) } returns true
        every { subscriptionProcessor.check(any()) } returns CheckResult.Checked(progress(listed = 10, aired = 6, inLibrary = listOf(1, 2, 3, 5)), queued = 2)

        val response = controller.subscribeConfirm("Dobi", 2017, "{tvdb-1}", 2)

        assertThat(response.statusCode.value()).isEqualTo(303)
        assertThat(response.headers.location.toString()).isEqualTo("./progress?message=subscribed+to+S02+of+Dobi%2C+2+episode%28s%29+queued")
        verify { subscriptionService.add(match { it.copy(createdAt = season2.createdAt) == season2 }) }
        verify { subscriptionProcessor.check(match { it.id == "{tvdb-1} S02" && it.title == "Dobi" && it.year == 2017 }) }
    }

    @Test
    fun shouldKeepTheSubscriptionIfItsFirstCheckFails() {
        every { subscriptionService.add(any()) } returns true
        every { subscriptionProcessor.check(any()) } throws IllegalStateException("broken")

        val response = controller.subscribeConfirm("Dobi", 2017, "{tvdb-1}", 2)

        assertThat(response.headers.location.toString()).contains("checked+later")
        verify(exactly = 0) { subscriptionService.remove(any()) }
    }

    @Test
    fun shouldNotCheckASubscriptionAgainWhichExists() {
        every { subscriptionService.add(any()) } returns false

        assertThat(controller.subscribeConfirm("Dobi", 2017, "{tvdb-1}", 2).headers.location.toString()).contains("already+subscribed")
        verify(exactly = 0) { subscriptionProcessor.check(any()) }
    }

    @Test
    fun shouldStopASubscription() {
        every { subscriptionService.remove("{tvdb-1} S02") } returns true

        val response = controller.removeSubscription("{tvdb-1} S02")

        assertThat(response.headers.location.toString()).contains("stopped+the+subscription")
        verify { subscriptionService.remove("{tvdb-1} S02") }
    }
}
