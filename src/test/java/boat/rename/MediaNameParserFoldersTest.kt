package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.File

/**
 * The show name of a file from its name and the folders above it, and the year of a file, for the cases where the
 * folders and the file name disagree.
 */
internal class MediaNameParserFoldersTest {

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            // no folder: the show behind an episode marker or in front of a double dash episode
            "S01E02 - Kolu Pabi - Pilot.mkv | Kolu Pabi",
            "Kolu--0102--Pilot.mkv | Kolu",
            "s01.mkv | ''",
            "IASIP.mkv | Ifo Agokuc Sanif In Pufigikiganu",
            // a number as show folder
            "Series/1983/1983.S01E01.mkv | 1983",
            "Series/1983/01.mkv | 1983",
            "Series/0-9/1983/01.mkv | 1983",
            "Series/1983 x/1983.S01E01.mkv | 1983 x",
            // letter and symbol folders end the walk
            "Series/A-C/Bopa/01.mkv | Bopa",
            "Series/!!!/Kolu.mkv | Kolu",
            // inner folders: season folders and acronyms add nothing, other words do
            "Series/Bopa/Bopa Season 2/01.mkv | Bopa",
            "Series/Bopa Season 2/Bopa/01.mkv | Bopa",
            "Series/Bopa/Temporada 2/01.mkv | Bopa",
            "Series/Kolu Pabi/KP/01.mkv | Kolu Pabi",
            "Series/Kolu Pabi/IASIP/01.mkv | Kolu Pabi",
            "Series/Kolu Pabi/Story Two/01.mkv | Kolu Pabi",
            "Series/Kolu Pabi/Wobe/01.mkv | Kolu Pabi Wobe",
            "Series/Kolu Pabi Wobe/Kolu Pabi/01.mkv | Kolu Pabi Wobe",
            "Series/Kolu/Kolu Pabi/01.mkv | Kolu Pabi",
            // the folder describes the file better
            "Series/Kolu Pabi (2010)/Kolu Pabi 101 Pilot.mkv | Kolu Pabi",
            "Series/Kolu Pabi Mobu Leno/Kolu Pabi 12 Pilot.mkv | Kolu Pabi",
            "Series/Kolu Pabi 1212/Kolu Pabi 12 Pilot.mkv | Kolu Pabi 12 Pilot",
            "Series/Kolu Pabi/01. Kolu Pabi Pilot.mkv | Kolu Pabi",
            "Series/Kolu Pabi/01. Other Thing.mkv | Kolu Pabi",
            "Series/Kolu Pabi/Kolu Pabi - 3 Rabe S01E01.mkv | Kolu Pabi - 3 Rabe",
            "Series/Kolu Pabi/Kolu Pabi -12.S01E01.mkv | Kolu Pabi -12",
            "Series/Kolu Pabi 2010/Kolu.mkv | Kolu",
            "Series/Kolu Pabi/Fafo Wedi.mkv | Kolu Pabi",
            "Series/Kolu Pabi/IASIP.mkv | Kolu Pabi",
            "Series/Kolu Pabi/KP.mkv | Kolu Pabi",
            "Series/Kolu Pabi/2019.mkv | Kolu Pabi",
            // a pack folder only names files which share no word with it
            "Kolu Pabi Complete/Fafo Wedi.mkv | Kolu Pabi",
            "Kolu Pabi Complete/Fafo Pabi.mkv | Fafo Pabi",
            // the file name of an extra, if the folder only adds words
            "Series/Kolu Pabi/Extras/Kolu Pabi Mobu.mkv | Kolu Pabi",
            "Series/Kolu Pabi Mobu Leno/Extras/Kolu Pabi.mkv | Kolu Pabi",
            "Series/Kolu Pabi Mobu Leno/Extras/Kolu.mkv | Kolu Pabi Mobu Leno",
            "Series/Kolu Pabi Mobu Leno/01 Kolu Pabi.mkv | Kolu Pabi",
            "Series/Kolu Pabi Mobu 2/01 Kolu Pabi.mkv | Kolu Pabi Mobu 2",
            // a trailing season number goes only if the file confirms it
            "Series/Kolu Pabi 3/Kolu Pabi S03E01.mkv | Kolu Pabi",
            "Series/Kolu Pabi 3/Kolu Pabi 301.mkv | Kolu Pabi",
            "Series/Kolu Pabi 3/Kolu Pabi S02E01.mkv | Kolu Pabi 3",
        ]
    )
    fun shouldExtractTheShowName(path: String, expected: String) {
        assertThat(MediaNameParser.extractName(File(path))).isEqualTo(expected)
    }

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(
        delimiter = '|',
        value = [
            "Kolu (2010)/Season 1/x.mkv | 2010",
            "Kolu 2010/Season 1/x.mkv | 2010",
            "Kolu/Season 1/x.mkv | ",
            "Kolu (2011)/x.mkv | 2011",
            "Kolu 2012/x.mkv | 2012",
            "2013 Kolu/x.mkv | 2013",
            "Kolu/2014.mkv | 2014",
            "Kolu/x 2015.mkv | 2015",
            "Kolu/x.mkv | ",
            "x.mkv | ",
            "Season 1/x.mkv | ",
            "2016/2017 x.mkv | 2017",
        ]
    )
    fun shouldExtractTheYear(path: String, expected: Int?) {
        assertThat(MediaNameParser.extractYear(path)).isEqualTo(expected)
    }
}
