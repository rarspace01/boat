package boat.mediathek

import boat.releases.MediathekLinks
import java.time.LocalDate

/** A programme of a Mediathek as it lists it. [season] and [episode] are the ones of the broadcaster, see [MediathekEpisodes]. */
data class MediathekEntry(
    val channel: String,
    /** The title without the numbers and the notes the broadcaster added. */
    val title: String,
    val url: String,
    val season: Int? = null,
    val episode: Int? = null,
    /** The year the title tells it was first shown in ("Retro-Folge von 1997"). The [date] is only when it was put online. */
    val firstShown: Int? = null,
    val date: LocalDate? = null,
    val seconds: Int = 0,
    /** About, 0 if unknown. */
    val sizeInMB: Double = 0.0,
    /** The years a movie was made in as far as its title tells them ("Spielfilm, USA 1979/2019"). */
    val madeIn: List<Int> = emptyList(),
    val description: String = "",
    /** The subtitles of the broadcaster, null if there are none boat can convert. */
    val subtitleUrl: String? = null,
    /** See [MediathekLanguage]. */
    val language: String = MediathekLanguage.GERMAN,
) {
    val minutes: Int get() = seconds / 60
    val height: Int? get() = MediathekLinks.heightOf(url)
}
