package boat.reencode

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class LowQualityTest {

    private fun video(path: String, width: Int, height: Int) =
        AnalysedFile(path, 1_000, MediaStreams("h264", width, height, null, emptyList(), 2700.0))

    private fun sd(path: String) = video(path, 720, 576)
    private fun hd(path: String) = video(path, 1280, 720)
    private fun fullHd(path: String) = video(path, 1920, 1080)
    private fun unread(path: String) = AnalysedFile(path, 1_000, null, "timeout")

    private fun episode(season: Int, episode: Int, suffix: String = "") = "Series-Shows/D/Dobi {tvdb-1}/Season $season/Dobi.S%02dE%02d$suffix.mkv".format(season, episode)

    private fun keys(vararg files: AnalysedFile) = LowQuality.of(files.toList()).wanted.map { it.key }

    @Test
    fun `should take a season as one if all of its episodes are of low quality`() {
        val season = LowQuality.of(listOf(sd(episode(2, 1)), hd(episode(2, 2)), fullHd(episode(3, 1)), hd(episode(3, 2)))).wanted

        assertThat(season.map { it.key }).containsExactly("series-tvdb-1-S2", "series-tvdb-1-S3E2")
        assertThat(season.first()).isEqualTo(
            LowQuality.Wanted("{tvdb-1}", "Dobi", null, isSeries = true, season = 2, episode = null, heights = 576..720, videos = 2)
        )
    }

    @Test
    fun `should take a single episode of a season on its own`() {
        assertThat(keys(hd(episode(1, 1)))).containsExactly("series-tvdb-1-S1E1")
    }

    @Test
    fun `should only take what is below the limit asked for`() {
        val files = listOf(
            sd(episode(1, 1)), hd(episode(1, 2)), sd(episode(2, 1)), sd(episode(2, 2)), sd(episode(3, 1)), hd(episode(3, 1, ".720p")),
            hd("Movies/A/Arapef (2009) {tmdb-5}.mkv"), sd("Movies/B/Bogabo (2015) {tmdb-6}.mkv"), hd("Movies/K/Kevu.mkv"),
        )

        val result = LowQuality.of(files, below = 720)

        assertThat(result.wanted.map { it.key }).containsExactly("movie-tmdb-6", "series-tvdb-1-S1E1", "series-tvdb-1-S2")
        assertThat(result.unidentified).isEmpty()
    }

    @Test
    fun `should count the best version of an episode`() {
        assertThat(keys(hd(episode(1, 1)), fullHd(episode(1, 1, ".1080p")), hd(episode(1, 2)))).containsExactly("series-tvdb-1-S1E2")
    }

    @Test
    fun `should not count a dubbed version next to the original`() {
        assertThat(keys(hd(episode(1, 1)), fullHd(episode(1, 1, ".1080p.dub-de")), fullHd(episode(1, 2, ".1080p.dub-de")))).containsExactly("series-tvdb-1-S1E1")
    }

    @Test
    fun `should not take the season if an episode of it could not be read`() {
        assertThat(keys(hd(episode(1, 1)), hd(episode(1, 2)), unread(episode(1, 3)))).containsExactly("series-tvdb-1-S1E1", "series-tvdb-1-S1E2")
        assertThat(keys(hd(episode(1, 1)), unread(episode(1, 1, ".1080p")))).isEmpty()
    }

    @Test
    fun `should take both episodes of a double episode`() {
        assertThat(keys(hd("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01-E02.mkv"), fullHd(episode(1, 3))))
            .containsExactly("series-tvdb-1-S1E1", "series-tvdb-1-S1E2")
    }

    @Test
    fun `should take the picture and not the name, a cropped one is Full HD`() {
        assertThat(keys(video("Movies/A/Arapef (2009) {tmdb-5}.720p.mkv", 1920, 800))).isEmpty()
        assertThat(keys(hd("Movies/A/Arapef (2009) {tmdb-5}.1080p.mkv"))).containsExactly("movie-tmdb-5")
    }

    @Test
    fun `should tell the title and year of a movie, also in a folder of its own`() {
        val movies = LowQuality.of(listOf(hd("Movies/A/Arapef (2009) {tmdb-5}.720p.x264.mkv"), sd("Movies/B/Bogabo Fana (2015) {tmdb-6}/bogabo.mkv"))).wanted

        assertThat(movies.map { Triple(it.title, it.year, it.mediaId) })
            .containsExactly(Triple("Arapef", 2009, "{tmdb-5}"), Triple("Bogabo Fana", 2015, "{tmdb-6}"))
    }

    @Test
    fun `should leave out extras and samples`() {
        assertThat(
            keys(
                sd("Series-Shows/D/Dobi {tvdb-1}/Featurettes/Dobi.S01E01.mkv"), sd("Series-Shows/D/Dobi {tvdb-1}/Other/Dobi.S01E02.mkv"),
                fullHd("Movies/B/Bogabo (2015) {tmdb-6}/bogabo.mkv"), sd("Movies/B/Bogabo (2015) {tmdb-6}/bogabo-sample.mkv"),
            )
        ).isEmpty()
        // but not a show which is called like one
        assertThat(keys(hd("Series-Shows/E/Extras {tvdb-9}/Season 1/Extras.S01E01.mkv"))).containsExactly("series-tvdb-9-S1E1")
    }

    @Test
    fun `should list what can not be queued`() {
        val result = LowQuality.of(
            listOf(hd("Movies/A/Arapef.mkv"), hd("Series-Shows/D/Dobi {tvdb-1}/Season 0/Dobi.S00E01.mkv"), fullHd("Movies/B/Bogabo.mkv"), unread("Movies/K/Kevu.mkv"))
        )

        assertThat(result.wanted).isEmpty()
        assertThat(result.unidentified).containsExactly("Movies/A/Arapef.mkv", "Series-Shows/D/Dobi {tvdb-1}/Season 0/Dobi.S00E01.mkv")
        assertThat(result.unread).isEqualTo(1)
    }
}
