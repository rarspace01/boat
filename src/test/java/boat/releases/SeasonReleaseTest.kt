package boat.releases

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SeasonReleaseTest {

    @Test
    fun shouldAcceptOnlyTheEpisode() {
        listOf("Bogabo S07E03 1080p", "Bogabo.S07.E03.x265", "Bogabo s7e3", "Bogabo 7x03").forEach { assertThat(SeasonRelease.isEpisode(it, 7, 3)).`as`(it).isTrue() }
        listOf("Bogabo S07 1080p", "Bogabo S07E13", "Bogabo S07E30", "Bogabo S06E03", "Bogabo S17E03").forEach { assertThat(SeasonRelease.isEpisode(it, 7, 3)).`as`(it).isFalse() }
    }

    @Test
    fun shouldAcceptOnlyTheWholeSeason() {
        listOf("Bogabo S07 1080p", "Bogabo.S07.COMPLETE.x265", "Bogabo Season 7 (720p)", "Bogabo (Season 07) - 1080p")
            .forEach { assertThat(SeasonRelease.isSeason(it, 7)).`as`(it).isTrue() }
        listOf(
            "Bogabo 1080p", "Bogabo S06 1080p", "Bogabo S07E01", "Bogabo S07.E01", "Bogabo S07 - 13", "Bogabo Season 7 Episode 3",
            "Bogabo S01-S07", "Bogabo Seasons 1 to 7", "Bogabo Season 1-7", "Bogabo S06 S07",
        ).forEach { assertThat(SeasonRelease.isSeason(it, 7)).`as`(it).isFalse() }
    }

    @Test
    fun shouldReadSingleAndDoubleEpisodesFromAFileName() {
        assertThat(SeasonRelease.episodesOf("Bogabo.S01E02.mkv")).containsExactly(1 to 2)
        assertThat(SeasonRelease.episodesOf("Bogabo.S01E02-E03.1080p.mkv")).containsExactly(1 to 2, 1 to 3)
        assertThat(SeasonRelease.episodesOf("Bogabo.s02e05e06.mkv")).containsExactly(2 to 5, 2 to 6)
        assertThat(SeasonRelease.episodesOf("Bogabo.S01E01-E99.mkv")).containsExactly(1 to 1)
        assertThat(SeasonRelease.episodesOf("Bogabo.S00E01.mkv")).isEmpty()
        assertThat(SeasonRelease.episodesOf("Bogabo.2009.mkv")).isEmpty()
    }

    @Test
    fun shouldFindAnEpisodeInADoubleEpisode() {
        assertThat(SeasonRelease.holdsEpisode("Bogabo.S07E02-E03.mkv", 7, 3)).isTrue()
        assertThat(SeasonRelease.holdsEpisode("Bogabo.S07E03.mkv", 7, 3)).isTrue()
        assertThat(SeasonRelease.holdsEpisode("Bogabo.S07E02-E03.mkv", 7, 4)).isFalse()
        assertThat(SeasonRelease.holdsEpisode("Bogabo.S07E13.mkv", 7, 3)).isFalse()
    }
}
