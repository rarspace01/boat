package boat.web

import boat.media.MediaType
import boat.mediathek.MediathekLanguage
import boat.mediathek.MediathekSearch
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.button
import kotlinx.html.dataList
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.hiddenInput
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.span
import kotlinx.html.strong
import kotlinx.html.summary

private const val FIRST_HITS = 10
private const val EPISODE_LIST = "mediathekEpisodes"

/** What the public broadcasters have of the title, each with a button which uploads it without a hoster. Nothing if they have nothing. */
internal fun FlowContent.mediathekHits(result: MediathekSearch.Result, title: String, mediaId: String, mediaType: MediaType, mediaYear: Int?) {
    if (result.couldSearch && result.hits.isEmpty()) return
    h2 { +"Mediathek" }
    if (!result.couldSearch) {
        p(classes = "muted") { +"The Mediatheken couldn't be searched right now." }
        return
    }
    p(classes = "muted") { +"${result.hits.size} from the public broadcasters, straight from their servers" }
    if (mediaType == MediaType.Series && result.hits.any { it.episode == null }) {
        dataList {
            id = EPISODE_LIST
            result.episodes.forEach { episode ->
                option { value = number(episode.season, episode.episode); +listOfNotNull(episode.names.firstOrNull(), episode.aired?.year?.toString()).joinToString(", ") }
            }
        }
    }
    div(classes = "results") {
        result.hits.take(FIRST_HITS).forEach { mediathekHit(it, title, mediaId, mediaType, mediaYear) }
        if (result.hits.size > FIRST_HITS) {
            details {
                summary { +"Show all ${result.hits.size} of the Mediathek" }
                result.hits.drop(FIRST_HITS).forEach { mediathekHit(it, title, mediaId, mediaType, mediaYear) }
            }
        }
    }
}

private fun number(season: Int, episode: Int) = "S%02dE%02d".format(season, episode)

private fun FlowContent.mediathekHit(hit: MediathekSearch.Hit, title: String, mediaId: String, mediaType: MediaType, mediaYear: Int?) {
    val entry = hit.entry
    val isUncertain = mediaType == MediaType.Series && hit.episode == null
    div(classes = "item") {
        div(classes = "main") {
            strong { +listOfNotNull(hit.episode?.let { number(it.season, it.episode) }, entry.title).joinToString(" ") }
            div(classes = "meta") {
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
            if (entry.description.isNotBlank()) details { summary { +"More" }; div(classes = "meta") { +entry.description } }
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
                button(type = ButtonType.submit) { +"Download" }
            }
        }
    }
}
