package boat.multifileHoster

import boat.torrent.TorrentFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class NonMediaFilesTest {

    private fun file(name: String) = TorrentFile(name = name, url = "http://example.org/dl/x", filesize = 10)

    private fun skippedOf(vararg files: TorrentFile) = NonMediaFiles.find(files.toList()).map { it.name }

    @Test
    fun shouldSkipImagesAndInfoFilesButKeepVideosAndSubtitles() {
        assertThat(
            skippedOf(
                file("Show.S01E01.mkv"), file("Show.S01E02.MP4"), file("Show.S01E01.en.srt"),
                file("Show.nfo"), file("info.TXT"), file("poster.jpg"), file("cover.jpeg"), file("fanart.png"),
                file("Sub/anim.gif"), file("Show.S01.sfv"),
            )
        ).containsExactly("Show.nfo", "info.TXT", "poster.jpg", "cover.jpeg", "fanart.png", "Sub/anim.gif", "Show.S01.sfv")
    }

    @Test
    fun shouldSkipNothingWithoutAVideo() {
        assertThat(skippedOf(file("readme.txt"), file("cover.jpg"))).isEmpty()
    }
}
