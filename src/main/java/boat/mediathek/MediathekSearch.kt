package boat.mediathek

import boat.core.Formatting
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.media.TheTVDBService.EpisodeTitle
import boat.releases.MediathekLinks
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/**
 * Searches the Mediatheken of the public broadcasters at MediathekViewWeb, which lists all of them. It is no
 * [boat.search.TorrentSearchEngine]: its programmes have no seeders and no release names, and the queue and the
 * subscriptions, which take what the engines find unattended, don't use it.
 */
@Service
class MediathekSearch(private val httpHelper: HttpHelper, private val mediaProxyService: MediaProxyService) {

    /** A programme and the episode of TVDB it is, null for a movie or if that isn't certain. */
    data class Hit(val entry: MediathekEntry, val episode: EpisodeTitle? = null)

    /** [couldSearch] is false if the Mediatheken couldn't be asked. [episodes] are all of the series, to pick one of them. */
    data class Result(val hits: List<Hit>, val episodes: List<EpisodeTitle> = emptyList(), val couldSearch: Boolean = true)

    /**
     * The programmes of the movie or series [title], also under its German titles, which the broadcasters use. Of a series
     * only those of the [season] and [episode] and the uncertain ones, not a movie which was made in another [year].
     */
    fun search(title: String, type: MediaType, remoteMediaId: String?, season: Int? = null, episode: Int? = null, year: Int? = null): Result {
        val isSeries = type == MediaType.Series
        val names = (listOf(title) + remoteMediaId?.let { mediaProxyService.germanTitles(it, type) }.orEmpty())
            .map { it.replace(YEAR_SUFFIX, "").trim() }.filter { MediathekTitles.key(it).isNotEmpty() }.distinctBy(MediathekTitles::key)
        if (names.isEmpty()) return Result(emptyList())
        val page = httpHelper.getPage(API_URL, query(names, isSeries), null, HttpHelper.SHORT_TIMEOUT)
        val programmes = parse(page, names, isSeries)?.filter { isSeries || year == null || it.madeIn.isEmpty() || it.madeIn.any { made -> abs(made - year) <= MAX_YEARS_APART } }
            ?: return Result(emptyList(), couldSearch = false)
        if (!isSeries || programmes.isEmpty()) return Result(programmes.sortedByDescending { it.sizeInMB }.map { Hit(it) })
        val episodes = remoteMediaId?.let { mediaProxyService.episodeTitles(it) }.orEmpty()
        val hits = MediathekEpisodes.assign(programmes, episodes).map { (entry, found) -> Hit(entry, found) }
            .filter { hit -> hit.episode == null || ((season == null || hit.episode.season == season) && (episode == null || hit.episode.episode == episode)) }
            .sortedWith(compareByDescending<Hit> { it.episode != null }.thenByDescending { it.episode?.season }.thenByDescending { it.episode?.episode })
        return Result(hits, episodes)
    }

    /** Several names in the same field: one of them has to match. */
    private fun query(names: List<String>, isSeries: Boolean): String {
        val queries = JsonArray()
        names.forEach { name ->
            val field = JsonArray().apply { add(if (isSeries) "topic" else "title") }
            queries.add(JsonObject().apply { add("fields", field); addProperty("query", name) })
        }
        return JsonObject().apply {
            add("queries", queries)
            addProperty("sortBy", "timestamp")
            addProperty("sortOrder", "desc")
            addProperty("future", false)
            addProperty("offset", 0)
            addProperty("size", MAX_RESULTS)
            addProperty("duration_min", if (isSeries) MIN_EPISODE_SECONDS else MIN_MOVIE_SECONDS)
        }.toString()
    }

    /** The programmes of a page which are the series or movie of one of the [names] and can be downloaded, null for no usable answer. */
    internal fun parse(page: String, names: List<String>, isSeries: Boolean): List<MediathekEntry>? {
        val results = try {
            JsonParser.parseString(page).asJsonObject["result"].asJsonObject["results"].asJsonArray
        } catch (e: Exception) {
            logger.warn("no usable answer of the Mediathek search: {}", e.javaClass.simpleName)
            return null
        }
        return results.mapNotNull { element -> runCatching { entryOf(element.asJsonObject, names, isSeries) }.getOrNull() }
            // the same programme is listed for several channels
            .groupBy {
                // the title of a movie is the same here, with or without the name of the series of movies
                if (isSeries) listOf(MediathekTitles.key(it.title), it.season, it.episode, it.firstShown, if (it.season == null) it.minutes else null)
                else listOf(it.madeIn, it.minutes)
            }
            .values.map { same -> same.maxWith(compareBy({ it.height ?: 0 }, { if (it.subtitleUrl != null) 1 else 0 }, { it.sizeInMB })) }
    }

    private fun entryOf(json: JsonObject, names: List<String>, isSeries: Boolean): MediathekEntry? {
        fun text(field: String) = json[field]?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        val channel = text("channel")
        val topic = text("topic")
        val rawTitle = text("title")
        // the other languages of ARTE
        if (channel.startsWith("ARTE.") && channel != "ARTE.DE") return null
        if (MediathekTitles.isOtherVersion(rawTitle)) return null
        val parsed = MediathekTitles.parse(rawTitle, topic)
        // the search also finds titles which only share words with the name
        val titles = if (isSeries) listOf(topic) else listOf(parsed.title, parsed.fullTitle)
        if (names.none { name -> titles.any { MediathekTitles.isSame(it, name) } }) return null
        val hd = text("url_video_hd").takeIf(MediathekLinks::isVideoFile)
        val url = hd ?: text("url_video").takeIf(MediathekLinks::isVideoFile) ?: return null
        val normalSize = (json["size"]?.takeIf { !it.isJsonNull }?.asDouble ?: 0.0) / 1024 / 1024
        return MediathekEntry(
            channel = channel, title = parsed.title, url = url, season = parsed.season, episode = parsed.episode, firstShown = parsed.firstShown,
            date = json["timestamp"]?.takeIf { !it.isJsonNull }?.asLong?.takeIf { it > 0 }?.let { Instant.ofEpochSecond(it).atZone(GERMANY).toLocalDate() },
            minutes = (json["duration"]?.takeIf { !it.isJsonNull }?.asInt ?: 0) / 60,
            // only the size of the normal file is listed
            sizeInMB = if (hd != null && hd != text("url_video")) normalSize * HD_SIZE_FACTOR else normalSize,
            madeIn = parsed.madeIn,
            description = text("description"),
            subtitleUrl = text("url_subtitle").takeIf(MediathekLinks::isSubtitle),
        )
    }

    companion object {
        const val API_URL = "https://mediathekviewweb.de/api/query"
        private const val MAX_RESULTS = 500
        private const val MIN_EPISODE_SECONDS = 5 * 60

        /** The year of a movie is the one it was made in or the one it came out in. */
        private const val MAX_YEARS_APART = 2
        private const val MIN_MOVIE_SECONDS = 60 * 60

        /** An HD file has up to twice the size of the normal one. */
        private const val HD_SIZE_FACTOR = 2.0
        private val GERMANY = ZoneId.of("Europe/Berlin")
        private val YEAR_SUFFIX = Regex("\\s*\\((?:19|20)\\d{2}\\)$")
        private val logger by LoggerDelegate()

        /** The name of the download like the one of a release, the library gets its episode from it: "Some.Show.S01E110.German.1080p.WEB". */
        fun releaseName(title: String, year: Int?, season: Int?, episode: Int?, height: Int?): String = listOfNotNull(
            title.replace(YEAR_SUFFIX, ""),
            year?.takeIf { episode == null }?.toString(),
            if (season != null && episode != null) "S%02dE%02d".format(season, episode) else null,
            "German", height?.let { "${it}p" }, "WEB",
        ).joinToString(" ").replace(Regex("[^\\p{L}\\p{N}]+"), ".").trim('.')

        fun sizeText(sizeInMB: Double): String = Formatting.humanReadableByteCountBinary((sizeInMB * 1024 * 1024).toLong())
    }
}
