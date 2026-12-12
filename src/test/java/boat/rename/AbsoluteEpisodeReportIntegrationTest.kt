package boat.rename

import boat.config.BoatSettings
import boat.info.TheMovieDataBaseService
import boat.info.TheTVDBService
import boat.utilities.HttpHelper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.util.concurrent.Executors

/**
 * Manual dry run against the real library: lists which files of the shows would get another season and episode because
 * their number is an absolute one ([AbsoluteEpisodeRemapper]). Nothing is changed. Runs only with the environment
 * variable `ABSOLUTE_EPISODES_REPORT` set to the file to write, `ABSOLUTE_EPISODES_SHOWS` (optional) is a regex for the
 * names of the show folders. Needs the TMDB and TVDB api keys.
 */
class AbsoluteEpisodeReportIntegrationTest {

    private val idPattern = "\\{(tmdb|tvdb)-(\\d+)}$".toRegex()

    @Test
    @EnabledIfEnvironmentVariable(named = "ABSOLUTE_EPISODES_REPORT", matches = ".+")
    fun reportAbsoluteEpisodes() {
        val out = File(System.getenv("ABSOLUTE_EPISODES_REPORT"))
        val filter = System.getenv("ABSOLUTE_EPISODES_SHOWS")?.takeIf { it.isNotBlank() }?.toRegex()
        val seriesFolder = File(BoatSettings().libraryPath, "Series-Shows")
        val httpHelper = HttpHelper()
        val tmdb = TheMovieDataBaseService(httpHelper)
        val remapper = AbsoluteEpisodeRemapper(OnlineEpisodeTable(TheTVDBService(httpHelper)))
        val shows = seriesFolder.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
            .flatMap { letter -> letter.listFiles().orEmpty().filter { it.isDirectory } }
            .filter { filter == null || filter.containsMatchIn(it.name) }
            .mapNotNull { folder -> idPattern.find(folder.name)?.let { Triple(folder, it.groupValues[1], it.groupValues[2]) } }

        val pool = Executors.newFixedThreadPool(4)
        val reports = shows.map { (folder, provider, id) ->
            pool.submit<String> {
                try {
                    val tvdbId = if (provider == "tvdb") id else tmdb.tvdbIdOfSeries(id)
                    if (tvdbId == null) return@submit ""
                    val plans = remapper.plan(folder, tvdbId)
                    if (plans.isEmpty()) return@submit ""
                    val moves = plans.count { it.target != null }
                    "== ${folder.name} (TVDB $tvdbId${if (provider == "tmdb") ", the folder has a TMDB id" else ""}): $moves to move, ${plans.size - moves} unsure\n" +
                            plans.sortedBy { it.file.path }.joinToString("") { plan ->
                                val from = plan.file.relativeTo(folder).path
                                if (plan.target != null) "MOVE   $from -> ${plan.target.relativeTo(folder).path}\n" else "UNSURE $from: ${plan.note}\n"
                            }
                } catch (e: Exception) {
                    "== ${folder.name}: ERROR ${e.message}\n"
                }
            }
        }.map { it.get() }
        pool.shutdown()
        out.writeText(reports.filter { it.isNotEmpty() }.joinToString("\n"))
        println("${shows.size} shows checked, ${reports.count { it.isNotEmpty() }} with files to look at, see ${out.absolutePath}")
    }
}
