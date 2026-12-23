package boat

import boat.core.BoatSettings
import boat.media.LocalMediaCache
import boat.media.MediaProxyService
import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import boat.rename.splitArchiveExtensionPattern
import boat.core.HttpHelper
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.io.File
import boat.rename.ContentRenamer
import boat.rename.nonMediaExtensions
import boat.rename.paddingFilePattern
import boat.rename.remoteMediaIdPattern

class ContentRenamerIntegrationTest {
    // archives and disc images plus the non-media files the renamer skips, qBittorrent's downloads only in the library
    private val deletableExtensions = setOf("vob", "ifo", "bup") +
            (nonMediaExtensions - "!qb")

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

    @Disabled
    @Test
    fun deleteAll() {
        processFile(File("${BoatSettings().libraryPath}/Series-Shows/"))
    }

    @Disabled
    @Test
    fun deleteAllMovies() {
        processFile(File("${BoatSettings().libraryPath}/Movies/"))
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

    private fun processFile(file: File) {
        if (file.exists()) {
            if (file.isDirectory) {
                val listFiles = file.listFiles()
                if(listFiles.isEmpty()) {
                    println("RMDIR: ${file.absolutePath}")
                    file.delete()
                } else {
                    listFiles.forEach { processFile(it) }
                }
            } else {
                // unfinished downloads moved into a show of the library aren't downloading anymore
                val isStaleDownload = file.extension.lowercase() == "!qb" && remoteMediaIdPattern.containsMatchIn(file.absolutePath)
                val isPaddingFile = paddingFilePattern.containsMatchIn(file.name)
                if (file.extension.lowercase() in deletableExtensions || splitArchiveExtensionPattern.matches(file.extension) || isStaleDownload || isPaddingFile) {
                    println("DEL: ${file.absolutePath}")
                    file.delete()
                }
            }
        }
    }

}