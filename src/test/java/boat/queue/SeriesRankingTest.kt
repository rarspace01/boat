package boat.queue

import boat.media.MediaProxyService
import boat.search.SearchHit
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SeriesRankingTest {
    /** Ten episodes of 45 minutes: *small* needs about 15 GB of H.264, 10 GB of HEVC and 8 GB of AV1 at 1080p. */
    private val season = SeriesRanking.Season(1, (1..10).toList(), (1..10).associateWith { 45 })

    private fun hit(name: String, gigabytes: Double, cached: Boolean = false, files: IntRange? = null) = SearchHit(
        name = name, sizeInMB = gigabytes * 1e9 / 1024 / 1024, magnetUri = "magnet:?xt=urn:btih:%040x".format(name.hashCode()), seeder = 5,
        cached = if (cached) listOf("TorBox") else emptyList(), fileNames = files?.map { "Dobi.S01E%02d.mkv".format(it) },
    )

    private fun best(vararg hits: SearchHit, season: SeriesRanking.Season = this.season, year: Int? = null, minimumHeight: Int? = null) =
        SeriesRanking.bestFirst(hits.toList(), season, null, "Dobi S01", year, minimumHeight).map { it.name }

    @Test
    fun `should take the smallest pack which is good enough`() {
        assertThat(best(hit("Dobi S01 1080p x265 large", 30.0), hit("Dobi S01 1080p x265 poor", 5.0), hit("Dobi S01 1080p x265", 12.0)))
            .containsExactly("Dobi S01 1080p x265", "Dobi S01 1080p x265 large", "Dobi S01 1080p x265 poor")
    }

    @Test
    fun `should take a cached pack before a smaller one which isn't, but not one of poor quality`() {
        assertThat(best(hit("Dobi S01 1080p x265", 12.0), hit("Dobi S01 1080p x265 poor", 5.0, cached = true), hit("Dobi S01 1080p x265 cached", 20.0, cached = true)))
            .containsExactly("Dobi S01 1080p x265 cached", "Dobi S01 1080p x265", "Dobi S01 1080p x265 poor")
    }

    @Test
    fun `should take AV1 before HEVC before H264`() {
        assertThat(best(hit("Dobi S01 1080p x264", 16.0), hit("Dobi S01 1080p x265", 12.0), hit("Dobi S01 1080p AV1", 13.0)))
            .containsExactly("Dobi S01 1080p AV1", "Dobi S01 1080p x265", "Dobi S01 1080p x264")
    }

    @Test
    fun `should not take a much larger pack for its codec`() {
        assertThat(best(hit("Dobi S01 1080p AV1", 40.0), hit("Dobi S01 1080p x265", 12.0)).first()).isEqualTo("Dobi S01 1080p x265")
    }

    @Test
    fun `should put a pack which lacks episodes last and one known to be complete before an unknown one`() {
        assertThat(best(
            hit("Dobi S01 1080p x265 part", 6.0, cached = true, files = 1..5), hit("Dobi S01 1080p x265 unknown", 11.0, cached = true),
            hit("Dobi S01 1080p x265 complete", 12.0, cached = true, files = 1..10),
        )).containsExactly("Dobi S01 1080p x265 complete", "Dobi S01 1080p x265 unknown", "Dobi S01 1080p x265 part")
    }

    @Test
    fun `should take a lower resolution only without a good 1080p one`() {
        val sd = hit("Dobi S01 480p x265", 6.0, cached = true)
        val hd = hit("Dobi S01 720p x265", 9.0)

        assertThat(best(sd, hd, hit("Dobi S01 1080p x265", 12.0)).first()).isEqualTo("Dobi S01 1080p x265")
        assertThat(best(sd, hd, hit("Dobi S01 1080p x265", 5.0)).first()).isEqualTo("Dobi S01 720p x265")
        assertThat(best(hit("Dobi S01 1080p x265", 12.0, cached = true), hd, minimumHeight = 720).first()).isEqualTo("Dobi S01 720p x265")
    }

    @Test
    fun `should not take a larger 4K pack before a 1080p one`() {
        assertThat(best(hit("Dobi S01 2160p x265", 40.0), hit("Dobi S01 1080p x265", 12.0)).first()).isEqualTo("Dobi S01 1080p x265")
    }

    @Test
    fun `should put another year and an upscale last`() {
        assertThat(best(hit("Dobi 1990 S01 1080p x265", 11.0), hit("Dobi S01 1080p AI Upscale x265", 11.0), hit("Dobi S01 1080p x265", 14.0), year = 2015).first())
            .isEqualTo("Dobi S01 1080p x265")
    }

    @Test
    fun `should need less for short episodes`() {
        val sitcom = season.copy(minutes = (1..10).associateWith { 22 })

        assertThat(SeriesRanking.isGoodEnough(hit("Dobi S01 1080p x265", 6.0), sitcom, null)).isTrue
        assertThat(SeriesRanking.isGoodEnough(hit("Dobi S01 1080p x265", 6.0), season, null)).isFalse
        assertThat(SeriesRanking.isGoodEnough(hit("Dobi S01E02 1080p x265", 0.6), sitcom, 2)).isTrue
    }

    @Test
    fun `should assume the usual length if the databases can't be asked`() {
        val media: MediaProxyService = mockk()
        every { media.airedEpisodes(any(), any()) } throws IllegalStateException("down")
        every { media.episodeRuntimes(any(), any()) } throws IllegalStateException("down")

        val unknown = SeriesRanking(media).seasonOf("{tvdb-1}", 1)

        assertThat(unknown).isEqualTo(SeriesRanking.Season(1))
        assertThat(best(hit("Dobi S01 1080p x265 large", 30.0), hit("Dobi S01 1080p x265", 12.0), season = unknown).first()).isEqualTo("Dobi S01 1080p x265")
    }
}
