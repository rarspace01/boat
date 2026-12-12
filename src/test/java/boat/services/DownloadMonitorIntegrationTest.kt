package boat.services

import boat.torrent.TorrentSearchEngineService
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest
@Tag("live")
internal class DownloadMonitorIntegrationTest {
    @Autowired
    var downloadMonitor: DownloadMonitor? = null

    @Autowired
    var torrentSearchEngineService: TorrentSearchEngineService? = null
    @Test
    fun refreshTorrentSearchEngines() {
        // Given
        // When
        downloadMonitor!!.refreshTorrentSearchEngines()
        // Then
        Assertions.assertTrue(torrentSearchEngineService!!.getActiveSearchEngines().size > 0)
    }
}