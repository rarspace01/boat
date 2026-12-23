package boat.hoster

import boat.transfer.TransferStatus
import org.assertj.core.api.Assertions.assertThat
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.junit.jupiter.api.Test

/**
 * Checks what [Premiumize] sends and reads against Premiumize's API documentation (https://www.premiumize.me/api):
 * every endpoint with the method boat uses, every parameter and field documented, and none of the fields boat relies on
 * listed under "Deprecated values". Premiumize has no current OpenAPI spec, so the test reads a copy of the page in the
 * test resources, trimmed to the documentation; refresh it as `scripts/trim-premiumize-docs.py` says.
 */
internal class PremiumizeContractTest {

    private val docs = Jsoup.parse(javaClass.getResource("/premiumize-api-docs.html")!!.readText())

    /** An endpoint as documented: its method, the names it documents and those it lists as deprecated. */
    private class Endpoint(val method: String, val documented: Set<String>, val deprecated: Set<String>, val section: List<Element>)

    private fun endpoint(path: String): Endpoint {
        val heading = docs.select("h4").firstOrNull { it.selectFirst("code")?.text() == path }
        assertThat(heading).`as`("$path is documented").isNotNull()
        val section = generateSequence(heading!!.nextElementSibling()) { it.nextElementSibling() }
            .takeWhile { it.tagName() !in setOf("h2", "h3", "h4") }.toList()
        val deprecatedAt = section.indexOfFirst { it.tagName() == "h5" && it.text().startsWith("Deprecated") }
        val current = if (deprecatedAt < 0) section else section.take(deprecatedAt)
        val deprecated = if (deprecatedAt < 0) emptyList() else section.drop(deprecatedAt + 1)
        return Endpoint(
            method = heading.selectFirst(".badge")!!.text(),
            documented = current.flatMap { names(it) }.toSet(),
            // the names a deprecation note is about stand before its dash
            deprecated = deprecated.flatMap { it.select("li") }.flatMap { li ->
                Jsoup.parse(li.html().substringBefore("—")).select("code").map { it.text().substringBefore('=') }
            }.toSet(),
            section = current,
        )
    }

    /** The names in [element]: those in code elements (`includebreadcrumbs=true` as `includebreadcrumbs`) and the keys of its JSON examples. */
    private fun names(element: Element): List<String> =
        element.select("code").flatMap { code ->
            if (code.parent()?.tagName() == "pre") JSON_KEY.findAll(code.wholeText()).map { it.groupValues[1] }.toList()
            else listOf(code.text().substringBefore('='))
        }

    private fun assertUses(path: String, method: String, vararg names: String) {
        val endpoint = endpoint(path)
        assertThat(endpoint.method).`as`("method of $path").isEqualTo(method)
        assertThat(endpoint.documented).`as`("documented names of $path").contains(*names)
        assertThat(endpoint.deprecated).`as`("deprecated names of $path").doesNotContain(*names)
    }

    @Test
    fun theKeyGoesInTheAuthorizationHeader() {
        assertThat(docs.text()).contains("Authorization: Bearer YOUR_API_KEY")
    }

    @Test
    fun anErrorHasAStatusAndAMessage() {
        val envelope = docs.select("pre code").map { it.wholeText() }.first { it.contains("\"error\"") && it.contains("\"message\"") }
        assertThat(JSON_KEY.findAll(envelope).map { it.groupValues[1] }.toList()).contains("status", "message")
    }

    @Test
    fun theTransfersAreListedWithTheirStateAndPlace() {
        assertUses("/api/transfer/list", "GET", "transfers", "id", "name", "status", "progress", "message", "folder_id", "file_id")
    }

    @Test
    fun theSourceOfATransferIsDeprecatedAndOnlyReadIfThere() {
        // Premiumize.parseRemoteTorrents reads src as optional: it is a link to a proxy, the magnet uri only in older answers
        assertThat(endpoint("/api/transfer/list").deprecated).contains("src")
    }

    @Test
    fun everyDocumentedStatusOfATransferIsKnown() {
        val statusNote = endpoint("/api/transfer/list").section.flatMap { it.select("li") }
            .first { it.selectFirst("code")?.text() == "status" }
        val statuses = statusNote.select("code").drop(1).map { it.text() }.toSet()
        assertThat(statuses).contains("queued", "running", "finished", "seeding", "error")
        statuses.forEach { assertThat(HosterStatus.of(it)).`as`(it).isNotEqualTo(TransferStatus.UNKNOWN) }
    }

    @Test
    fun aTransferIsCreatedFromItsSource() {
        assertUses("/api/transfer/create", "POST", "src", "status", "id")
    }

    @Test
    fun aTransferIsDeletedByItsId() {
        assertUses("/api/transfer/delete", "POST", "id", "status")
    }

    @Test
    fun theFilesAreListedByFolder() {
        assertUses("/api/folder/list", "GET", "id", "includebreadcrumbs", "content", "name", "type", "size", "link")
    }

    @Test
    fun aSingleFileTellsItsSize() {
        assertUses("/api/item/details", "GET", "id", "size")
    }

    @Test
    fun theCacheIsCheckedByItems() {
        assertUses("/api/cache/check", "POST", "items[]", "response")
    }

    @Test
    fun theTrafficComesFromTheFairUseLimit() {
        assertUses("/api/account/info", "GET", "limit_used")
    }

    companion object {
        private val JSON_KEY = Regex("\"([A-Za-z_\\[\\]]+)\"\\s*:")
    }
}
