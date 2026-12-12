package boat.web

import boat.info.MediaType
import boat.torrent.Torrent
import boat.torrent.TorrentRating
import org.apache.logging.log4j.util.Strings
import org.springframework.web.util.HtmlUtils
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Base64

/**
 * A search result with its download form, or a torrent at a hoster on the info page. Everything from the search
 * engines and the hosters is escaped.
 */
fun Torrent.toHtml(remoteMediaId: String? = null, mediaType: MediaType? = null, mediaYear: Int? = null): String {
    val stringBuilder = StringBuilder()
    val seedRatio: Double
    seedRatio = if (leecher > 0) {
        seeder.toDouble() / leecher.toDouble()
    } else {
        seeder.toDouble()
    }
    var magnetUriBase64 = ""
    if (magnetUri.isNotEmpty()) {
        magnetUriBase64 = Base64.getUrlEncoder().encodeToString(magnetUri.toByteArray(StandardCharsets.UTF_8))
    }
    stringBuilder.append(String.format("[%s][%s]", HtmlUtils.htmlEscape(name), HtmlUtils.htmlEscape(retrieveSourceName())))
    if (!isRemoteTorrent) {
        stringBuilder.append(String.format("[%s@<!-- ][%s/%s][ -->%.2f]", HtmlUtils.htmlEscape(size), leecher, seeder, seedRatio))
        stringBuilder.append(String.format("<!-- R: %.2f -->", searchRating))
    }
    if (cached.isNotEmpty()) {
        stringBuilder.append("⚡")
    }
    if (isVerified) {
        stringBuilder.append("✅")
    }
    if (isNotARemoteTorrent(magnetUriBase64)) {
        // a form, downloads only take POST (see CrossSiteRequestFilter)
        val otherYear = TorrentRating.yearMatchOf(name, mediaYear) == TorrentRating.YearMatch.MISMATCH
        if (otherYear) {
            stringBuilder.append("<b>⚠ ").append(TorrentRating.releaseYears(name).joinToString("/")).append(" is not ").append(mediaYear).append("</b>")
        }
        stringBuilder.append("<form method=\"post\" action=\"./download\" class=\"download\"")
            .append(if (otherYear) " onsubmit=\"${WebPages.CONFIRM_OTHER_YEAR_SCRIPT}\">" else ">")
            .append("<input type=\"hidden\" name=\"d\" value=\"").append(magnetUriBase64).append("\">")
        if (!remoteMediaId.isNullOrEmpty()) {
            stringBuilder.append("<input type=\"hidden\" name=\"mid\" value=\"").append(HtmlUtils.htmlEscape(remoteMediaId)).append("\">")
        }
        if (mediaType != null) {
            stringBuilder.append("<input type=\"hidden\" name=\"mt\" value=\"").append(mediaType.name).append("\">")
        }
        stringBuilder.append("<button type=\"submit\">Download</button></form>")
    }
    if (Strings.isNotEmpty(debugRating)) {
        stringBuilder.append(debugRating)
    }


    if (remoteStatusText.isNotEmpty() && remoteProgress != null) {
        // from the hoster, like everything here it goes into html
        var progress = "/" + HtmlUtils.htmlEscape(remoteProgress.orEmpty())
        if (remoteStatusText.contains("Uploading")) {
            progress = ""
        }
        stringBuilder.append(" ").append(HtmlUtils.htmlEscape(remoteStatusText.replace("finished".toRegex(), "Waiting for Upload")))
            .append(progress)
    }
    if (eta != Duration.ZERO) {
        stringBuilder.append(" ETA:").append(eta)
    }
    if (!isNotARemoteTorrent(magnetUriBase64)) {
        stringBuilder.append(
            String.format(
                "%s - %s - folder_id: %s file_id: %s",
                HtmlUtils.htmlEscape(torrentId),
                HtmlUtils.htmlEscape(remoteId),
                HtmlUtils.htmlEscape(folder_id.toString()),
                HtmlUtils.htmlEscape(file_id)
            )
        )
    }
    stringBuilder.append("</br>")
    return stringBuilder.toString()
}
