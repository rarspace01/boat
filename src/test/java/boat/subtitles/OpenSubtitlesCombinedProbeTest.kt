package boat.subtitles

import boat.core.BoatSettings
import boat.core.HttpHelper
import boat.hoster.LiveContract
import boat.hoster.LiveContract.read
import org.assertj.core.api.Assertions.fail
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** Temporary: how OpenSubtitles answers a search with a hash and an id together. Fails on purpose to show the answers. */
@Tag("live")
internal class OpenSubtitlesCombinedProbeTest {
    private val settings = BoatSettings()
    private val httpHelper = HttpHelper(settings)

    @Test
    fun probe() {
        LiveContract.assumeRealKey(BoatSettings.OPENSUBTITLES_APIKEY, settings.openSubtitlesApiKey)
        val headers = mapOf("Api-Key" to settings.openSubtitlesApiKey!!, "User-Agent" to OpenSubtitles.USER_AGENT, "Accept" to "application/json")
        val report = StringBuilder()
        fun ask(label: String, url: String): tools.jackson.databind.JsonNode? {
            val response = httpHelper.getPageResponse(url, headers)
            report.append("\n== $label $url -> ${response.status}\n")
            if (response.status !in 200..299) { report.append(response.page.take(300)); return null }
            val answer = read(response.page, label)
            report.append("total_count=${answer.path("total_count")} total_pages=${answer.path("total_pages")} per_page=${answer.path("per_page")}\n")
            answer.path("data").take(80).forEach { item ->
                val a = item.path("attributes")
                val f = a.path("feature_details")
                report.append("  file=${a.path("files").path(0).path("file_id")} lang=${a.path("language")} hash=${a.path("moviehash_match")} " +
                        "type=${f.path("feature_type")} imdb=${f.path("imdb_id")} parent_imdb=${f.path("parent_imdb_id")} tmdb=${f.path("tmdb_id")} " +
                        "parent_tmdb=${f.path("parent_tmdb_id")} s=${f.path("season_number")} e=${f.path("episode_number")} dl=${a.path("download_count")}\n")
            }
            return answer
        }
        val hash = "8e245d9679d31e12"
        val base = "https://api.opensubtitles.com/api/v1/subtitles"
        val byHash = ask("hash only", "$base?languages=en&moviehash=$hash&moviehash_match=only")
        val hashInclude = ask("hash include", "$base?languages=en&moviehash=$hash")
        val f = (byHash ?: hashInclude)?.path("data")?.firstOrNull()?.path("attributes")?.path("feature_details")
        if (f != null) {
            val isEpisode = f.path("feature_type").asText().equals("Episode", ignoreCase = true)
            val idParams = if (isEpisode)
                "episode_number=${f.path("episode_number")}&languages=en&parent_imdb_id=${f.path("parent_imdb_id")}&season_number=${f.path("season_number")}"
            else "imdb_id=${f.path("imdb_id")}&languages=en"
            val tmdbParams = if (isEpisode) null else "languages=en&tmdb_id=${f.path("tmdb_id")}"
            ask("id only", "$base?$idParams")
            // combined, parameters sorted
            val combined = (idParams.split("&") + "moviehash=$hash").sorted().joinToString("&")
            ask("id + hash", "$base?$combined")
            if (tmdbParams != null) {
                ask("tmdb only", "$base?$tmdbParams")
                ask("tmdb + hash", "$base?" + (tmdbParams.split("&") + "moviehash=$hash").sorted().joinToString("&"))
            }
        }
        // an id which doesn't fit the hash: is the hash ignored, or does it narrow the answer?
        ask("other id + hash", "$base?" + listOf("languages=en", "moviehash=$hash", "tmdb_id=550").sorted().joinToString("&"))
        fail<Unit>("probe report:$report")
    }
}
