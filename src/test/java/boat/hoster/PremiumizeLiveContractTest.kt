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
import boat.transfer.TransferStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/**
 * The real answers of Premiumize to what [Premiumize] asks, with `PREMIUMIZE_APIKEY` (skipped without one). Only reading
 * calls: nothing is added to or deleted from the account. The fields of transfers and files are only checked if the
 * account has some.
 */
@Tag("live")
internal class PremiumizeLiveContractTest {

    private val settings = BoatSettings()
    private val httpHelper = HttpHelper(settings)
    private val premiumize = Premiumize(httpHelper, settings)

    @BeforeEach
    fun needsAKey() = LiveContract.assumeRealKey(BoatSettings.PREMIUMIZE_APIKEY, settings.premiumizeApiKey)

    private val headers get() = mapOf("Authorization" to "Bearer ${settings.premiumizeApiKey}")

    private fun get(endpoint: String) =
        read(httpHelper.getPage("https://www.premiumize.me/api/$endpoint", null, headers, HttpHelper.DEFAULT_TIMEOUT), endpoint)

    private fun post(endpoint: String, form: String) = read(
        httpHelper.getPage(
            "https://www.premiumize.me/api/$endpoint", form, headers + ("Content-Type" to "application/x-www-form-urlencoded"), HttpHelper.DEFAULT_TIMEOUT,
        ), endpoint,
    )

    private fun assertSuccess(answer: tools.jackson.databind.JsonNode, endpoint: String) {
        assertThat(answer.path("status").asString()).`as`("$endpoint: $answer").isEqualTo("success")
    }

    @Test
    fun theKeyInTheHeaderIsAccepted() {
        val account = get("account/info")
        assertSuccess(account, "account/info")
        assertFields(account, "account/info", mapOf("limit_used" to NUMBER))
    }

    @Test
    fun theTransfersHaveWhatBoatReads() {
        val list = get("transfer/list")
        assertSuccess(list, "transfer/list")
        assertFields(list, "transfer/list", mapOf("transfers" to ARRAY))
        list.path("transfers").forEach { transfer ->
            assertFields(
                transfer, "transfer",
                mapOf("id" to STRING, "name" to STRING, "status" to STRING, "progress" to NUMBER, "message" to STRING, "folder_id" to STRING, "file_id" to STRING),
                nullable = setOf("folder_id", "file_id", "message"),
            )
            assertThat(HosterStatus.of(transfer.path("status").asString())).`as`("status of $transfer").isNotEqualTo(TransferStatus.UNKNOWN)
        }
    }

    @Test
    fun theFilesHaveWhatBoatReads() {
        val root = get("folder/list?includebreadcrumbs=false")
        assertSuccess(root, "folder/list")
        assertFields(root, "folder/list", mapOf("content" to ARRAY))
        root.path("content").forEach { entry ->
            assertFields(entry, "entry", mapOf("id" to STRING, "name" to STRING, "type" to STRING))
            if (entry.path("type").asString() == "file") assertFields(entry, "file", mapOf("size" to NUMBER, "link" to STRING))
        }
    }

    @Test
    fun theCacheCheckAnswersOneBooleanPerItemAsPost() {
        val hashes = listOf("dd8255ecdc7ca55fb0bbf81323d87062db1f6d1c", "0".repeat(40))
        val answer = post("cache/check", hashes.joinToString("&") { Formatting.urlEncode("items[]") + "=" + it })
        assertSuccess(answer, "cache/check")
        assertFields(answer, "cache/check", mapOf("response" to ARRAY))
        assertThat(answer.path("response").toList()).hasSize(hashes.size).allMatch { BOOLEAN.matches(it) }
    }

    @Test
    fun theClientReadsTheAccountWithoutErrors() {
        val errors = expectedErrors(Premiumize::class.java) {
            premiumize.getTransfers()
            assertThat(premiumize.getRemainingTrafficInMB()).isGreaterThanOrEqualTo(0.0)
            premiumize.cachedTorrentIds(listOf(SearchHit(name = "x", magnetUri = "magnet:?xt=urn:btih:${"0".repeat(40)}")))
        }
        assertThat(errors.map { it.formattedMessage }).isEmpty()
    }
}
