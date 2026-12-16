package boat.web

import boat.media.MediaType
import boat.search.SearchHit
import boat.search.TorrentRating
import boat.web.html.sourceComment
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.hiddenInput
import kotlinx.html.onSubmit
import java.nio.charset.StandardCharsets
import java.util.Base64

/** A search result with its download form. Everything from the search engines is text, kotlinx.html escapes it. */
fun FlowContent.searchHitEntry(hit: SearchHit, remoteMediaId: String? = null, mediaType: MediaType? = null, mediaYear: Int? = null) = with(hit) {
    val seedRatio = if (leecher > 0) seeder.toDouble() / leecher.toDouble() else seeder.toDouble()
    +"[$name][$source]"
    // the leechers and seeders are only in the source of the page
    +"[$size@"
    sourceComment(" ][$leecher/$seeder][ ")
    +String.format("%.2f]", seedRatio)
    sourceComment(String.format(" R: %.2f ", searchRating))
    // the first letter of each hoster which has it cached, "⚡[P, A]" for Premiumize and Alldebrid
    if (cached.isNotEmpty()) +"⚡[${cached.joinToString(", ") { it.take(1) }}]"
    if (isVerified) +"✅"
    if (magnetUri.isNotEmpty()) {
        // a form, downloads only take POST (see CrossSiteRequestFilter)
        val otherYear = TorrentRating.yearMatchOf(name, mediaYear) == TorrentRating.YearMatch.MISMATCH
        if (otherYear) b { +"⚠ ${TorrentRating.releaseYears(name).joinToString("/")} is not $mediaYear" }
        form(action = "./download", method = FormMethod.post, classes = "download") {
            if (otherYear) onSubmit = WebPages.CONFIRM_OTHER_YEAR_SCRIPT
            hiddenInput(name = "d") { value = Base64.getUrlEncoder().encodeToString(magnetUri.toByteArray(StandardCharsets.UTF_8)) }
            if (!remoteMediaId.isNullOrEmpty()) hiddenInput(name = "mid") { value = remoteMediaId }
            mediaType?.let { hiddenInput(name = "mt") { value = it.name } }
            button(type = ButtonType.submit) { +"Download" }
        }
    }
    if (debugRating.isNotEmpty()) sourceComment(" $debugRating ")
    br()
}
