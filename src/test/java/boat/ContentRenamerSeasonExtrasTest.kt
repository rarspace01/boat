package boat

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.rename.ContentRenamer
import boat.rename.LibraryFolders
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** Extras of a season named after their show go to the featurettes of the show, not next to its episodes. */
class ContentRenamerSeasonExtrasTest {

    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val contentRenamer = ContentRenamer(mediaProxyService)

    @Test
    fun `should move the extras of a season out of the season folder`(@TempDir tempDir: File) {
        every { mediaProxyService.findByRemoteMediaId("{tvdb-1}", any(), any()) } returns
                MediaItem("Bogabo", year = 2000, type = MediaType.Series, id = "{tvdb-1}")
        val show = File(tempDir, "Series-Shows/B/Bogabo {tvdb-1}")
        val season = File(show, "Season 2").apply { mkdirs() }
        File(season, "BOGABO S02 Extras - Getting the Dobi Together.avi").writeText("a")
        File(season, "Bogabo.S02E01.avi").writeText("b")

        fun run() = contentRenamer.processFilesFromDirectory(
            File(tempDir, "Series-Shows").path, isTestRun = false, basePath = tempDir.path, skipFilesWithRemoteId = false
        )
        run()

        val extra = File(show, "Featurettes/BOGABO S02 Extras - Getting the Dobi Together.avi")
        assertThat(extra).exists()
        assertThat(File(season, "Bogabo.S02E01.avi")).exists()
        assertThat(season.listFiles()).hasSize(1)
        // it stays there
        assertThat(run().moves).isEmpty()
        assertThat(extra).exists()
    }

    @Test
    fun `should only take a season followed by extras for extras`() {
        fun extraName(name: String) = LibraryFolders.extraNameInFeaturettes(File("~/Series-Shows/B/Bogabo {tvdb-1}/Season 2/$name"))

        listOf("Bogabo Season 2 Extras - Dobi.avi", "Bogabo - S02 Bonus Extras - Dobi.avi", "Bogabo.S02.Extras.avi")
            .forEach { assertThat(extraName(it)).isEqualTo(it) }
        listOf("Extras S02E05 - Dobi.avi", "Bogabo S02E05 Extras - Dobi.avi", "Bogabo S02E05 - Extras.avi", "Extras S02 - Dobi.avi")
            .forEach { assertThat(extraName(it)).isNull() }
    }
}
