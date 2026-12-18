package boat.rename

import boat.media.MediaProxyService
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * A renamed movie is skipped without reading a season and episode from its name. The year in "Abo (1999)" could be
 * S19E99, which is decided by the names of all files of the folder: for each movie of a letter folder that read the
 * whole folder, on a mount it took minutes. Read like that, these 400 movies take seconds instead of milliseconds.
 */
internal class ContentRenamerMovieFolderSpeedTest {

    @TempDir
    lateinit var library: File

    @Test
    fun shouldNotReadTheWholeLetterFolderForEachRenamedMovie() {
        val letters = "abcdefghijklmnopqrst"
        (0 until 400).forEach { movie ->
            val title = "Abo ${letters[movie % 20]}${letters[movie / 20 % 20]}"
            File(library, "Movies/A/$title (${1950 + movie % 70}) {tmdb-$movie}.1080p.mkv").apply { parentFile.mkdirs(); createNewFile() }
        }
        val renamer = ContentRenamer(mockk<MediaProxyService>(relaxed = true))

        val start = System.nanoTime()
        val result = renamer.processFilesFromDirectory(File(library, "Movies").path, basePath = library.path)
        val millis = (System.nanoTime() - start) / 1_000_000

        assertThat(result.filesChecked).isEqualTo(400)
        assertThat(result.moves).isEmpty()
        // generous for a slow machine, reading the folder for each movie takes several seconds
        assertThat(millis).isLessThan(1500)
    }
}
