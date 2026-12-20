package boat.web.admin

import boat.core.LoggerDelegate
import boat.releases.MagnetUris
import boat.search.FakeReleases
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import kotlinx.html.ButtonType
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.code
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.p
import kotlinx.html.style
import kotlinx.html.table
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.title
import kotlinx.html.tr
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URLDecoder

/**
 * The torrents blocked as fakes ([FakeReleases]): the search leaves them out. A release blocked by mistake is unblocked
 * here, one the uploads don't catch (e.g. with a video which is no episode) is blocked by its magnet or info hash, here or
 * with the button of the search result.
 */
@RestController
@RequestMapping("/boat/admin")
class FakeReleaseController(private val fakeReleases: FakeReleases) {

    companion object {
        private val logger by LoggerDelegate()
        private val HEX_HASH = Regex("^[0-9a-fA-F]{40}$")
    }

    @GetMapping("/fakeReleases")
    fun fakeReleasesPage(@RequestParam(value = "message", required = false) message: String?): String = adminPage {
        h3 { +"Blocked releases" }
        message?.takeIf { it.isNotBlank() }?.let { p { b { +it } } }
        p {
            +("Torrents named like a movie or an episode whose files hold no video (e.g. an exe). An upload finds them, " +
                    "or a hoster which lists the files of a cached torrent. The search leaves them out, so neither the " +
                    "queue nor a subscription picks them again.")
        }
        form(action = "./blockFakeRelease", method = FormMethod.post) {
            input(type = InputType.text, name = "uri") { placeholder = "magnet uri or info hash"; size = "60"; required = true }
            +" "
            input(type = InputType.text, name = "name") { placeholder = "name (optional)"; size = "30" }
            +" "
            button(type = ButtonType.submit) { +"Block" }
        }
        br()
        val fakes = fakeReleases.all()
        if (fakes.isEmpty()) {
            +"No release is blocked."
            return@adminPage
        }
        +"${fakes.size} blocked"
        table {
            tr { th { +"found" }; th { +"name" }; th { +"why" }; th { +"info hash" }; th { } }
            fakes.forEach { fake ->
                tr {
                    td { +TIME_FORMAT.format(fake.foundAt) }
                    td { +fake.name }
                    td { +fake.reason }
                    td { code { +fake.infoHash } }
                    td {
                        form(action = "./unblockFakeRelease", method = FormMethod.post) {
                            style = "display:inline"
                            hiddenInput(name = "infoHash") { value = fake.infoHash }
                            button(type = ButtonType.submit) { title = "show it in the search again"; +"Unblock" }
                        }
                    }
                }
            }
        }
    }

    @PostMapping("/blockFakeRelease")
    fun blockFakeRelease(
        @RequestParam("uri") uri: String,
        @RequestParam(value = "name", required = false) name: String?,
        authentication: Authentication?,
        @RequestParam(value = "search", required = false) search: String? = null,
    ): ResponseEntity<Void> {
        val trimmed = uri.trim()
        val infoHash = MagnetUris.infoHash(trimmed) ?: trimmed.takeIf { it.matches(HEX_HASH) }?.lowercase()
            ?: return redirect("not a magnet uri or an info hash: ${trimmed.take(100)}", search)
        val releaseName = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: MagnetUris.displayName(trimmed)?.let { URLDecoder.decode(it, Charsets.UTF_8) } ?: infoHash
        fakeReleases.markFake(infoHash, releaseName, "blocked by hand by ${authentication?.name ?: "an admin"}")
        logger.info("{} blocked {} by hand", authentication?.name, infoHash)
        return redirect("blocked $releaseName as a fake", search)
    }

    @PostMapping("/unblockFakeRelease")
    fun unblockFakeRelease(@RequestParam("infoHash") infoHash: String, authentication: Authentication?): ResponseEntity<Void> {
        if (!fakeReleases.unmark(infoHash.trim())) return redirect("$infoHash was not blocked")
        logger.info("{} unblocked {}", authentication?.name, infoHash)
        return redirect("unblocked $infoHash")
    }

    /**
     * To the page of the blocked releases, which shows [message], or, blocked from a search result, back to the search
     * of the query [search] (the parameters of `/boat/query`), which runs again without the release.
     */
    private fun redirect(message: String, search: String? = null): ResponseEntity<Void> {
        // only the query of the search page: it can't lead to another page or site, nor break the header
        val query = search?.trim()?.takeIf { it.isNotEmpty() && it.none { c -> c.isISOControl() || c == '#' } }
            ?: return seeOther("./fakeReleases?message=" + urlEncode(message))
        return seeOther("../query?" + query + "&message=" + urlEncode(message))
    }
}
