package boat.subtitles

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Criteria.where
import org.springframework.data.mongodb.core.query.Query.query
import org.springframework.stereotype.Component

/**
 * A subtitle of the [SubtitleDownloadQueue], one per video ([relativePath]) and [language]: queued while [queuedAt]
 * is set (the order of the queue), else downloaded as [fileName] or [rejected] after syncing. Its id joins both.
 * [fileId] is the one of OpenSubtitles, a subtitle of another [provider] is fetched from its [url].
 */
@Document("subtitle_downloads")
data class SubtitleDownloadRecord(
    @Id
    val id: String,
    val relativePath: String,
    val language: String,
    val fileId: Long?,
    val hearingImpaired: Boolean,
    val sync: Boolean = false,
    val queuedAt: Long? = null,
    val fileName: String? = null,
    val at: Long? = null,
    val fit: Double? = null,
    val rejected: String? = null,
    val provider: String? = null,
    val url: String? = null,
) {
    companion object {
        fun id(relativePath: String, language: String) = "$language:$relativePath"
    }
}

/** When the queue goes on and whether it is stopped, see [SubtitleDownloadQueue]. One document. */
@Document("subtitle_download_state")
data class SubtitleDownloadState(
    @Id
    val id: String = ID,
    val resumeAt: Long? = null,
    val paused: Boolean = false,
    val resetAt: Long? = null,
    /** [resumeAt] is the wait for the daily limit of OpenSubtitles: the subtitles of the other providers go on meanwhile */
    val onlyOpenSubtitlesWaits: Boolean = false,
) {
    companion object {
        const val ID = "state"
    }
}

/** Where the [SubtitleDownloadQueue] keeps its subtitles and its state. */
interface SubtitleDownloadStore {
    fun records(): List<SubtitleDownloadRecord>
    fun state(): SubtitleDownloadState?

    /** New records, at once. */
    fun insert(records: List<SubtitleDownloadRecord>)
    fun save(record: SubtitleDownloadRecord)
    fun delete(ids: Collection<String>)
    fun save(state: SubtitleDownloadState)
}

/**
 * The queue in MongoDB. The page asks the queue about every video listed, so the queue keeps all of it in memory and
 * only writes its changes here: a few a minute while it downloads, one bulk insert when videos are queued (a free
 * Atlas cluster allows 100 operations a second).
 */
@Component
class MongoSubtitleDownloadStore(private val template: MongoTemplate) : SubtitleDownloadStore {
    override fun records(): List<SubtitleDownloadRecord> = template.findAll(SubtitleDownloadRecord::class.java)

    override fun state(): SubtitleDownloadState? = template.findById(SubtitleDownloadState.ID, SubtitleDownloadState::class.java)

    override fun insert(records: List<SubtitleDownloadRecord>) {
        if (records.isNotEmpty()) template.insert(records, SubtitleDownloadRecord::class.java)
    }

    override fun save(record: SubtitleDownloadRecord) {
        template.save(record)
    }

    override fun delete(ids: Collection<String>) {
        if (ids.isNotEmpty()) template.remove(query(where("_id").`in`(ids)), SubtitleDownloadRecord::class.java)
    }

    override fun save(state: SubtitleDownloadState) {
        template.save(state)
    }
}
