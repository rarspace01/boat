package boat.web.admin

import boat.search.FakeRelease
import boat.search.FakeReleases
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import java.time.Instant

internal class FakeReleaseControllerTest {

    private class InMemoryFakeReleases : FakeReleases {
        val fakes = linkedMapOf<String, FakeRelease>()
        override fun fakesOf(infoHashes: Collection<String>): Set<String> = fakes.keys.intersect(infoHashes.toSet())
        override fun markFake(infoHash: String, name: String, reason: String) {
            fakes[infoHash] = FakeRelease(infoHash, name, reason, Instant.parse("2026-12-19T10:00:00Z"))
        }
        override fun all(): List<FakeRelease> = fakes.values.toList()
        override fun unmark(infoHash: String): Boolean = fakes.remove(infoHash) != null
    }

    private val fakeReleases = InMemoryFakeReleases()
    private val controller = FakeReleaseController(fakeReleases)
    private val hash = "0123456789abcdef0123456789abcdef01234567"

    @Test
    fun `should list the blocked releases`() {
        fakeReleases.markFake(hash, "Kolu.Pabi.S01E02.<1080p>", "no video in the files, a fake: setup.exe")

        assertThat(controller.fakeReleasesPage(null))
            .contains("Blocked releases", "1 blocked", "2026-12-19 10:00 UTC", "Kolu.Pabi.S01E02.&lt;1080p&gt;", "setup.exe", hash, "./unblockFakeRelease")
    }

    @Test
    fun `should say when nothing is blocked`() {
        assertThat(controller.fakeReleasesPage("unblocked x")).contains("No release is blocked.", "unblocked x")
    }

    @Test
    fun `should block a release by its magnet uri with its name`() {
        val response = controller.blockFakeRelease(" magnet:?xt=urn:btih:${hash.uppercase()}&dn=Kolu.Pabi.S01E02%201080p ", null, null)

        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).startsWith("./fakeReleases?message=blocked")
        assertThat(fakeReleases.fakes[hash]?.name).isEqualTo("Kolu.Pabi.S01E02 1080p")
        assertThat(fakeReleases.fakes[hash]?.reason).contains("by hand")
    }

    @Test
    fun `should block a release by its info hash`() {
        controller.blockFakeRelease(hash.uppercase(), "Kolu Pabi", null)

        assertThat(fakeReleases.fakes[hash]?.name).isEqualTo("Kolu Pabi")
    }

    @Test
    fun `should refuse what is no magnet uri nor an info hash`() {
        val response = controller.blockFakeRelease("https://example.org/a.torrent", null, null)

        assertThat(response.headers.getFirst(HttpHeaders.LOCATION)).contains("not+a+magnet+uri")
        assertThat(fakeReleases.fakes).isEmpty()
    }

    @Test
    fun `should unblock a release`() {
        fakeReleases.markFake(hash, "Kolu.Pabi", "no video")

        assertThat(controller.unblockFakeRelease(hash, null).headers.getFirst(HttpHeaders.LOCATION)).contains("unblocked")
        assertThat(fakeReleases.fakes).isEmpty()
        assertThat(controller.unblockFakeRelease(hash, null).headers.getFirst(HttpHeaders.LOCATION)).contains("was+not+blocked")
    }
}
