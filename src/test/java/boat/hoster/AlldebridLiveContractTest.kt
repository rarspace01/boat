package boat.hoster

import boat.core.BoatSettings
import boat.core.HttpHelper
import boat.expectedErrors
import boat.hoster.LiveContract.Type.ARRAY
import boat.hoster.LiveContract.Type.BOOLEAN
import boat.hoster.LiveContract.Type.NUMBER
import boat.hoster.LiveContract.Type.OBJECT
import boat.hoster.LiveContract.Type.STRING
import boat.hoster.LiveContract.assertFields
import boat.hoster.LiveContract.read
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode

/**
 * The real answers of AllDebrid to what [Alldebrid] asks, with `ALLDEBRID_APIKEY` (skipped without one). AllDebrid has
 * no OpenAPI spec, so this is its contract. Only reading calls: nothing is added, unlocked or deleted. The fields of
 * magnets and files are only checked if the account has some.
 */
@Tag("live")
internal class AlldebridLiveContractTest {

    private val settings = BoatSettings()
    private val httpHelper = HttpHelper(settings)

    @BeforeEach
    fun needsAKey() = LiveContract.assumeRealKey(BoatSettings.ALLDEBRID_APIKEY, settings.alldebridApiKey)

    /** The `data` of a successful answer, as boat asks: POST form, the key in the header. */
    private fun call(endpoint: String, form: String = ""): JsonNode {
        val headers = mapOf("Authorization" to "Bearer ${settings.alldebridApiKey}", "Content-Type" to "application/x-www-form-urlencoded")
        val response = httpHelper.postPageResponse("https://api.alldebrid.com/$endpoint", form, headers)
        assertThat(response.status).`as`("HTTP status of $endpoint").isBetween(200, 299)
        val answer = read(response.page, endpoint)
        assertThat(answer.path("status").asString()).`as`("$endpoint: $answer").isEqualTo("success")
        assertFields(answer, endpoint, mapOf("data" to OBJECT))
        return answer.path("data")
    }

    @Test
    fun theUserHasWhatTheTrafficIsReadFrom() {
        val user = call("v4/user").path("user")
        assertFields(user, "v4/user", mapOf("isPremium" to BOOLEAN, "isTrial" to BOOLEAN))
        if (user.path("isTrial").asBoolean()) assertFields(user, "v4/user", mapOf("remainingTrialQuota" to NUMBER))
    }

    @Test
    fun theMagnetsHaveWhatBoatReads() {
        val data = call("v4.1/magnet/status")
        assertFields(data, "v4.1/magnet/status", mapOf("magnets" to ARRAY))
        data.path("magnets").forEach { magnet ->
            assertFields(magnet, "magnet", mapOf("id" to NUMBER, "filename" to STRING, "size" to NUMBER, "status" to STRING, "statusCode" to NUMBER))
            assertThat(magnet.path("statusCode").asInt()).`as`("statusCode of $magnet").isBetween(0, 15)
        }
    }

    @Test
    fun theFilesOfAReadyMagnetHaveWhatBoatReads() {
        val ready = call("v4.1/magnet/status").path("magnets").firstOrNull { it.path("statusCode").asInt() == 4 } ?: return
        val files = call("v4/magnet/files", "id%5B%5D=" + ready.path("id").asString()).path("magnets").path(0).path("files")
        assertThat(files.isArray).`as`("files of $ready").isTrue()
        fun check(nodes: JsonNode) {
            nodes.forEach { node ->
                assertFields(node, "file", mapOf("n" to STRING))
                if (node.has("e")) check(node.path("e")) else assertFields(node, "file", mapOf("s" to NUMBER, "l" to STRING))
            }
        }
        check(files)
    }

    @Test
    fun theClientReadsTheAccountWithoutErrors() {
        val alldebrid = Alldebrid(httpHelper, { settings.alldebridApiKey })
        val errors = expectedErrors(Alldebrid::class.java) {
            alldebrid.getTransfers()
            assertThat(alldebrid.getRemainingTrafficInMB()).isGreaterThanOrEqualTo(0.0)
        }
        assertThat(errors.map { it.formattedMessage }).isEmpty()
    }
}
