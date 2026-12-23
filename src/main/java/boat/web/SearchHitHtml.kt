package boat.web

import boat.releases.SeasonRelease
import boat.media.MediaType
import boat.search.SearchHit
import boat.search.TorrentRating
import boat.search.VideoCodec
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.hiddenInput
import kotlinx.html.li
import kotlinx.html.onSubmit
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import kotlinx.html.title
import kotlinx.html.ul
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale

private val uhd = Regex("(?<![a-z0-9])(?:2160p|4k|uhd)(?![a-z0-9])")
private val resolution = Regex("(?<![a-z0-9])(1080|720|576|480)[pi](?![a-z0-9])")
private val hdr = Regex("(?<![a-z0-9])(?:hdr10\\+?|hdr|dv|dovi|dolby[ ._-]?vision)(?![a-z0-9])")
private val remux = Regex("(?<![a-z0-9])remux(?![a-z0-9])")
private val web = Regex("(?<![a-z0-9])web(?:[ ._-]?(?:dl|rip))?(?![a-z0-9])")
private val bluRay = Regex("(?<![a-z0-9])(?:blu-?ray|bdrip|brrip)(?![a-z0-9])")
private val hdtv = Regex("(?<![a-z0-9])hdtv(?![a-z0-9])")

/** The most files of a torrent "More" lists. */
private const val MAX_LISTED_FILES = 20

/** What the name of a release tells of its quality: resolution, source, codec, HDR, remux. */
internal fun qualityTags(name: String): List<String> {
    val lowerCased = name.lowercase(Locale.ROOT)
    val codec = VideoCodec.of(name)?.let {
        when (it) {
            VideoCodec.H264 -> "H.264"
            VideoCodec.MPEG4_PART2 -> "XviD"
            else -> it.name
        }
    }
    return listOfNotNull(
        if (uhd.containsMatchIn(lowerCased)) "2160p" else resolution.find(lowerCased)?.let { it.groupValues[1] + "p" },
        when {
            remux.containsMatchIn(lowerCased) -> "Remux"
            bluRay.containsMatchIn(lowerCased) -> "BluRay"
            web.containsMatchIn(lowerCased) -> "WEB"
            hdtv.containsMatchIn(lowerCased) -> "HDTV"
            else -> null
        },
        codec,
        "HDR".takeIf { hdr.containsMatchIn(lowerCased) },
    )
}

/**
 * A search result with its download form: the name, what it is (size, quality, cached), the warnings
 * (another year, far too small for its name, a season pack which misses aired episodes: [missingEpisodes]) and, closed, the search engine which found it, the hosters it is cached at, the seeders, the rating and the files. [recommended] marks
 * the best one. With [blockSearch] (for admins: the query of the search page) "More" has a button which blocks the release
 * as a fake ([boat.search.FakeReleases]) and shows the search again, without it. Everything from the search engines is
 * text, kotlinx.html escapes it.
 */
fun FlowContent.searchHitEntry(
    hit: SearchHit, remoteMediaId: String? = null, mediaType: MediaType? = null, mediaYear: Int? = null, recommended: Boolean = false,
    missingEpisodes: List<Int>? = null, blockSearch: String? = null,
) = with(hit) {
    val otherYear = TorrentRating.yearMatchOf(name, mediaYear) == TorrentRating.YearMatch.MISMATCH
    val tooSmall = TorrentRating.isTooSmall(name, sizeInMB)
    div(classes = "item") {
        div(classes = "main") {
            strong { +name }
            div(classes = "meta") {
                if (recommended) span(classes = "chip ok") { +"Recommended" }
                qualityTags(name).forEach { span(classes = "chip") { +it } }
                if (cached.isNotEmpty()) span(classes = "chip ok") { +"⚡ cached" }
                if (isVerified) span(classes = "chip") { +"✅ trusted" }
                +size
            }
            if (otherYear) div(classes = "warn") { +"⚠ ${TorrentRating.releaseYears(name).joinToString("/")} is not $mediaYear, probably another title" }
            if (!missingEpisodes.isNullOrEmpty()) {
                div(classes = "warn") { +"⚠ Incomplete season, its files miss ${SeasonRelease.episodeRangesText(missingEpisodes)}" }
            }
            if (tooSmall) {
                val minimum = TorrentRating.minimumSizeInMB(name)?.let { " (less than %.0f MB)".format(Locale.ROOT, it) } ?: ""
                div(classes = "warn") { +"⚠ Far too small for its name$minimum, probably a fake" }
            }
            details {
                summary { +"More" }
                if (source.isNotBlank()) div(classes = "meta") { +"Found at $source" }
                if (cached.isNotEmpty()) div(classes = "meta") { +"Cached at ${cached.joinToString(", ")}" }
                div(classes = "meta") {
                    val seedRatio = if (leecher > 0) seeder.toDouble() / leecher.toDouble() else seeder.toDouble()
                    +("Seeders $seeder · leechers $leecher · ratio %.2f".format(Locale.ROOT, seedRatio) + if (statsVerified) " (from the tracker)" else "")
                }
                div(classes = "meta") { +("Rating %.2f".format(Locale.ROOT, searchRating) + if (debugRating.isNotEmpty()) " $debugRating" else "") }
                fileNames?.takeIf { it.isNotEmpty() }?.let { files ->
                    div(classes = "meta") { +"Files (${files.size}):" }
                    ul(classes = "meta") {
                        files.take(MAX_LISTED_FILES).forEach { li { +it } }
                        if (files.size > MAX_LISTED_FILES) li { +"…" }
                    }
                }
                val hash = infoHash
                if (blockSearch != null && hash != null) {
                    form(action = "./admin/blockFakeRelease", method = FormMethod.post) {
                        onSubmit = WebPages.CONFIRM_BLOCK_FAKE_SCRIPT
                        hiddenInput(name = "uri") { value = hash }
                        hiddenInput(name = "name") { value = hit.name }
                        hiddenInput(name = "search") { value = blockSearch }
                        button(type = ButtonType.submit, classes = "warn") { title = "leave it out of every search from now on"; +"Block as fake" }
                    }
                }
            }
        }
        if (magnetUri.isNotEmpty()) {
            div(classes = "actions") {
                // a form, downloads only take POST (see CrossSiteRequestFilter)
                form(action = "./download", method = FormMethod.post) {
                    if (otherYear) onSubmit = WebPages.CONFIRM_OTHER_YEAR_SCRIPT
                    hiddenInput(name = "d") { value = Base64.getUrlEncoder().encodeToString(magnetUri.toByteArray(StandardCharsets.UTF_8)) }
                    // the magnet doesn't tell it, the transfer shows it
                    if (sizeInBytes > 0) hiddenInput(name = "size") { value = sizeInBytes.toString() }
                    if (!remoteMediaId.isNullOrEmpty()) hiddenInput(name = "mid") { value = remoteMediaId }
                    mediaType?.let { hiddenInput(name = "mt") { value = it.name } }
                    button(type = ButtonType.submit, classes = if (recommended) "primary" else null) { +"Download" }
                }
            }
        }
    }
}
