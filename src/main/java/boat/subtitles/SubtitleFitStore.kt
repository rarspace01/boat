package boat.subtitles

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Criteria.where
import org.springframework.data.mongodb.core.query.Query.query
import org.springframework.stereotype.Component

/**
 * A subtitle file of the library ([id], its path below the library) and how well it fits its [video]: waiting to be
 * checked while [queuedAt] is set (the order of the queue), else checked [at] with the [fit] or the [problem] why it
 * couldn't be. The sizes and times of both files tell whether it is still the same subtitle and video.
 */
@Document("subtitle_fits")
data class SubtitleFitRecord(
    @Id
    val id: String,
    val video: String,
    val queuedAt: Long? = null,
    val at: Long? = null,
    /** After moving it by [offsetSeconds] and stretching it by [scale], see [SyncResult.Synced]. */
    val fit: Double? = null,
    val offsetSeconds: Double? = null,
    val scale: Double? = null,
    val problem: String? = null,
    val subtitleSize: Long = 0,
    val subtitleModified: Long = 0,
    val videoSize: Long = 0,
    val videoModified: Long = 0,
)

/** Where [SubtitleFitService] keeps its queue and what it found. */
interface SubtitleFitStore {
    fun records(): List<SubtitleFitRecord>

    /** New or changed records. */
    fun save(records: List<SubtitleFitRecord>)
    fun delete(ids: Collection<String>)
}

/** In MongoDB: a check reads a whole video, so its result isn't something to lose with a restart. */
@Component
class MongoSubtitleFitStore(private val template: MongoTemplate) : SubtitleFitStore {
    override fun records(): List<SubtitleFitRecord> = template.findAll(SubtitleFitRecord::class.java)

    override fun save(records: List<SubtitleFitRecord>) {
        // a folder is queued at once: replaced in bulk, a write for each would take a while (Atlas: 100 a second)
        records.chunked(BULK_SIZE).forEach { chunk ->
            template.remove(query(where("_id").`in`(chunk.map { it.id })), SubtitleFitRecord::class.java)
            template.insert(chunk, SubtitleFitRecord::class.java)
        }
    }

    override fun delete(ids: Collection<String>) {
        ids.chunked(BULK_SIZE).forEach { template.remove(query(where("_id").`in`(it)), SubtitleFitRecord::class.java) }
    }

    private companion object {
        const val BULK_SIZE = 1000
    }
}
