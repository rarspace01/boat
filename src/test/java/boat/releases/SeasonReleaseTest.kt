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
    fun shouldAcceptOnlyAReleaseOfTheSeriesNotOfASisterSeries() {
        listOf(
            "Bogabo S07E03 1080p", "Bogabo.S07E03.x265", "bogabo 7x03", "Bogabo Season 7 (720p)", "Bogabo.2019.S07E03",
            "Bogabo.US.S07E03", "[Group] Bogabo - S07E03 [1080p]", "Bogabo.S07.COMPLETE",
        ).forEach { assertThat(SeasonRelease.isOfSeries(it, "Bogabo")).`as`(it).isTrue() }
        listOf(
            "Bogabo Fana S07E03 1080p", "Bogabo.Z.Kevu.S07E03", "Bogabo.Fana.S07", "Other Bogabo S07E03", "Bogabo 1080p", "Bogabo.2019",
        ).forEach { assertThat(SeasonRelease.isOfSeries(it, "Bogabo")).`as`(it).isFalse() }
        // the database writes the year of the series in its title, a release doesn't need it
        assertThat(SeasonRelease.isOfSeries("Bogabo.S07E03", "Bogabo 2005")).isTrue()
        assertThat(SeasonRelease.isOfSeries("Kevu.and.Fana.S01E02", "Kevu Fana")).isTrue()
        assertThat(SeasonRelease.isOfSeries("Kevus.S01E02", "Kevu's")).isTrue()
        assertThat(SeasonRelease.isOfSeries("Bogabo.Fana.S07E03", "Bogabo Fana")).isTrue()
        assertThat(SeasonRelease.isOfSeries("Bogabo.S07E03", "Bogabo Fana")).isFalse()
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

    @Test
    fun shouldTellTheOneSeasonOfARelease() {
        assertThat(SeasonRelease.seasonOf("Kolu.Pabi.S04.1080p")).isEqualTo(4)
        assertThat(SeasonRelease.seasonOf("Kolu Pabi Season 2 1080p")).isEqualTo(2)
        assertThat(SeasonRelease.seasonOf("Kolu.Pabi.S04E01.1080p")).isNull()
        assertThat(SeasonRelease.seasonOf("Kolu.Pabi.S01-S04.1080p")).isNull()
        assertThat(SeasonRelease.seasonOf("Kolu.Pabi.1080p")).isNull()
    }

    @Test
    fun shouldAcceptOnlyAReleaseWhichNamesTheTitle() {
        listOf(
            "Dobi Fana 2026 1080p WEB-DL", "Dobi.Fana.2026.1080p.BluRay.x264-GRP", "www.site.org - Dobi Fana 1980 1080p BluRay x264-OFT",
            "Dobi Fana Kevu Pabi [1979, WEB-DL 1080p]", "[Group] Dobi Fana (2026) [1080p]", "DobiFana 2026 720p", "Dobi Fana Directors Cut 2026",
        ).forEach { assertThat(SeasonRelease.namesTitle(it, "Dobi Fana")).`as`(it).isTrue() }
        listOf(
            // the words of the title only inside other words or apart
            "My Dobi Friends Secret Fanatic 2026 720p TUBI WEB H264", "The Kevu's Fana Live at Pabi - 2026", "Dobi Kevu Fana 2026", "Fana Dobi 2026",
        ).forEach { assertThat(SeasonRelease.namesTitle(it, if (it.startsWith("The")) "The Fana" else "Dobi Fana")).`as`(it).isFalse() }
        // written apart in the release, together in the title
        assertThat(SeasonRelease.namesTitle("Dobi.Fana.2026.1080p", "DobiFana")).isTrue()
        // the release leaves out the article of the title
        assertThat(SeasonRelease.namesTitle("Fana.2026.1080p", "The Fana")).isTrue()
        // only behind the year and the quality, that is another title
        assertThat(SeasonRelease.namesTitle("Kevu Pabi #3 (Studio) 2017 WEB-DL 2160p Dobi Scenes", "Dobi")).isFalse()
        assertThat(SeasonRelease.namesTitle("Kevu.Pabi.1080p.Dobi.Scenes", "Dobi")).isFalse()
        // tags in front, a year of the title itself or a year in front don't end the title
        assertThat(SeasonRelease.namesTitle("[Group] [1080p] Dobi Fana 2026", "Dobi Fana")).isTrue()
        assertThat(SeasonRelease.namesTitle("[Dobi Fana] 2026 1080p", "Dobi Fana")).isTrue()
        assertThat(SeasonRelease.namesTitle("Dobi.1999.II.2003.1080p", "Dobi 1999 II")).isTrue()
        assertThat(SeasonRelease.namesTitle("2026 Dobi Fana 1080p", "Dobi Fana")).isTrue()
        assertThat(SeasonRelease.namesTitle("Кеву Паби / Dobi Fana (2026) BDRip", "Dobi Fana")).isTrue()
        // a title of tags and years only says nothing
        assertThat(SeasonRelease.namesTitle("Anything 2026", "2026")).isTrue()
    }

    private val incompletePack = (1..5).map { "Dobi Fana S04 720p/Dobi.Fana.S04E%02d.720p.mkv".format(it) } + "Dobi Fana S04 720p/info.nfo"

    @Test
    fun shouldTellTheEpisodesInTheFilesOfASeasonPack() {
        assertThat(SeasonRelease.episodesInFiles(incompletePack, 4)).containsExactlyInAnyOrder(1, 2, 3, 4, 5)
        // a double episode, and a sample of another season isn't counted
        assertThat(SeasonRelease.episodesInFiles(listOf("Dobi.S04E01-E02.mkv", "Dobi.S03E09.sample.mkv", "Dobi.S04E03.srt"), 4))
            .containsExactlyInAnyOrder(1, 2)
        // unknown files, or files not named by their episode, can't tell
        assertThat(SeasonRelease.episodesInFiles(null, 4)).isNull()
        assertThat(SeasonRelease.episodesInFiles(listOf("Dobi Season 4/01.mkv", "Dobi Season 4/02.mkv"), 4)).isNull()
    }

    @Test
    fun shouldTellTheAiredEpisodesASeasonPackMisses() {
        assertThat(SeasonRelease.missingEpisodes(incompletePack, 4, (1..9).toList())).containsExactly(6, 7, 8, 9)
        assertThat(SeasonRelease.missingEpisodes(incompletePack, 4, (1..5).toList())).isEmpty()
        assertThat(SeasonRelease.missingEpisodes(null, 4, (1..9).toList())).isNull()
    }

    @Test
    fun shouldWriteEpisodesInRanges() {
        assertThat(SeasonRelease.episodeRangesText(listOf(9, 6, 7, 8, 11, 13, 14))).isEqualTo("E06-E09, E11, E13-E14")
        assertThat(SeasonRelease.episodeRangesText(listOf(3))).isEqualTo("E03")
    }

    @Test
    fun shouldTellAMovieCalledExactlyLikeTheTitle() {
        listOf("Dobi.Fana.2020.1080p.WEB-DL", "Dobi Fana (2020)", "[Group] Dobi Fana 2020", "DobiFana.2020", "Kevu Pabi / Dobi Fana (2020)", "Kevu.Pabi.2020")
            .forEach { assertThat(SeasonRelease.isCalled(it, listOf("Dobi Fana", "Kevu Pabi"))).`as`(it).isTrue() }
        listOf("Dobi.Fana.2.2020.1080p", "My Dobi Fana 2020", "Dobi Fana Part Two 2020", "Dobi 2020")
            .forEach { assertThat(SeasonRelease.isCalled(it, listOf("Dobi Fana"))).`as`(it).isFalse() }
        assertThat(SeasonRelease.isCalled("Anything 2026", listOf("2026"))).isFalse()
    }
}
