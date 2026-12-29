package boat.search

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** A release far too small for what its name says is rated down, it is mostly a fake. */
internal class TorrentRatingSizeTest {

    private fun hit(name: String, sizeInMB: Double) =
        SearchHit("E", name = name, sizeInMB = sizeInMB, seeder = 50, leecher = 5, magnetUri = "magnet:?xt=urn:btih:" + "a".repeat(40))

    @Test
    fun shouldTellWhatAReleaseNameSays() {
        assertThat(TorrentRating.releaseKindOf("Kolu.Pabi.S01E02.1080p.WEB.x264")).isEqualTo(TorrentRating.ReleaseKind.EPISODE to 1)
        assertThat(TorrentRating.releaseKindOf("Kolu.Pabi.S01E02-E03.720p")).isEqualTo(TorrentRating.ReleaseKind.EPISODE to 2)
        assertThat(TorrentRating.releaseKindOf("Kolu Pabi 2x05 HDTV")).isEqualTo(TorrentRating.ReleaseKind.EPISODE to 1)
        assertThat(TorrentRating.releaseKindOf("Kolu.Pabi.S01.1080p.WEB")).isEqualTo(TorrentRating.ReleaseKind.SEASON to 1)
        assertThat(TorrentRating.releaseKindOf("Kolu.Pabi.S01-S03.1080p")).isEqualTo(TorrentRating.ReleaseKind.SEASON to 1)
        assertThat(TorrentRating.releaseKindOf("Daca.2021.1080p.BluRay.x264")).isEqualTo(TorrentRating.ReleaseKind.MOVIE to 1)
        // "1920x1080" is no episode
        assertThat(TorrentRating.releaseKindOf("Daca.2021.1920x1080.x264")?.first).isEqualTo(TorrentRating.ReleaseKind.MOVIE)
        assertThat(TorrentRating.releaseKindOf("Daca 1080p")).isNull()
    }

    @Test
    fun shouldWantMoreForAHigherResolution() {
        assertThat(TorrentRating.minimumSizeInMB("Kolu.Pabi.S01E02.480p")).isEqualTo(30.0)
        assertThat(TorrentRating.minimumSizeInMB("Kolu.Pabi.S01E02.1080p")).isEqualTo(80.0)
        assertThat(TorrentRating.minimumSizeInMB("Kolu.Pabi.S01E02.2160p")).isEqualTo(300.0)
        assertThat(TorrentRating.minimumSizeInMB("Kolu.Pabi.S01E02-E03.1080p")).isEqualTo(160.0)
        assertThat(TorrentRating.minimumSizeInMB("Daca.2021.4K.HDR")).isEqualTo(1500.0)
    }

    @Test
    fun shouldTellAReleaseWhichIsFarTooSmall() {
        assertThat(TorrentRating.isTooSmall("Kolu.Pabi.S01E02.1080p.WEB.x264", 3.0)).isTrue()
        assertThat(TorrentRating.isTooSmall("Kolu.Pabi.S01E02.1080p.WEB.x265", 250.0)).isFalse()
        // a short episode in a small encode
        assertThat(TorrentRating.isTooSmall("Kolu.Pabi.S01E02.480p.x265", 60.0)).isFalse()
        assertThat(TorrentRating.isTooSmall("Daca.2021.1080p.BluRay.x264", 12.0)).isTrue()
        assertThat(TorrentRating.isTooSmall("Daca.2021.XviD", 700.0)).isFalse()
        // unknown size or a name which tells nothing
        assertThat(TorrentRating.isTooSmall("Kolu.Pabi.S01E02.1080p", 0.0)).isFalse()
        assertThat(TorrentRating.isTooSmall("Daca", 1.0)).isFalse()
    }

    @Test
    fun shouldRateAFarTooSmallReleaseDown() {
        val fake = TorrentRating.evaluateRating(hit("Kolu.Pabi.S01E02.1080p.WEB.x264", 3.0), "Kolu Pabi S01E02")
        val real = TorrentRating.evaluateRating(hit("Kolu.Pabi.S01E02.1080p.WEB.x264", 900.0), "Kolu Pabi S01E02")
        val notRatedDown = TorrentRating.evaluateRating(hit("Kolu.Pabi.S01E02.1080p.WEB.x264", 100.0), "Kolu Pabi S01E02")

        assertThat(fake.debugRating).contains("🪶")
        assertThat(notRatedDown.debugRating).doesNotContain("🪶")
        assertThat(fake.searchRating).isLessThan(notRatedDown.searchRating * TorrentRating.TOO_SMALL_RATING_FACTOR * 1.01)
        assertThat(real.searchRating).isGreaterThan(fake.searchRating)
    }

    private fun sizeRating(name: String, gigabytes: Double, files: List<String>? = null, seasonEpisodes: Int? = null) =
        TorrentRating.sizeRatingOf(hit(name, gigabytes * 1e9 / 1024 / 1024).copy(fileNames = files), seasonEpisodes)

    @Test
    fun shouldRateTheSizeByTheBitrateOfHighQuality() {
        // 2 hours: 7.65 GB of H.264, 5.13 GB of HEVC
        assertThat(sizeRating("Daca.2021.1080p.BluRay.x264", 8.0)).isEqualTo(0.75)
        assertThat(sizeRating("Daca.2021.1080p.BluRay.x265", 5.5)).isEqualTo(0.75)
        assertThat(sizeRating("Daca.2021.1080p.BluRay.x264", 5.5)).isBetween(0.4, 0.6)
        assertThat(sizeRating("Daca.2021.2160p.WEB.x265", 15.0)).isEqualTo(1.0)
        assertThat(sizeRating("Daca.2021.720p.WEB.x264", 5.0)).isEqualTo(0.5)
        assertThat(sizeRating("Daca.2021.1080p.BluRay.x264", 0.0)).isZero()
    }

    @Test
    fun shouldRateOversizedReleasesDown() {
        // a long movie is not too large
        assertThat(sizeRating("Daca.2021.1080p.BluRay.x264", 11.0)).isEqualTo(0.75)
        val remux = sizeRating("Daca.2021.1080p.BluRay.REMUX.AVC", 30.0)
        assertThat(remux).isBetween(0.2, 0.35)
        assertThat(sizeRating("Daca.2021.1080p.BluRay.REMUX.AVC", 40.0)).isLessThan(remux)
        assertThat(sizeRating("Daca.2021.2160p.REMUX.HEVC", 60.0)).isLessThan(sizeRating("Daca.2021.1080p.BluRay.x265", 6.0))
        assertThat(sizeRating("Kolu.Pabi.S01E02.1080p.x264", 12.0)).isLessThan(sizeRating("Kolu.Pabi.S01E02.1080p.x264", 3.0))
    }

    @Test
    fun shouldOnlyCallAPackTooLargeIfItsEpisodesAreKnown() {
        val name = "Kolu.Pabi.S01.1080p.WEB.x264"
        fun files(count: Int) = (1..count).map { "Kolu.Pabi.S01E%02d.mkv".format(it) }

        // 24 episodes of 3 GB
        assertThat(sizeRating(name, 72.0)).isEqualTo(0.75)
        assertThat(sizeRating(name, 72.0, seasonEpisodes = 24)).isEqualTo(0.75)
        assertThat(sizeRating(name, 72.0, files(24))).isEqualTo(0.75)
        assertThat(sizeRating(name, 72.0, seasonEpisodes = 8)).isLessThan(0.4)
        assertThat(sizeRating(name, 72.0, files(8), seasonEpisodes = 24)).isLessThan(0.4)
        // the episodes of one season say nothing of several
        assertThat(sizeRating("Kolu.Pabi.S01-S03.1080p.x264", 72.0, seasonEpisodes = 8)).isEqualTo(0.75)

        val hits = listOf(hit(name, 1.0).copy(fileNames = files(8)), hit(name, 1.0).copy(fileNames = files(6)), hit(name, 1.0))
        assertThat(TorrentRating.episodesOfSeasons(hits)).isEqualTo(mapOf(1 to 8))
    }

    @Test
    fun shouldPreferTheSeasonToItsEpisodesUnlessOneIsSearched() {
        fun rating(name: String, sizeInMB: Double, search: String) = TorrentRating.evaluateRating(hit(name, sizeInMB), search).searchRating

        assertThat(rating("Kolu.Pabi.S01.1080p.WEB.x264", 30_000.0, "Kolu Pabi S01")).isGreaterThan(rating("Kolu.Pabi.S01E02.1080p.WEB.x264", 3000.0, "Kolu Pabi S01"))
        assertThat(rating("Kolu.Pabi.S01E02.1080p.WEB.x264", 3000.0, "Kolu Pabi S01E02")).isGreaterThan(rating("Kolu.Pabi.S01E02.1080p.WEB.x264", 3000.0, "Kolu Pabi S01"))
    }
}
