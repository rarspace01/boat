package boat.info

import boat.utilities.HttpHelper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

internal class TheMovieDataBaseServiceRateLimitTest {

    private val httpHelper: HttpHelper = mockk()
    private val pauses = mutableListOf<Duration>()
    private val service = TheMovieDataBaseService(httpHelper).apply { pause = { pauses.add(it) } }

    private val noResults = HttpHelper.PageResponse(200, """{"results":[]}""")
    private val refused = HttpHelper.PageResponse(429, "", retryAfterSeconds = 3)

    @Test
    fun shouldSpreadTheRequestsToFortyPerSecond() {
        every { httpHelper.getPageResponse(any()) } returns noResults

        val start = System.nanoTime()
        repeat(21) { service.search("Daca") }

        // the first one goes right away, the other 20 follow 25 ms apart
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(450))
    }

    @Test
    fun shouldTryARefusedRequestOnceMore() {
        every { httpHelper.getPageResponse(any()) } returnsMany listOf(refused, noResults)

        assertThat(service.search("Daca")).isEmpty()
        assertThat(pauses).containsExactly(Duration.ofSeconds(3))
        verify(exactly = 2) { httpHelper.getPageResponse(any()) }
    }

    @Test
    fun shouldGiveNoAnswerIfRefusedTwice() {
        every { httpHelper.getPageResponse(any()) } returns refused

        // null is "no answer", which is not cached, unlike "found nothing"
        assertThat(service.search("Daca")).isNull()
        verify(exactly = 2) { httpHelper.getPageResponse(any()) }
    }
}
