package boat.rename

import boat.config.BoatSettings
import boat.info.TheMovieDataBaseService
import boat.info.TheTVDBService
import boat.utilities.HttpHelper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File

/**
 * Manual run against the real library: moves the files of the shows to the season and episode TVDB gives their absolute
 * number ([AbsoluteEpisodeRemapper], see [AbsoluteEpisodeReportIntegrationTest] for the dry run which lists all shows).
 * Only the shows whose folder name matches `ABSOLUTE_EPISODES_SHOWS` (a regex, required, so never the whole library at once)
 * are changed, and only with `ABSOLUTE_EPISODES_APPLY=true`, otherwise it is a test run. The log is written to the file
 * of `ABSOLUTE_EPISODES_LOG`. Run the duplicate cleaner first, two versions of an episode would collide. Needs the TMDB and
 * TVDB api keys.
 */
class AbsoluteEpisodeRenameIntegrationTest {

    private val idPattern = "\\{(tmdb|tvdb)-(\\d+)}$".toRegex()

    @Test
    @EnabledIfEnvironmentVariable(named = "ABSOLUTE_EPISODES_LOG", matches = ".+")
    fun moveAbsoluteEpisodes() {
        val shows = System.getenv("ABSOLUTE_EPISODES_SHOWS")?.takeIf { it.isNotBlank() }?.toRegex()
            ?: error("ABSOLUTE_EPISODES_SHOWS, a regex for the show folders, is required")
        val isTestRun = System.getenv("ABSOLUTE_EPISODES_APPLY") != "true"
        val log = StringBuilder()
        val httpHelper = HttpHelper()
        val tmdb = TheMovieDataBaseService(httpHelper)
        val remapper = AbsoluteEpisodeRemapper(OnlineEpisodeTable(TheTVDBService(httpHelper)))
        val seriesFolder = File(BoatSettings().libraryPath, "Series-Shows")
        seriesFolder.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
            .flatMap { letter -> letter.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name } }
            .filter { shows.containsMatchIn(it.name) }
            .forEach { folder ->
                val (provider, id) = idPattern.find(folder.name)?.destructured ?: return@forEach
                val tvdbId = if (provider == "tvdb") id else tmdb.tvdbIdOfSeries(id)
                if (tvdbId == null) {
                    log.append("SKIP ${folder.name}: no TVDB id\n")
                    return@forEach
                }
                val result = remapper.apply(remapper.plan(folder, tvdbId), isTestRun)
                log.append("== ${folder.name}: ${result.moves.size} ${if (isTestRun) "to move" else "moved"}, ${result.left.size} left\n")
                result.moves.forEach { log.append("MOVE   ${it.file.relativeTo(folder).path} -> ${it.target!!.relativeTo(folder).path}\n") }
                result.left.forEach { log.append("LEFT   ${it.file.relativeTo(folder).path}: ${it.note}\n") }
            }
        File(System.getenv("ABSOLUTE_EPISODES_LOG")).writeText(log.toString())
        println("${if (isTestRun) "test run" else "applied"}, see ${System.getenv("ABSOLUTE_EPISODES_LOG")}")
    }
}
