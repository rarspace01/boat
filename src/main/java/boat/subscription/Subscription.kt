package boat.subscription

import boat.media.MediaItem
import boat.media.MediaType
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.mapping.Document
import java.time.Instant

/**
 * A season of a series whose episodes are downloaded as they come out: [SubscriptionProcessor] queues the aired
 * episodes the library doesn't have until the season is complete. The id is the remote media id and the season, a
 * season is subscribed to once.
 */
@Document("subscriptions")
data class Subscription(
    @Id
    val id: String,
    val title: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    /** Like `{tvdb-123}` or `{tmdb-123}`. */
    val mediaId: String,
    val season: Int,
    val createdAt: Instant = Instant.now(),
    /** The last check of the episodes, null before the first one. */
    val lastCheckedAt: Instant? = null,
    /** What the last check found, for the progress page: the episodes TVDB lists of the season, aired, in the library. */
    val episodes: Int? = null,
    val aired: Int? = null,
    val inLibrary: Int? = null,
) {
    fun toMediaItem() = MediaItem(title = title, originalTitle = originalTitle, year = year, type = MediaType.Series, id = mediaId, season = season)

    companion object {
        fun idOf(mediaId: String, season: Int): String = mediaId + " S%02d".format(season)

        /** Null unless [mediaItem] is a season of a series with its remote media id. */
        fun of(mediaItem: MediaItem, now: Instant = Instant.now()): Subscription? {
            val mediaId = mediaItem.id?.takeIf { it.isNotBlank() } ?: return null
            val season = mediaItem.season ?: return null
            if (mediaItem.type != MediaType.Series || mediaItem.episode != null) return null
            return Subscription(
                id = idOf(mediaId, season), title = mediaItem.title, originalTitle = mediaItem.originalTitle,
                year = mediaItem.year, mediaId = mediaId, season = season, createdAt = now,
            )
        }
    }
}
