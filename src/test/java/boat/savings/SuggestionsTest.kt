package boat.savings

import boat.releases.QualityLevel
import boat.rename.VideoInfo
import boat.search.SearchHit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SuggestionsTest {
    private val options = SavingsOptions(level = QualityLevel.BALANCED)

    private fun hit(name: String, gigabytes: Double, vararg files: String) =
        SearchHit(name = name, sizeInMB = gigabytes * 1e9 / 1024 / 1024, magnetUri = "magnet:?xt=urn:btih:%040x".format(name.hashCode()), fileNames = files.toList())

    /** H.264 with 20 Mbit/s. */
    private fun video(gigabytes: Double, seconds: Double, vararg episodes: Int) = ExaminedVideo(
        LibraryVideo("a.mkv", (gigabytes * 1e9).toLong(), episodes.toList()), VideoInfo(width = 1920, height = 1080, codec = "h264", bitrate = 20_000_000, durationSeconds = seconds),
    )

    private val movie = video(18.0, 7200.0)

    private fun movies(vararg hits: SearchHit, options: SavingsOptions = this.options) =
        Suggestions.forVideo(hits.toList(), movie, "Arapef 2009", 2009, options)

    @Test
    fun `should suggest smaller releases which are good enough, the largest saving first`() {
        val found = movies(
            hit("Arapef 2009 1080p x264", 8.0), hit("Arapef 2009 1080p x265", 5.0),
            hit("Arapef 2009 1080p x265 larger", 20.0), hit("Arapef 2009 1080p x265 hardly smaller", 15.0),
            hit("Arapef 2009 1080p x264 poor", 3.0), hit("Arapef 2009 720p x265", 5.0), hit("Arapef 2009 x265", 5.0),
            hit("Arapef 2009 1080p AI Upscale x265", 5.0),
        )

        assertThat(found.map { it.name }).containsExactly("Arapef 2009 1080p x265", "Arapef 2009 1080p x264")
        assertThat(found[0].savedBytes / 1e9).isBetween(12.9, 13.1)
        assertThat(found[0].qualityPercent).isBetween(30, 45)
        assertThat(found[0].isPack).isFalse
    }

    @Test
    fun `should need more for a higher quality and less for a smaller resolution`() {
        val release = hit("Arapef 2009 1080p x265", 4.0)

        assertThat(movies(release, options = options.copy(level = QualityLevel.SMALL))).hasSize(1)
        assertThat(movies(release)).hasSize(1)
        assertThat(movies(release, options = options.copy(level = QualityLevel.HIGH))).isEmpty()
        assertThat(movies(hit("Arapef 2009 720p x265", 3.0), options = options.copy(minimumHeight = 720))).hasSize(1)
    }

    @Test
    fun `should suggest any quality by the codec, but none with a less efficient one`() {
        val any = options.copy(level = QualityLevel.ANY)
        val hits = arrayOf(hit("Arapef 2009 1080p x264", 1.0), hit("Arapef 2009 1080p x265", 1.2), hit("Arapef 2009 1080p AV1", 1.5))

        assertThat(movies(*hits, options = any).map { it.name }).containsExactly("Arapef 2009 1080p AV1", "Arapef 2009 1080p x265", "Arapef 2009 1080p x264")
        val hevc = movie.copy(info = movie.info.copy(codec = "hevc"))
        assertThat(Suggestions.forVideo(hits.toList(), hevc, "Arapef 2009", 2009, any).map { it.name })
            .containsExactly("Arapef 2009 1080p AV1", "Arapef 2009 1080p x265")
    }

    @Test
    fun `should put a release of another year last`() {
        val found = movies(hit("Arapef 1990 1080p x265", 4.5), hit("Arapef 2009 1080p x265", 6.0))

        assertThat(found.map { it.warning != null }).containsExactly(false, true)
    }

    @Test
    fun `should compare a pack only with the episodes the library has`() {
        // two of four episodes are there with 6 GB each
        val videos = listOf(video(6.0, 2700.0, 1), video(6.0, 2700.0, 2))
        val found = Suggestions.forSeason(
            listOf(hit("Dobi S01 1080p x265", 8.0), hit("Dobi S01 1080p x264", 20.0)), videos, 1, 4, "Dobi S01", null, options,
        )

        assertThat(found.map { it.name }).containsExactly("Dobi S01 1080p x265")
        assertThat(found.single().savedBytes / 1e9).isBetween(7.9, 8.1)
        assertThat(found.single().episodes).containsExactly(1, 2)
    }

    @Test
    fun `should list the cached packs first, then the better codec, then the smallest`() {
        val videos = listOf(video(6.0, 2700.0, 1), video(6.0, 2700.0, 2))
        val found = Suggestions.forSeason(
            listOf(
                hit("Dobi S01 1080p x265", 3.0), hit("Dobi S01 1080p AV1", 3.5), hit("Dobi S01 1080p x264 cached", 5.0).copy(cached = listOf("TorBox")),
                hit("Dobi S01 1080p x265 larger", 4.0),
            ), videos, 1, 2, "Dobi S01", null, options,
        )

        assertThat(found.map { it.name })
            .containsExactly("Dobi S01 1080p x264 cached", "Dobi S01 1080p AV1", "Dobi S01 1080p x265", "Dobi S01 1080p x265 larger")
    }

    @Test
    fun `should tell which episodes a pack lacks`() {
        val videos = listOf(video(6.0, 2700.0, 1), video(6.0, 2700.0, 2))
        val pack = hit("Dobi S01 1080p x265", 2.0, "Dobi.S01E01.mkv")

        val found = Suggestions.forSeason(listOf(pack), videos, 1, 2, "Dobi S01", null, options).single()

        assertThat(found.episodes).containsExactly(1)
        assertThat(found.savedBytes / 1e9).isBetween(3.9, 4.1)
        assertThat(found.warning).contains("2")
    }
}
