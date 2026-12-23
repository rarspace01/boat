package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

internal class IdenticalSubtitlesTest {

    @TempDir
    lateinit var library: File

    private val episode = "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01"
    private val text = "1\n00:00:01,000 --> 00:00:02,000\nHello à\n\n2\n00:00:03,000 --> 00:00:04,000\nBye\n"

    private fun file(path: String, content: String = "x") = File(library, path).apply {
        parentFile.mkdirs()
        writeText(content)
    }

    private fun find(): List<IdenticalSubtitles.Copy> = IdenticalSubtitles.find(
        library, SubtitleDuplicates.find(library.walkTopDown().filter { it.isFile }.map { it.relativeTo(library).invariantSeparatorsPath }.toList()),
    )

    @Test
    fun shouldFindTheSameSubtitleOfAnotherRelease() {
        file("$episode.1080p.x265.mkv")
        file("$episode.1080p.x265.en.srt", text)
        val copy = file("$episode.1080p.x265.dup1.en.srt", "\uFEFF" + text.replace("\n", " \r\n") + "\r\n")
        // another timing, and another language
        file("$episode.720p.en.srt", text.replace("00:00:03,000", "00:00:03,500"))
        file("$episode.720p.de.srt", text)

        val copies = find()

        assertThat(copies).containsExactly(IdenticalSubtitles.Copy("$episode.1080p.x265.dup1.en.srt", "$episode.1080p.x265.en.srt"))
        assertThat(IdenticalSubtitles.delete(library, copies)).isEqualTo(copies)
        assertThat(copy).doesNotExist()
        assertThat(File(library, "$episode.1080p.x265.en.srt")).exists()
    }

    @Test
    fun shouldAlwaysKeepOneOfTheIdenticalOnes() {
        file("$episode.mkv")
        val kept = file("$episode.en.srt", text)
        val copies = listOf("$episode.eng.srt", "$episode.dup1.en.srt", "${episode.substringBeforeLast('/')}/Subs/Dobi.S01E01.en.srt").map { file(it, text) }
        val different = file("$episode.English.srt", text.replace("Bye", "Good bye"))

        assertThat(IdenticalSubtitles.delete(library, find())).hasSize(3)

        assertThat(copies).noneMatch { it.exists() }
        assertThat(listOf(kept, different)).allMatch { it.exists() }
    }

    @Test
    fun shouldCompareALeftoverWithEverySubtitleOfItsLanguage() {
        file("$episode.mkv")
        file("$episode.English.srt", text.replace("Bye", "Good bye"))
        file("$episode.en.srt", text)
        file("$episode.dup1.en.srt", text)
        // the order of the files is that of the file system, here the one which says something else comes first
        val files = listOf("$episode.mkv", "$episode.English.srt", "$episode.en.srt", "$episode.dup1.en.srt")

        val copies = IdenticalSubtitles.find(library, SubtitleDuplicates.find(files))

        assertThat(copies).containsExactly(IdenticalSubtitles.Copy("$episode.dup1.en.srt", "$episode.en.srt"))
    }

    @Test
    fun shouldKeepASubtitleWhichChangedSinceTheAnalysis() {
        file("$episode.mkv")
        val kept = file("$episode.en.srt", text)
        val copy = file("$episode.eng.srt", text)
        val copies = find()
        assertThat(copies).hasSize(1)

        copy.writeText(text + "3")
        assertThat(IdenticalSubtitles.delete(library, copies)).isEmpty()
        copy.writeText(text)
        kept.delete()
        assertThat(IdenticalSubtitles.delete(library, copies)).isEmpty()

        assertThat(copy).exists()
    }

    @Test
    fun shouldNotTakeLinksEmptyFilesAndOtherFormatsForCopies() {
        file("$episode.mkv")
        val subtitle = file("$episode.en.srt", text)
        Files.createSymbolicLink(File(library, "$episode.eng.srt").toPath(), subtitle.toPath())
        file("$episode.de.srt", "")
        file("$episode.ger.srt", "")
        file("$episode.fr.ass", text)
        file("$episode.fre.ass", text)

        assertThat(find()).isEmpty()
    }
}
