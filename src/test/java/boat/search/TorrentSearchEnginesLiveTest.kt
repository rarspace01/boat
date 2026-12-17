package boat.search

import boat.core.HttpHelper
import boat.search.engines.EZTV
import boat.search.engines.FileMood
import boat.search.engines.Knaben
import boat.search.engines.LimeTorrents
import boat.search.engines.NekoBT
import boat.search.engines.NyaaSi
import boat.search.engines.PirateBay
import boat.search.engines.TorrentsCSV
import boat.search.engines.YTS
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * Whether the search engines answer, as the job which refreshes them asks. Built without Spring: the whole application
 * would start its jobs, which download and delete with the real database and hoster keys of the CI run.
 */
@Tag("live")
internal class TorrentSearchEnginesLiveTest {

    @Test
    fun someSearchEnginesAreAvailable() {
        val httpHelper = HttpHelper()
        val engines = listOf(
            EZTV(httpHelper), FileMood(httpHelper), Knaben(httpHelper), LimeTorrents(httpHelper), NekoBT(httpHelper),
            NyaaSi(httpHelper), PirateBay(httpHelper), TorrentsCSV(httpHelper), YTS(httpHelper),
        )
        val service = TorrentSearchEngineService(httpHelper, mockk(), TorrentInfoService(httpHelper), engines)

        service.refreshTorrentSearchEngines()

        assertThat(service.getActiveSearchEngines()).`as`("available of ${engines.map { it.toString() }}").isNotEmpty()
    }
}
