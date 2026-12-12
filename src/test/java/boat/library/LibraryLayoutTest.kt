package boat.library

import boat.releases.TorrentType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class LibraryLayoutTest {

    @Test
    fun shouldBuildTheLetterFolderOfAReleaseLikeTheIndexListsIt() {
        assertThat(LibraryLayout.letterFolderOf("remote:Library", "The.Osugol.2020.1080p.BluRay.x264-GRP", TorrentType.MOVIES))
            .isEqualTo("remote:Library/Movies/O/")
        assertThat(LibraryLayout.letterFolderOf("remote:Library", "2001.A.Sebaz.Ocumaze.1968", TorrentType.MOVIES))
            .isEqualTo("remote:Library/Movies/0-9/")
    }

    @Test
    fun shouldPutAnUnmatchedSeriesIntoAShowFolder() {
        val (letter, folder) = LibraryLayout.unmatchedDestination("remote:Library", "Some.Show.S01E02.720p.mkv", TorrentType.SERIES_SHOWS)

        assertThat(letter).isEqualTo("S")
        assertThat(folder).startsWith("remote:Library/Series-Shows/S/").endsWith("/")
    }
}
