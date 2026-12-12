package boat.rename

import boat.config.BoatSettings
import boat.info.MediaItem
import boat.info.MediaType
import boat.info.TheMovieDataBaseService
import boat.info.TheTVDBService
import boat.utilities.HttpHelper
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.util.concurrent.Executors

/**
 * Manual run against the real library: compares TMDB and TVDB for every show of `Series-Shows`, one CSV row per show with
 * how many of the episodes on disk each database knows (`local_in_tmdb`, `local_in_tvdb`), their season and episode counts,
 * titles and IMDb ids. Runs only with the environment variable `SERIES_COMPARISON_CSV` set to the file to write.
 * Needs the TMDB and TVDB api keys, takes a while (a few requests per season).
 */
class SeriesDatabaseComparisonIntegrationTest {

    private val idPattern = "\\{(tmdb|tvdb)-(\\d+)}$".toRegex()
    private val episodePattern = "(?i)S(\\d{1,2})E(\\d{1,4})".toRegex()

    private class Side(val id: String?, val item: MediaItem?, val episodes: Map<Int, Set<Int>>, val imdbId: String?)

    @Test
    @EnabledIfEnvironmentVariable(named = "SERIES_COMPARISON_CSV", matches = ".+")
    fun compareTmdbAndTvdb() {
        val out = File(System.getenv("SERIES_COMPARISON_CSV"))
        val seriesFolder = File(BoatSettings().libraryPath, "Series-Shows")
        val httpHelper = HttpHelper()
        val tmdb = TheMovieDataBaseService(httpHelper)
        val tvdb = TheTVDBService(httpHelper)
        val shows = seriesFolder.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
            .flatMap { letter -> letter.listFiles().orEmpty().filter { it.isDirectory } }
            .mapNotNull { folder -> idPattern.find(folder.name)?.let { Triple(folder, it.groupValues[1], it.groupValues[2]) } }

        val pool = Executors.newFixedThreadPool(4)
        val rows = shows.map { (folder, provider, id) ->
            pool.submit<String> {
                try {
                    row(folder, provider, id, tmdb, tvdb)
                } catch (e: Exception) {
                    csv(folder.name, provider, id, "ERROR ${e.message}")
                }
            }
        }.map { it.get() }
        pool.shutdown()
        out.writeText((listOf(HEADER) + rows).joinToString("\n") + "\n")
        println("${rows.size} shows compared, see ${out.absolutePath}")
    }

    private fun row(folder: File, provider: String, id: String, tmdb: TheMovieDataBaseService, tvdb: TheTVDBService): String {
        val tmdbId = if (provider == "tmdb") id else tmdb.tmdbIdOfTvdbSeries(id)
        val tvdbId = if (provider == "tvdb") id else tmdb.tvdbIdOfSeries(id)
        val local = folder.walkTopDown().filter { it.isFile && it.extension.lowercase() in FileAttributes.videoExtensions }
            .mapNotNull { episodePattern.find(it.name)?.let { m -> m.groupValues[1].toInt() to m.groupValues[2].toInt() } }.toSet()
        val tmdbSide = tmdbId?.let { side(it, local, tmdbItem = tmdb.findById(it, MediaType.Series), episodes = { season -> tmdb.episodeNumbers(it, season) }, imdb = tmdb.imdbId(it)) }
        val tvdbSide = tvdbId?.let { side(it, local, tmdbItem = tvdb.findById(it), episodes = { season -> tvdb.episodeNumbers(it, season) }, imdb = null) }
        fun known(side: Side?) = side?.episodes?.let { episodes -> local.count { (season, episode) -> episode in episodes[season].orEmpty() } }
        return csv(
            folder.name, provider, id, "ok", tmdbId, tvdbId,
            tmdbSide?.item?.title, tvdbSide?.item?.title,
            tmdbSide?.item?.seasonCount, tvdbSide?.item?.seasonCount,
            tmdbSide?.episodes?.values?.sumOf { it.size }, tvdbSide?.episodes?.values?.sumOf { it.size },
            local.size, known(tmdbSide), known(tvdbSide),
            tmdbSide?.imdbId ?: "", tvdbSide?.item?.imdbId ?: "", tvdbSide?.item?.aliases?.size,
        )
    }

    private fun side(id: String, local: Set<Pair<Int, Int>>, tmdbItem: MediaItem?, episodes: (Int) -> Set<Int>, imdb: String?): Side {
        val seasons = maxOf(tmdbItem?.seasonCount ?: 0, local.maxOfOrNull { it.first } ?: 0)
        return Side(id, tmdbItem, (1..seasons).associateWith(episodes), imdb)
    }

    private fun csv(vararg values: Any?) = values.joinToString(",") { "\"${(it ?: "").toString().replace("\"", "\"\"")}\"" }

    private companion object {
        val HEADER = "folder,local_provider,local_id,status,tmdb_id,tvdb_id,tmdb_title,tvdb_title,tmdb_seasons,tvdb_seasons," +
                "tmdb_episodes,tvdb_episodes,local_episodes,local_in_tmdb,local_in_tvdb,tmdb_imdb,tvdb_imdb,tvdb_aliases"
    }
}
