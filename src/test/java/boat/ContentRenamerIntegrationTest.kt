package boat

import boat.core.BoatSettings
import boat.media.LocalMediaCache
import boat.media.MediaProxyService
import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import boat.core.HttpHelper
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.io.File
import boat.rename.ContentRenamer

class ContentRenamerIntegrationTest {
    @Disabled
    @Test
    fun manualFullRun() {
        renameAll("${BoatSettings().libraryPath}/Series-Shows/")
    }

    @Disabled
    @Test
    fun manualFullRunMovies() {
        renameAll("${BoatSettings().libraryPath}/Movies/")
    }

    private fun renameAll(path: String) {
        val httpHelper = HttpHelper()
        val contentRenamer = ContentRenamer(
            MediaProxyService(TheMovieDataBaseService(httpHelper), TheTVDBService(httpHelper), LocalMediaCache.open())
        )
        val logFile = File("extraction.log")
        if (logFile.exists()) logFile.delete()
        if (File(path).exists()) {
            contentRenamer.processFilesFromDirectory(path, logFile, basePath = BoatSettings().libraryPath)
        }
    }
}
