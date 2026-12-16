package boat.releases

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * [SeasonRelease.isOfSeries]: the title of a release, in front of its season or episode, is the series title. What a
 * release adds after the title (tags, years, brackets) doesn't count, other words do. A title which goes on after the
 * series title ([SeasonRelease.longerTitleOf]) is a tagline or a sister series, the queue asks the databases.
 */
internal class SeriesTitleTest {

    private fun isOf(name: String, title: String = "Bogabo") = SeasonRelease.isOfSeries(name, title)

    @ParameterizedTest
    @ValueSource(strings = [
        "Bogabo S07E03 1080p", "Bogabo.S07E03.x265", "Bogabo_S07E03", "Bogabo-S07E03", "BOGABO.S07E03", "bogabo s07e03",
        "Bogabo - S07E03 - The Episode Title", "  Bogabo S07E03",
    ])
    fun shouldAcceptTheTitleWhateverItsSeparatorsAndCase(name: String) {
        assertThat(isOf(name)).isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = ["Bogabo S07E03", "Bogabo S07.E03", "Bogabo S07 E03", "Bogabo s7e3", "Bogabo 7x03", "Bogabo S07", "Bogabo Season 7", "Bogabo Seasons 1-7", "Bogabo Staffel 7", "Bogabo S01-S07"])
    fun shouldFindTheEndOfTheTitleInEveryFormOfSeasonAndEpisode(name: String) {
        assertThat(isOf(name)).isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = [
        // a tag line between the title and the episode
        "Bogabo.DUBBED.S07E03", "Bogabo.SUBBED.S07E03", "Bogabo.1080p.S07E03", "Bogabo.2160p.HDR.S07E03", "Bogabo.720p.HDTV.S07E03",
        "Bogabo.WEB-DL.S07E03", "Bogabo.WEBRip.S07E03", "Bogabo.BluRay.x264.S07E03", "Bogabo.HEVC.10bit.S07E03", "Bogabo.REPACK.S07E03",
        "Bogabo.PROPER.S07E03", "Bogabo.iNTERNAL.S07E03", "Bogabo.Complete.S07", "Bogabo.MULTi.S07E03", "Bogabo.Dual.Audio.S07E03",
        "Bogabo.German.S07E03", "Bogabo.French.S07E03", "Bogabo.ENG.S07E03", "Bogabo.AMZN.WEB-DL.S07E03", "Bogabo.NF.S07E03",
        "Bogabo.Uncut.S07E03", "Bogabo.Extended.S07E03", "Bogabo.REMASTERED.S07E03", "Bogabo.1080i.S07E03",
        // a year or a country of the series
        "Bogabo.2019.S07E03", "Bogabo (2019) S07E03", "Bogabo.US.S07E03", "Bogabo (UK) S07E03", "Bogabo.AU.S07E03",
        // brackets, whatever is in them
        "Bogabo [1080p] S07E03", "Bogabo [Dual Audio] S07E03", "Bogabo (Dubbed) S07E03", "Bogabo {tvdb-1} S07E03", "Bogabo [Fana] S07E03",
        // in front of the title
        "[Group] Bogabo - S07E03 [1080p]", "[Some Group] Bogabo S07E03", "www.site.tld - Bogabo S07E03", "www.Site.org - Bogabo.S07E03.720p",
    ])
    fun shouldAcceptWhatAReleaseAddsToTheTitle(name: String) {
        assertThat(isOf(name)).isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = [
        // a sister series with a longer title, with the same seasons and episodes
        "Bogabo Fana S05E12 DUBBED HDTV x264-GRP[site]", "Bogabo.Fana.S03E18.DUBBED.PROPER.720p.HDTV.x264-GRP[site].mkv",
        "Bogabo Z Kevu S06E11 DUBBED HDTV x264-GRP[site]", "Bogabo.Fana.S07", "Bogabo.Fana.Complete.S07", "Bogabo.2.S07E03",
        "Bogabo.Fana.1080p.S07E03", "Bogabo.Fana.(2019).S07E03",
        // the title in another one
        "Other Bogabo S07E03", "The Bogabo S07E03", "[Group] Kevu Bogabo S07E03",
        // another series
        "Kevu S07E03", "Bogab S07E03", "Bogabos S07E03",
    ])
    fun shouldNotTakeALongerTitleOrAnotherSeriesForTheSeries(name: String) {
        assertThat(isOf(name)).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = ["Bogabo", "Bogabo 1080p", "Bogabo.2019", "Bogabo.Complete", "Bogabo E03", ""])
    fun shouldNotAcceptANameWithoutASeasonOrEpisode(name: String) {
        assertThat(isOf(name)).isFalse()
    }

    @Test
    fun shouldMatchATitleOfSeveralWords() {
        assertThat(isOf("Bogabo.Fana.S07E03", "Bogabo Fana")).isTrue()
        assertThat(isOf("bogabo fana s07e03", "Bogabo Fana")).isTrue()
        assertThat(isOf("Bogabo.Fana.Kevu.S07E03", "Bogabo Fana")).isFalse()
        // a release shorter than the title is another series too
        assertThat(isOf("Bogabo.S07E03", "Bogabo Fana")).isFalse()
        assertThat(isOf("Fana.Bogabo.S07E03", "Bogabo Fana")).isFalse()
    }

    @Test
    fun shouldIgnoreWhatTheDatabaseAndTheReleasesWriteDifferently() {
        // the year and the country the database adds to tell series apart
        assertThat(isOf("Bogabo.S07E03", "Bogabo 2005")).isTrue()
        assertThat(isOf("Bogabo.2005.S07E03", "Bogabo (2005)")).isTrue()
        assertThat(isOf("Bogabo.S07E03", "Bogabo (US)")).isTrue()
        // "&" and "and", an apostrophe, other punctuation
        assertThat(isOf("Kevu.and.Fana.S01E02", "Kevu & Fana")).isTrue()
        assertThat(isOf("Kevu.&.Fana.S01E02", "Kevu and Fana")).isTrue()
        assertThat(isOf("Kevus.S01E02", "Kevu's")).isTrue()
        assertThat(isOf("Kevu.Fana.S01E02", "Kevu: Fana")).isTrue()
        assertThat(isOf("Kevu.Fana.S01E02", "Kevu - Fana!")).isTrue()
    }

    @Test
    fun shouldMatchATitleWhichHasATagWord() {
        // the tag words are left out on both sides
        assertThat(isOf("Bogabo.HD.S07E03", "Bogabo HD")).isTrue()
        assertThat(isOf("Bogabo.S07E03", "Bogabo HD")).isTrue()
        assertThat(isOf("Bogabo.Real.S07E03", "Bogabo Real")).isTrue()
    }

    @Test
    fun shouldKeepTheNumbersOfATitle() {
        assertThat(isOf("Bogabo.2.S07E03", "Bogabo 2")).isTrue()
        assertThat(isOf("Bogabo.S07E03", "Bogabo 2")).isFalse()
        // "5.1" is a tag of the sound, its numbers are no tags of their own
        assertThat(isOf("Bogabo.5.S07E03", "Bogabo")).isFalse()
    }

    @Test
    fun shouldNotAcceptAnEmptyTitle() {
        assertThat(isOf("Bogabo.S07E03", "")).isFalse()
        assertThat(isOf("S07E03", "")).isFalse()
        // nothing but what doesn't count
        assertThat(isOf("2019.S07E03", "2019")).isFalse()
    }

    @ParameterizedTest
    @ValueSource(strings = [
        "Bogabo A Nice Tagline 2022 S01E01", "Bogabo.A.Nice.Tagline.2022.S01E01.1080p.WEB-DL", "Bogabo: A Nice Tagline (2022) S01E01",
        "Bogabo - A Nice Tagline - S01E01", "[Group] Bogabo A Nice Tagline S01E01 [1080p]", "Bogabo.A.Nice.Tagline.DUBBED.S01",
    ])
    fun shouldReadATaglineAfterTheTitle(name: String) {
        assertThat(SeasonRelease.isOfSeries(name, "Bogabo")).isFalse()
        assertThat(SeasonRelease.longerTitleOf(name, "Bogabo")).isEqualTo("bogabo a nice tagline")
    }

    @Test
    fun shouldReadTheLongerTitleOfASisterSeriesLikeATagline() {
        assertThat(SeasonRelease.longerTitleOf("Bogabo Fana S05E12 DUBBED HDTV x264-GRP[site]", "Bogabo")).isEqualTo("bogabo fana")
        assertThat(SeasonRelease.longerTitleOf("Bogabo.Z.Kevu.S06E11.DUBBED.HDTV", "Bogabo")).isEqualTo("bogabo z kevu")
        assertThat(SeasonRelease.longerTitleOf("Bogabo.Fana.Kevu.S01E01", "Bogabo Fana")).isEqualTo("bogabo fana kevu")
    }

    @Test
    fun shouldHaveNoLongerTitleUnlessTheReleaseStartsWithTheSeriesTitleAndGoesOn() {
        // the title itself, with or without what doesn't count
        assertThat(SeasonRelease.longerTitleOf("Bogabo.S01E01", "Bogabo")).isNull()
        assertThat(SeasonRelease.longerTitleOf("Bogabo.2022.1080p.DUBBED.S01E01", "Bogabo")).isNull()
        // the title somewhere else, or shorter
        assertThat(SeasonRelease.longerTitleOf("Kevu Bogabo S01E01", "Bogabo")).isNull()
        assertThat(SeasonRelease.longerTitleOf("Bogabo.S01E01", "Bogabo Fana")).isNull()
        assertThat(SeasonRelease.longerTitleOf("Bogabos Fana S01E01", "Bogabo")).isNull()
        // no season or episode, no title
        assertThat(SeasonRelease.longerTitleOf("Bogabo A Nice Tagline 2022", "Bogabo")).isNull()
        assertThat(SeasonRelease.longerTitleOf("Bogabo Fana S01E01", "")).isNull()
    }

    @Test
    fun shouldReadTheTitleWordsOfARelease() {
        assertThat(SeasonRelease.titleWordsOfRelease("www.site.tld - [Group] Bogabo.Fana.(2019).1080p.DUBBED.S01E02.Kevu.mkv")).containsExactly("bogabo", "fana")
        assertThat(SeasonRelease.titleWordsOfRelease("Bogabo 7x03")).containsExactly("bogabo")
        assertThat(SeasonRelease.titleWordsOfRelease("S01E02 Bogabo")).isEmpty()
        assertThat(SeasonRelease.titleWordsOfRelease("Bogabo 1080p")).isNull()
    }
}
