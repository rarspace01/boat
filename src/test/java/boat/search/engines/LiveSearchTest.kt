package boat.search.engines

import boat.core.HttpHelper
import boat.search.SearchHit
import boat.search.TorrentSearchEngine
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.opentest4j.TestAbortedException
import java.time.Duration

internal class LiveSearchTest {

    private val engine: TorrentSearchEngine = mockk { every { getBaseUrl() } returns "https://engine.test" }
    private val httpHelper: HttpHelper = mockk()
    private val noPauses = listOf(Duration.ZERO, Duration.ZERO)
    private val hit = SearchHit(name = "hit", magnetUri = "magnet:?xt=urn:btih:${"0".repeat(40)}")

    @Test
    fun shouldTryAgainWhileThereAreNoHits() {
        every { engine.searchTorrents("q") } returnsMany listOf(emptyList(), listOf(hit))

        assertThat(LiveSearch.searchOrSkipWhileDown(engine, "q", httpHelper, noPauses)).containsExactly(hit)
        verify(exactly = 0) { httpHelper.getPageResponse(any<String>()) }
    }

    @Test
    fun shouldSkipWhenTheSiteIsDown() {
        every { engine.searchTorrents("q") } returns emptyList()
        every { httpHelper.getPageResponse("https://engine.test/") } returns HttpHelper.PageResponse(503, "")

        assertThatThrownBy { LiveSearch.searchOrSkipWhileDown(engine, "q", httpHelper, noPauses) }
            .isInstanceOf(TestAbortedException::class.java).hasMessageContaining("HTTP 503")
        verify(exactly = 3) { engine.searchTorrents("q") }
    }

    @Test
    fun shouldReturnNothingWhenTheSiteAnswersButFindsNothing() {
        every { engine.searchTorrents("q") } returns emptyList()
        every { httpHelper.getPageResponse("https://engine.test/") } returns HttpHelper.PageResponse(200, "<html/>")

        assertThat(LiveSearch.searchOrSkipWhileDown(engine, "q", httpHelper, noPauses)).isEmpty()
    }
}
