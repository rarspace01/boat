package boat.subtitles

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Criteria.where
import org.springframework.data.mongodb.core.query.Query.query
import org.springframework.stereotype.Component

/**
 * A video to be transcribed by a faster-whisper client ([TranscriptionService]), one per video ([relativePath]). Its
 * [id] is random, the clients only see that and the url of the video. [state] is one of [TranscriptionState].
 * [languages] are the spoken languages it is transcribed in (two letter codes), a video speaking another one is skipped;
 * empty for those queued before, they take the languages of `SUBTITLE_LANGUAGES`.
 */
@Document("transcriptions")
data class TranscriptionRecord(
    @Id
    val id: String,
    val relativePath: String,
    val queuedAt: Long,
    val state: TranscriptionState = TranscriptionState.QUEUED,
    /** The client working on it, "user/name". */
    val client: String? = null,
    val claimedAt: Long? = null,
    /** How often a client took it. */
    val attempts: Int = 0,
    val error: String? = null,
    /** The subtitle written next to the video. */
    val fileName: String? = null,
    /** The spoken language the client found (for a skipped one: null if it found no speech). */
    val language: String? = null,
    val finishedAt: Long? = null,
    val languages: List<String> = emptyList(),
    /** It misses the subtitle in its own language: if it speaks another one, that is wanted ([SubtitleFlow]). */
    val followSpoken: Boolean = false,
    /** The video speaks another language ([language]) which wasn't looked up yet ([followSpoken]). */
    val isToFollow: Boolean = false,
    /** What was heard, until it is in the video: written with its next subtitle, or by itself if it gets none. */
    val toWrite: HeardLanguage? = null,
    /** The hash ([OpenSubtitlesHash]) and size of the file the client got the sound of: what it hears is kept for that one. */
    val heardHash: String? = null,
    val heardSize: Long? = null,
    /** Queued again because the client wasn't sure of the language: that is done once, see [TranscriptionService.enqueueUnsure]. */
    val isListenedAgain: Boolean = false,
)

/** The [language] a client was sure of, with its whisper [model]. */
data class HeardLanguage(val language: String, val model: String? = null)

/** [SKIPPED]: the video speaks none of the languages wanted (or nothing), it isn't transcribed nor offered again in them. */
enum class TranscriptionState { QUEUED, WORKING, DONE, FAILED, SKIPPED }

/** Where the [TranscriptionService] keeps its videos. */
interface TranscriptionStore {
    fun records(): List<TranscriptionRecord>

    /** New records, at once. */
    fun insert(records: List<TranscriptionRecord>)
    fun save(record: TranscriptionRecord)
    fun delete(ids: Collection<String>)
}

/**
 * The transcriptions in MongoDB. The service keeps all of them in memory (the page asks about every video listed) and
 * only writes the changes: one per video taken, finished or failed, the heartbeats of the clients stay in memory.
 */
@Component
class MongoTranscriptionStore(private val template: MongoTemplate) : TranscriptionStore {
    override fun records(): List<TranscriptionRecord> = template.findAll(TranscriptionRecord::class.java)

    override fun insert(records: List<TranscriptionRecord>) {
        if (records.isNotEmpty()) template.insert(records, TranscriptionRecord::class.java)
    }

    override fun save(record: TranscriptionRecord) {
        template.save(record)
    }

    override fun delete(ids: Collection<String>) {
        if (ids.isNotEmpty()) template.remove(query(where("_id").`in`(ids)), TranscriptionRecord::class.java)
    }
}
