package boat.subtitles

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.stereotype.Component

/** The [subtitle] file boat wrote next to [video] (a path below the library), to be put into it. [problem]: why it couldn't be. */
@Document("subtitle_embeds")
data class SubtitleEmbedRecord(
    /** The path of the subtitle below the library. */
    @Id
    val id: String,
    val video: String,
    val subtitle: String,
    val language: String,
    val queuedAt: Long,
    val problem: String? = null,
)

interface SubtitleEmbedStore {
    fun records(): List<SubtitleEmbedRecord>
    fun save(record: SubtitleEmbedRecord)
    fun delete(id: String)
}

@Component
class MongoSubtitleEmbedStore(private val template: MongoTemplate) : SubtitleEmbedStore {
    override fun records(): List<SubtitleEmbedRecord> = template.findAll(SubtitleEmbedRecord::class.java)

    override fun save(record: SubtitleEmbedRecord) {
        template.save(record)
    }

    override fun delete(id: String) {
        template.findById(id, SubtitleEmbedRecord::class.java)?.let(template::remove)
    }
}
