package boat.media

import boat.core.BoatSettings
import boat.core.HttpHelper
import boat.hoster.LiveContract
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@Tag("live")
internal class TheMovieDataBaseServiceTest {
    private val settings = BoatSettings()
    private val tmdbs = TheMovieDataBaseService(HttpHelper(settings), settings)

    @BeforeEach
    fun needsAKey() = LiveContract.assumeRealKey(BoatSettings.TMDB_APIKEY, settings.tmdbApiKey)

    /** What TMDB says to the key, which boat's client doesn't show: an answer that isn't 2xx comes to it empty. */
    @Test
    fun theKeyIsAccepted() {
        val client = HttpClient.newHttpClient()
        val request = HttpRequest.newBuilder(URI("https://api.themoviedb.org/3/configuration?api_key=${settings.tmdbApiKey}")).build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        // TMDB has two kinds of key: the API key, which boat sends as api_key, and the read access token, a Bearer header
        val asBearer = HttpRequest.newBuilder(URI("https://api.themoviedb.org/3/configuration"))
            .header("Authorization", "Bearer ${settings.tmdbApiKey}").build()
        val bearerStatus = if (response.statusCode() == 200) null else client.send(asBearer, HttpResponse.BodyHandlers.ofString()).statusCode()
        assertThat(response.statusCode())
            .`as`("TMDB answered: ${response.body().take(300)}; the same key as Bearer token: HTTP $bearerStatus")
            .isEqualTo(200)
    }

    @Test
    fun search() {
        val mediaItems = tmdbs.search("Planet")
        assertThat(mediaItems).isNotNull
        assertThat(mediaItems!!.size).isGreaterThan(0)
    }

    @Test
    fun searchEmpty() {
        val mediaItems = tmdbs.search("blueasablue")
        assertThat(mediaItems).isNotNull
        assertThat(mediaItems).isEmpty()
    }
}
