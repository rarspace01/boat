package boat.queue

import boat.media.MediaItem
import boat.media.MediaType
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.mapping.Document

/**
 * One entry of the queue. The id is the title, year, season and episode (if chosen) and the remote media id (if known),
 * so the same title with different years or seasons doesn't collide, nor a movie and a series of the same title and year.
 * One wanted in a better quality ([minimumHeight]) is an entry of its own, a missing title of the same name is another.
 */
@Document("queue")
data class QueueEntry(
    @Id
    val id: String,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val type: MediaType? = null,
    val mediaId: String? = null,
    /** Orders the queue, first in, first out. */
    val sequence: Long = 0,
    val season: Int? = null,
    val episode: Int? = null,
    /** See [MediaItem.minimumHeight]. */
    val minimumHeight: Int? = null,
) {
    fun toMediaItem() = MediaItem(
        title = title, originalTitle = originalTitle, year = year, type = type, id = mediaId, season = season, episode = episode,
        minimumHeight = minimumHeight,
    )

    companion object {
        fun idOf(mediaItem: MediaItem): String = mediaItem.title + (mediaItem.year?.let { " ($it)" } ?: "") +
                (mediaItem.season?.let { " S%02d".format(it) + (mediaItem.episode?.let { e -> "E%02d".format(e) } ?: "") } ?: "") +
                (mediaItem.id?.takeIf { it.isNotBlank() }?.let { " $it" } ?: "") +
                (mediaItem.minimumHeight?.let { " ${it}p+" } ?: "")

        fun of(mediaItem: MediaItem, sequence: Long) = QueueEntry(
            id = idOf(mediaItem),
            title = mediaItem.title,
            originalTitle = mediaItem.originalTitle,
            year = mediaItem.year,
            type = mediaItem.type,
            mediaId = mediaItem.id,
            sequence = sequence,
            season = mediaItem.season,
            episode = mediaItem.episode,
            minimumHeight = mediaItem.minimumHeight,
        )
    }
}
