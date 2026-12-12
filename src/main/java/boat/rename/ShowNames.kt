package boat.rename

import boat.media.MediaType
import boat.media.TheMovieDataBaseService
import boat.media.TheTVDBService
import java.util.concurrent.ConcurrentHashMap

/** The names a series is officially known under in the database it was named after. */
fun interface ShowNames {
    /** The name and the other names (aliases, translations, original title) of the series [remoteMediaId] (`tvdb-123`), empty if unknown. */
    fun of(remoteMediaId: String): List<String>
}

/** The names of TVDB (name and aliases) and TMDB (name, original name and alternative titles), fetched once per series. A lookup which fails is not kept. */
class OnlineShowNames(
    private val theMovieDataBaseService: TheMovieDataBaseService,
    private val theTVDBService: TheTVDBService,
) : ShowNames {
    private val names = ConcurrentHashMap<String, List<String>>()

    override fun of(remoteMediaId: String): List<String> {
        val (provider, id) = idPattern.matchEntire(remoteMediaId.trim())?.destructured ?: return emptyList()
        val key = "${provider.lowercase()}-$id"
        names[key]?.let { return it }
        return try {
            val found = if (provider.lowercase() == "tvdb") {
                theTVDBService.findById(id)?.let { listOfNotNull(it.title, it.originalTitle) + it.aliases.orEmpty() }.orEmpty()
            } else {
                val series = theMovieDataBaseService.findById(id, MediaType.Series)
                if (series == null) emptyList()
                else listOfNotNull(series.title, series.originalTitle) + theMovieDataBaseService.seriesAlternativeTitles(id)
            }
            found.distinct().also { if (it.isNotEmpty()) names[key] = it }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private companion object {
        val idPattern = "\\{?(tmdb|tvdb)-(\\d+)}?".toRegex(RegexOption.IGNORE_CASE)
    }
}
