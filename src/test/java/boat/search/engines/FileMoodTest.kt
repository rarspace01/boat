package boat.search.engines

import boat.core.HttpHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

class FileMoodTest {

    @Tag("live")
    @Test
    fun shouldFindTorrents() {
        // the site is down for a while now and then, that is skipped; a page boat can't read any more still fails
        assertThat(LiveSearch.searchOrSkipWhileDown(FileMood(HttpHelper()), "planet")).isNotEmpty()
    }
}
