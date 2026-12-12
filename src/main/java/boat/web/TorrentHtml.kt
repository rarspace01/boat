package boat.web

import boat.info.MediaType
import boat.torrent.Torrent
import boat.torrent.TorrentRating
import boat.html.sourceComment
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
import java.time.Duration
import java.util.Base64

/**
 * A search result with its download form, or a torrent at a hoster on the info page. Everything from the search
 * engines and the hosters is text, kotlinx.html escapes it.
 */
fun FlowContent.torrentEntry(torrent: Torrent, remoteMediaId: String? = null, mediaType: MediaType? = null, mediaYear: Int? = null) = with(torrent) {
    val seedRatio = if (leecher > 0) seeder.toDouble() / leecher.toDouble() else seeder.toDouble()
    val magnetUriBase64 = if (magnetUri.isEmpty()) "" else Base64.getUrlEncoder().encodeToString(magnetUri.toByteArray(StandardCharsets.UTF_8))
    +"[$name][${retrieveSourceName()}]"
    if (!isRemoteTorrent) {
        // the leechers and seeders are only in the source of the page
        +"[$size@"
        sourceComment(" ][$leecher/$seeder][ ")
        +String.format("%.2f]", seedRatio)
        sourceComment(String.format(" R: %.2f ", searchRating))
    }
    if (cached.isNotEmpty()) +"⚡"
    if (isVerified) +"✅"
    if (isNotARemoteTorrent(magnetUriBase64)) {
        // a form, downloads only take POST (see CrossSiteRequestFilter)
        val otherYear = TorrentRating.yearMatchOf(name, mediaYear) == TorrentRating.YearMatch.MISMATCH
        if (otherYear) b { +"⚠ ${TorrentRating.releaseYears(name).joinToString("/")} is not $mediaYear" }
        form(action = "./download", method = FormMethod.post, classes = "download") {
            if (otherYear) onSubmit = WebPages.CONFIRM_OTHER_YEAR_SCRIPT
            hiddenInput(name = "d") { value = magnetUriBase64 }
            if (!remoteMediaId.isNullOrEmpty()) hiddenInput(name = "mid") { value = remoteMediaId }
            mediaType?.let { hiddenInput(name = "mt") { value = it.name } }
            button(type = ButtonType.submit) { +"Download" }
        }
    }
    if (debugRating.isNotEmpty()) sourceComment(" $debugRating ")
    if (remoteStatusText.isNotEmpty() && remoteProgress != null) {
        val progress = if (remoteStatusText.contains("Uploading")) "" else "/" + remoteProgress.orEmpty()
        +" ${remoteStatusText.replace("finished".toRegex(), "Waiting for Upload")}$progress"
    }
    if (eta != Duration.ZERO) +" ETA:$eta"
    if (!isNotARemoteTorrent(magnetUriBase64)) +"$torrentId - $remoteId - folder_id: $folder_id file_id: $file_id"
    br()
}
