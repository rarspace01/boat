package boat

import boat.info.MediaProxyService
import boat.info.TheMovieDataBaseService
import boat.info.TheTVDBService
import boat.rename.LibraryPaths
import boat.rename.splitArchiveExtensionPattern
import boat.utilities.HttpHelper
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.io.File

class ContentRenamerIntegrationTest {
    // archives and disc images plus the non-media files the renamer skips, qBittorrent's downloads only in the library
    private val deletableExtensions = setOf("vob", "ifo", "bup") +
            (ContentRenamer.nonMediaExtensions - "!qb")

    @Disabled
    @Test
    fun manualFullRun() {
        renameAll("${LibraryPaths.defaultBasePath}/Series-Shows/")
    }

    @Disabled
    @Test
    fun manualFullRunMovies() {
        renameAll("${LibraryPaths.defaultBasePath}/Movies/")
    }

    @Disabled
    @Test
    fun manualFullRunDocumentaries() {
        renameAll("${LibraryPaths.defaultBasePath}/Documentaries/")
    }

    @Disabled
    @Test
    fun deleteAll() {
        processFile(File("${LibraryPaths.defaultBasePath}/Series-Shows/"))
    }

    @Disabled
    @Test
    fun deleteAllMovies() {
        processFile(File("${LibraryPaths.defaultBasePath}/Movies/"))
    }

    @Disabled
    @Test
    fun deleteAllDocumentaries() {
        processFile(File("${LibraryPaths.defaultBasePath}/Documentaries/"))
    }

    private fun renameAll(path: String) {
        val httpHelper = HttpHelper()
        val contentRenamer = ContentRenamer(
            MediaProxyService(TheMovieDataBaseService(httpHelper), TheTVDBService(httpHelper))
        )
        val logFile = File("extraction.log")
        if (logFile.exists()) logFile.delete()
        if (File(path).exists()) {
            contentRenamer.processFilesFromDirectory(path, logFile, basePath = LibraryPaths.defaultBasePath)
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
                val isStaleDownload = file.extension.lowercase() == "!qb" && ContentRenamer.remoteMediaIdPattern.containsMatchIn(file.absolutePath)
                val isPaddingFile = ContentRenamer.paddingFilePattern.containsMatchIn(file.name)
                if (file.extension.lowercase() in deletableExtensions || splitArchiveExtensionPattern.matches(file.extension) || isStaleDownload || isPaddingFile) {
                    println("DEL: ${file.absolutePath}")
                    file.delete()
                }
            }
        }
    }

}