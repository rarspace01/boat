package boat.multifileHoster

import boat.torrent.TorrentFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MovieExtrasTest {

    private fun file(name: String, size: Long = 10) = TorrentFile(name = name, url = "http://example.org/dl/x", filesize = size)

    private fun extrasOf(vararg files: TorrentFile) = MovieExtras.find(files.toList()).map { it.name }

    @Test
    fun shouldFindExtrasByFolderAndFileName() {
        assertThat(
            extrasOf(
                file("Ivakisaka.2010.mkv", 1000),
                file("Featurettes/Some Clip.mkv"),
                file("Featurettes/Part One/Another Clip.mkv"),
                file("Special Features/Third Clip.mkv"),
                file("ivakisaka-sample.mkv"),
                file("Trailer.mp4"),
            )
        ).containsExactly(
            "Featurettes/Some Clip.mkv", "Featurettes/Part One/Another Clip.mkv", "Special Features/Third Clip.mkv",
            "ivakisaka-sample.mkv", "Trailer.mp4",
        )
    }

    @Test
    fun shouldKeepPartsAndSubtitles() {
        assertThat(
            extrasOf(
                file("Ivakisaka.cd1.mkv", 1000), file("Ivakisaka.cd2.mkv", 900), file("Ivakisaka.en.srt"), file("Subs/English.srt"),
            )
        ).isEmpty()
    }

    @Test
    fun shouldNotTakeTheMovieOrItsFolderAsExtra() {
        assertThat(
            extrasOf(
                file("Ivakisaka + Extras/The Interview.mkv", 1000),
                file("Ivakisaka + Extras/The Interview.en.srt"),
                file("Ivakisaka + Extras/Extras/Clip.mkv", 100),
            )
        ).containsExactly("Ivakisaka + Extras/Extras/Clip.mkv")
    }

    @Test
    fun shouldKeepEverythingWithoutVideo() {
        assertThat(extrasOf(file("Extras/Clip.rar"))).isEmpty()
    }
}
