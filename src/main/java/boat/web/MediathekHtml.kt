package boat.web

import boat.media.MediaType
import boat.mediathek.MediathekLanguage
import boat.mediathek.MediathekSearch
import boat.search.SearchHit
import boat.search.TorrentRating
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.button
import kotlinx.html.dataList
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.hiddenInput
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.option
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary
import java.util.Locale

private const val EPISODE_LIST = "mediathekEpisodes"

/**
 * What the public broadcasters have of the selected title, for the list of the releases. [rated] are the hits rated like
 * a cached torrent, with the uri of the file. [uncertain] are those whose episode isn't known: they can't be downloaded
 * without entering it, so they come last.
 */
internal class MediathekHits(private val result: MediathekSearch.Result, private val title: String, private val mediaId: String, private val mediaType: MediaType, private val mediaYear: Int?, searchString: String) {
    private val hitByUri = result.hits.associateBy { it.entry.url }
    val uncertain: List<MediathekSearch.Hit> = result.hits.filter { isUncertain(it) }
    val rated: List<SearchHit> = result.hits.filterNot { isUncertain(it) }.map { rate(it, searchString) }
    val couldSearch: Boolean get() = result.couldSearch

    private fun isUncertain(hit: MediathekSearch.Hit) = mediaType == MediaType.Series && hit.episode == null

    /** The search may be by the German title or by the one of the database, the name which fits better counts. */
    private fun rate(hit: MediathekSearch.Hit, searchString: String): SearchHit = (result.names + title).map { name ->
        val entry = hit.entry
        val releaseName = MediathekSearch.releaseName(
            name, mediaYear ?: entry.madeIn.firstOrNull(), hit.episode?.season, hit.episode?.episode, entry.height, entry.language, hit.isDubbed,
        )
        val found = SearchHit(source = "Mediathek", name = releaseName, sizeInMB = entry.sizeInMB, magnetUri = entry.url, isVerified = true, cached = listOf("Mediathek"))
        TorrentRating.evaluateRating(found, searchString, isCachedUsable = true, mediaYear = mediaYear)
    }.maxBy { it.searchRating }

    /** Shows [hit] if it is one of the [rated], false if it is a torrent. */
    fun show(flow: FlowContent, hit: SearchHit, recommended: Boolean): Boolean {
        val found = hitByUri[hit.magnetUri] ?: return false
        flow.mediathekHit(found, title, mediaId, mediaType, mediaYear, hit, recommended)
        return true
    }

    fun showUncertain(flow: FlowContent, hit: MediathekSearch.Hit) = flow.mediathekHit(hit, title, mediaId, mediaType, mediaYear, null, false)

    /** The episodes the [uncertain] suggest, once for the page. */
    fun episodeSuggestions(flow: FlowContent) {
        if (uncertain.isEmpty()) return
        flow.dataList {
            id = EPISODE_LIST
            result.episodes.forEach { episode ->
                option { value = number(episode.season, episode.episode); +listOfNotNull(episode.names.firstOrNull(), episode.aired?.year?.toString()).joinToString(", ") }
            }
        }
    }
}

private fun number(season: Int, episode: Int) = "S%02dE%02d".format(season, episode)

private fun FlowContent.mediathekHit(hit: MediathekSearch.Hit, title: String, mediaId: String, mediaType: MediaType, mediaYear: Int?, rated: SearchHit?, recommended: Boolean) {
    val entry = hit.entry
    val isUncertain = mediaType == MediaType.Series && hit.episode == null
    div(classes = "item") {
        div(classes = "main") {
            strong { +listOfNotNull(hit.episode?.let { number(it.season, it.episode) }, entry.title).joinToString(" ") }
            div(classes = "meta") {
                if (recommended) span(classes = "chip ok") { +"Recommended" }
                span(classes = "chip ok") { +"⚡ Mediathek" }
                entry.height?.let { span(classes = "chip") { +"${it}p" } }
                val language = MediathekLanguage.NAMES[entry.language] ?: "Original language"
                span(classes = "chip") { +(if (hit.isDubbed) "$language, dubbed" else language) }
                if (entry.subtitleUrl != null) span(classes = "chip") { +"German subtitles" }
                // straight from the broadcaster, it can't be a fake
                span(classes = "chip") { +"✅ trusted" }
                +listOfNotNull(
                    entry.channel,
                    entry.madeIn.takeIf { it.isNotEmpty() }?.joinToString("/"),
                    if (entry.season != null && entry.episode != null) "there ${number(entry.season, entry.episode)}" else null,
                    entry.minutes.takeIf { it > 0 }?.let { "$it min" },
                    entry.date?.let { "online since $it" },
                    entry.sizeInMB.takeIf { it > 0 }?.let { "about ${MediathekSearch.sizeText(it)}" },
                ).joinToString(" · ")
            }
            if (isUncertain) div(classes = "warn") { +"⚠ Not sure which episode of TVDB this is, please enter it" }
            if (entry.description.isNotBlank() || rated != null) details {
                summary { +"More" }
                if (entry.description.isNotBlank()) div(classes = "meta") { +entry.description }
                rated?.let { div(classes = "meta") { +"Rating %.2f %s".format(Locale.ROOT, it.searchRating, it.debugRating) } }
            }
        }
        div(classes = "actions") {
            form(action = "./mediathek", method = FormMethod.post) {
                hiddenInput(name = "u") { value = entry.url }
                hiddenInput(name = "t") { value = title }
                hiddenInput(name = "mid") { value = mediaId }
                hiddenInput(name = "mt") { value = mediaType.name }
                mediaYear?.let { hiddenInput(name = "my") { value = "$it" } }
                hiddenInput(name = "l") { value = entry.language }
                entry.subtitleUrl?.let { hiddenInput(name = "sub") { value = it } }
                entry.sizeInMB.takeIf { it > 0 }?.let { hiddenInput(name = "size") { value = (it * 1024 * 1024).toLong().toString() } }
                if (isUncertain) {
                    input(type = InputType.text, name = "e") {
                        required = true; placeholder = "S01E05"; pattern = "[Ss][0-9]{1,4}[Ee][0-9]{1,4}"; size = "8"
                        attributes["list"] = EPISODE_LIST; attributes["aria-label"] = "Episode of ${entry.title}"
                    }
                } else hit.episode?.let { hiddenInput(name = "e") { value = number(it.season, it.episode) } }
                button(type = ButtonType.submit, classes = if (recommended) "primary" else null) { +"Download" }
            }
        }
    }
}
