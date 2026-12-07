package boat.torrent.searchEngines

import boat.utilities.HttpHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

class EZTVTest {

    @Tag("live")
    @Test
    fun shouldBeAvailable() {
        assertThat(EZTV(HttpHelper()).isAvailable()).isTrue()
    }
}
