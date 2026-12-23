package boat.hoster

import boat.core.BoatSettings
import boat.core.Formatting
import boat.core.HttpHelper
import boat.expectedErrors
import boat.hoster.LiveContract.Type.ARRAY
import boat.hoster.LiveContract.Type.BOOLEAN
import boat.hoster.LiveContract.Type.NUMBER
import boat.hoster.LiveContract.Type.STRING
import boat.hoster.LiveContract.assertFields
import boat.hoster.LiveContract.read
import boat.search.SearchHit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime

/**
 * The real answers of TorBox to what [Torbox] asks, with `TORBOX_APIKEY` (skipped without one). The offline
 * `TorboxContractTest` checks the client against the spec, this one against what TorBox really answers. Only reading
 * calls: nothing is added or deleted (a download link is asked for, which changes nothing). The fields of torrents and
 * files are only checked if the account has some.
 */
@Tag("live")
internal class TorboxLiveContractTest {

    private val settings = BoatSettings()
    private val httpHelper = HttpHelper(settings)

    @BeforeEach
    fun needsAKey() = LiveContract.assumeRealKey(BoatSettings.TORBOX_APIKEY, settings.torboxApiKey)

    /** The `data` of a successful answer, as boat asks: the key in the header. */
    private fun get(endpointAndQuery: String): JsonNode {
        val response = httpHelper.getPageResponse("https://api.torbox.app/v1/api/$endpointAndQuery", mapOf("Authorization" to "Bearer ${settings.torboxApiKey}"))
        assertThat(response.status).`as`("HTTP status of ${endpointAndQuery.substringBefore('?')}").isBetween(200, 299)
        val answer = read(response.page, endpointAndQuery.substringBefore('?'))
        assertThat(answer.path("success").asBoolean()).`as`("${endpointAndQuery.substringBefore('?')}: $answer").isTrue()
        return answer.path("data")
    }

    private val torrentFields = mapOf(
        "id" to NUMBER, "hash" to STRING, "name" to STRING, "size" to NUMBER, "download_state" to STRING, "progress" to NUMBER,
        "download_speed" to NUMBER, "eta" to NUMBER, "download_finished" to BOOLEAN, "download_present" to BOOLEAN,
    )

    @Test
    fun theUserHasItsPlanAndExtraSlots() {
        val user = get("user/me")
        assertFields(user, "user/me", mapOf("plan" to NUMBER, "additional_concurrent_slots" to NUMBER))
        assertThat(user.path("plan").asInt()).`as`("plan of the account").isBetween(0, 3)
    }

    @Test
    fun theStatisticsHaveTheDownloadedBytesByHour() {
        val hours = get("user/stats?general=false&bandwidth=true&bandwidth_grouping=hour").path("bandwidth")
        assertThat(hours.isArray).`as`("bandwidth: $hours").isTrue()
        hours.forEach { hour ->
            assertFields(hour, "bandwidth", mapOf("date" to STRING, "bytes_downloaded" to NUMBER))
            OffsetDateTime.parse(hour.path("date").asString())
        }
    }

    @Test
    fun theTorrentsHaveWhatBoatReads() {
        val torrents = get("torrents/mylist?bypass_cache=true&files=false")
        // an account without torrents answers ITEM_NOT_FOUND with success and no list
        if (torrents.isNull || torrents.isMissingNode) return
        assertThat(torrents.isArray).`as`("mylist: $torrents").isTrue()
        torrents.forEach { torrent ->
            assertFields(torrent, "torrent", torrentFields)
            val progress = torrent.path("progress").asDouble()
            assertThat(progress).`as`("progress of $torrent, documented from 0 to 1").isBetween(0.0, 1.0)
        }
    }

    @Test
    fun theFilesOfAReadyTorrentHaveWhatBoatReadsAndALink() {
        val torrents = get("torrents/mylist?bypass_cache=true&files=false")
        val ready = torrents.firstOrNull { it.path("download_finished").asBoolean() && it.path("download_present").asBoolean() } ?: return
        val torrentId = ready.path("id").asString()
        // asked for by id it is the torrent itself, not a list
        val torrent = get("torrents/mylist?bypass_cache=true&id=$torrentId")
        assertFields(torrent, "mylist by id", torrentFields + ("files" to ARRAY))
        val files = torrent.path("files")
        files.forEach { assertFields(it, "file", mapOf("id" to NUMBER, "name" to STRING, "size" to NUMBER)) }
        val fileId = files.path(0).path("id").asString().ifEmpty { return }
        val link = get("torrents/requestdl?token=${Formatting.urlEncode(settings.torboxApiKey.orEmpty())}&torrent_id=$torrentId&file_id=$fileId&redirect=false")
        assertThat(link.asString()).`as`("download link").startsWith("http")
    }

    @Test
    fun theCacheCheckAnswersWithTheCachedHashes() {
        val data = get("torrents/checkcached?format=list&hash=${"0".repeat(40)}")
        // what it answers for nothing cached isn't documented: boat takes null, a list and an object
        assertThat(data.isNull || data.isMissingNode || data.isArray || data.isObject).`as`("checkcached: $data").isTrue()
        println("TorBox answers a cache check with nothing cached with: $data")
    }

    @Test
    fun theClientReadsTheAccountWithoutErrors() {
        val torbox = Torbox(httpHelper, { settings.torboxApiKey })
        val errors = expectedErrors(Torbox::class.java) {
            torbox.getTransfers()
            assertThat(torbox.getRemainingTrafficInMB()).isGreaterThanOrEqualTo(0.0)
            torbox.cachedTorrentIds(listOf(SearchHit(name = "x", magnetUri = "magnet:?xt=urn:btih:${"0".repeat(40)}")))
        }
        assertThat(errors.map { it.formattedMessage }).isEmpty()
    }
}
