package boat.media

import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class MediaProxyServiceParallelSearchTest {

    private val tmdbService: TheMovieDataBaseService = mockk()
    private val tvdbService: TheTVDBService = mockk()

    @Test
    fun shouldAskTmdbAndTvdbAtTheSameTime(@TempDir tempDir: Path) {
        val bothAsked = CountDownLatch(2)
        // each answers only once the other one was asked as well
        fun answer(): List<MediaItem> {
            bothAsked.countDown()
            check(bothAsked.await(5, TimeUnit.SECONDS)) { "the other one wasn't asked" }
            return emptyList()
        }
        every { tmdbService.search("Daca") } answers { answer() }
        every { tvdbService.search("Daca") } answers { answer() }
        val mediaProxyService = MediaProxyService(tmdbService, tvdbService, tempDir.resolve("cache").toString())

        assertThat(mediaProxyService.search("Daca")).isEmpty()
    }
}
