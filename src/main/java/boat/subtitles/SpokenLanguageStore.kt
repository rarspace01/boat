package boat.subtitles

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.stereotype.Component

/**
 * The [language] a transcription client heard in a video, by the hash of the file as it is now ([id],
 * [OpenSubtitlesHash]), so it is still known when the video is renamed. [originalHash] and [originalSize] are those of
 * the file before boat wrote the language into it, which the subtitle services know it by.
 */
@Document("spoken_languages")
data class SpokenLanguageRecord(
    @Id
    val id: String,
    val language: String,
    val originalHash: String,
    val originalSize: Long,
)

/** Where [SpokenLanguages] keeps what was heard. */
interface SpokenLanguageStore {
    fun records(): List<SpokenLanguageRecord>
    fun save(record: SpokenLanguageRecord)
}

@Component
class MongoSpokenLanguageStore(private val template: MongoTemplate) : SpokenLanguageStore {
    override fun records(): List<SpokenLanguageRecord> = template.findAll(SpokenLanguageRecord::class.java)

    override fun save(record: SpokenLanguageRecord) {
        template.save(record)
    }
}
