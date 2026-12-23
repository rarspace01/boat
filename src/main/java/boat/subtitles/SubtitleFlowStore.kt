package boat.subtitles

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.stereotype.Component

/** A run of [SubtitleFlow] which hasn't ended, to go on with it after a restart. [restarts]: how often that was done. */
@Document("subtitle_flow")
data class SubtitleFlowRecord(@Id val id: String = ID, val startedAt: Long, val restarts: Int = 0) {
    companion object {
        const val ID = "run"
    }
}

interface SubtitleFlowStore {
    fun unfinished(): SubtitleFlowRecord?
    fun save(record: SubtitleFlowRecord)
    fun delete()
}

@Component
class MongoSubtitleFlowStore(private val template: MongoTemplate) : SubtitleFlowStore {
    override fun unfinished(): SubtitleFlowRecord? = template.findById(SubtitleFlowRecord.ID, SubtitleFlowRecord::class.java)

    override fun save(record: SubtitleFlowRecord) {
        template.save(record)
    }

    override fun delete() {
        unfinished()?.let(template::remove)
    }
}
