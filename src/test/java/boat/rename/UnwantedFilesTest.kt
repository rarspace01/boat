package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class UnwantedFilesTest {

    private fun kinds(vararg files: String) = UnwantedFiles.find(files.toList()).map { it.path to it.kind }

    @Test
    fun shouldFindTheRestOfADisc() {
        assertThat(kinds("Movies/M/00000.clpi", "Movies/M/00000.MPLS", "Movies/M/index.bdmv", "Movies/M/VTS_01_0.IFO", "Movies/M/VTS_01_1.VOB").map { it.second })
            .containsExactly("clpi", "mpls", "bdmv", "ifo", "vob")
    }

    @Test
    fun shouldFindTheCopyProtectionOfADisc() {
        assertThat(
            kinds(
                "Movies/C/Content000.cer", "Movies/C/ContentHash000.tbl", "Movies/C/ContentRevocation.lst", "Movies/C/CPSUnit00001.cci",
                "Movies/M/MKB_RO.inf", "Movies/M/app.discroot.crt", "Movies/M/online.crl", "Movies/M/online.sig"
            ).map { it.second }
        ).containsExactlyInAnyOrder("cer", "tbl", "lst", "cci", "inf", "crt", "crl", "sig")
    }

    @Test
    fun shouldFindImagesTextsAndThePartsOfArchives() {
        assertThat(kinds("Movies/M/a.jpg", "Movies/M/b.nfo", "Movies/M/c.r00", "Movies/M/d.z01", "Movies/M/_____padding_file_0_if you see this").map { it.second })
            .containsExactlyInAnyOrder("jpg", "nfo", "rar", "zip", "padding file")
    }

    @Test
    fun shouldKeepVideosSubtitlesAndUnknownFiles() {
        assertThat(kinds("Movies/M/00000.m2ts", "Movies/M/Mock.mkv", "Movies/M/Mock.en.srt", "Movies/M/Mock.idx", "Movies/M/Mock.xyz", "Movies/M/Mock", "Movies/M/Mock.mkv.boat-part")).isEmpty()
    }

    @Test
    fun shouldKeepWhatIsStillBeingWritten() {
        assertThat(kinds("Movies/M/Mock.en.srt.part", "Movies/M/Mock.mkv.!qB", "Movies/M/Mock.mkv.part", "Movies/M/Mock (2001) {tmdb-1}/Mock.mkv.!qB"))
            .containsExactly("Movies/M/Mock (2001) {tmdb-1}/Mock.mkv.!qB" to "!qb", "Movies/M/Mock.mkv.part" to "part")
    }
}
