package boat.search

import boat.search.engines.Knaben
import boat.search.engines.PirateBay
import boat.search.engines.YTS
import boat.core.HttpHelper
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class TorrentSearchEngineServiceNoEnginesTest {

    @Test
    fun shouldReturnNoTorrentsIfNoSearchEngineIsActive() {
        // Given all search engines are unreachable
        val httpHelper: HttpHelper = mockk(relaxed = true)
        val torrentSearchEngineService = TorrentSearchEngineService(httpHelper, mockk(relaxed = true), mockk(relaxed = true), listOf(PirateBay(httpHelper), YTS(httpHelper), Knaben(httpHelper)))
        torrentSearchEngineService.refreshTorrentSearchEngines()
        assertThat(torrentSearchEngineService.getActiveSearchEngines()).isEmpty()
        // When
        val torrents = torrentSearchEngineService.searchTorrents("Ivakisaka")
        // Then
        assertThat(torrents).isEmpty()
        assertThat(torrentSearchEngineService.search("Ivakisaka").couldSearch).isFalse
    }
}
