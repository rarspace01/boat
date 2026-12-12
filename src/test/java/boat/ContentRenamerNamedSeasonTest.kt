package boat

import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import boat.rename.ContentRenamer

/** Parts of a show numbered from season 1 on go to the season of the database which is named after the part. */
class ContentRenamerNamedSeasonTest {

    private val mediaProxyService: MediaProxyService = mockk(relaxed = true)
    private val contentRenamer = ContentRenamer(mediaProxyService)

    @Test
    fun `should move a part numbered as season 1 to the season named after it`(@TempDir tempDir: File) {
        val show = MediaItem("Bogabo III", year = 1971, type = MediaType.Series, id = "{tvdb-71863}")
        every { mediaProxyService.findByRemoteMediaId("{tvdb-71863}", any(), any()) } returns show
        every { mediaProxyService.seasonNames("{tvdb-71863}") } returns mapOf(1 to "ボガボ三世 PART1", 2 to "ボガボ三世 PART2", 3 to "ボガボ三世 PARTⅢ")
        val folder = File(tempDir, "Series-Shows/B/Bogabo III {tvdb-71863}/Season 1").apply { mkdirs() }
        val part2 = File(folder, "Bogabo III Part II.S01E15.720p.x265.mkv").apply { writeText("a") }
        File(folder, "Bogabo the Third.S01E15.720p.mkv").writeText("b")
        File(folder, "Bogabo III.S01E15.720p.mkv").writeText("c")

        val result = contentRenamer.processFilesFromDirectory(
            File(tempDir, "Series-Shows").path, isTestRun = true, basePath = tempDir.path, skipFilesWithRemoteId = false
        )

        val moved = result.moves.single { it.source == part2 }
        assertThat(moved.target.path).contains("/Season 2/").contains("S02E15")
        assertThat(result.moves.filter { it.target.path.contains("S02E") }).hasSize(1)
        // the names of the seasons are only asked for the title with words which are not in the name of the show
        verify(exactly = 1) { mediaProxyService.seasonNames(any()) }
    }
}
