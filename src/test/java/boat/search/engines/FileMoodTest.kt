package boat.search.engines

import boat.core.HttpHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

class FileMoodTest {

    @Tag("live")
    @Test
    fun shouldFindTorrents() {
        assertThat(FileMood(HttpHelper()).searchTorrents("planet")).isNotEmpty()
    }
}
