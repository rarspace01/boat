package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * The languages the transcription clients heard in the videos ([heard]). They are kept by the hash of the file, so a
 * video renamed since isn't listened to again ([of]), and written into the video itself ([AudioLanguageTag]) unless
 * `TRANSCRIPTION_TAG_AUDIO` is false. That changes the hash the subtitle services know the video by, the one of before
 * is kept for them ([original]).
 */
@Service
class SpokenLanguages internal constructor(
    private val store: SpokenLanguageStore,
    private val executor: Executor,
    private val tag: (File, String) -> Boolean,
    private val hash: (File) -> String? = OpenSubtitlesHash::of,
) {
    @Autowired
    constructor(store: SpokenLanguageStore, settings: BoatSettings) : this(store, AudioLanguageTag(), settings)

    private constructor(store: SpokenLanguageStore, tag: AudioLanguageTag, settings: BoatSettings) : this(
        store,
        Executor { Thread.ofVirtual().start(it) },
        { video, language -> settings.transcriptionTagAudio && tag.write(video, language) },
    )

    /** The hash and size of a video before boat changed it. */
    data class Original(val hash: String, val size: Long)

    private val writing = Any()
    private val records = ConcurrentHashMap<String, SpokenLanguageRecord>()

    init {
        try {
            store.records().forEach { records[it.id] = it }
        } catch (e: Exception) {
            logger.warn("the languages of the videos can't be read: {}", e.message)
        }
    }

    /** [video] speaks [language] (a two letter code): kept and written into it, in the background, one video at a time. */
    fun heard(video: File, language: String) = executor.execute {
        synchronized(writing) {
            try {
                keep(video, language)
            } catch (e: Exception) {
                logger.warn("the language {} of {} can't be kept: {}", language, video, e.message)
            }
        }
    }

    private fun keep(video: File, language: String) {
        val size = video.length()
        val before = hash(video)
        val original = before?.let { original(it) ?: Original(it, size) }
        // kept first, so it is known even if the video can't be written
        if (before != null && original != null) save(SpokenLanguageRecord(before, language, original.hash, original.size))
        if (!tag(video, language)) return
        val after = hash(video)
        if (after != null && original != null && after != before) save(SpokenLanguageRecord(after, language, original.hash, original.size))
        logger.info("{} tagged as speaking {}", video, language)
    }

    private fun save(record: SpokenLanguageRecord) {
        records[record.id] = record
        try {
            store.save(record)
        } catch (e: Exception) {
            logger.warn("the language of a video can't be written: {}", e.message)
        }
    }

    /** The language heard in [video] before, whatever its name was then. Null if it isn't known. */
    fun of(video: File): String? {
        if (records.isEmpty() || !video.isFile) return null
        return runCatching { hash(video) }.getOrNull()?.let { records[it]?.language }
    }

    /** What the video with the hash [current] was before boat changed it, null if it isn't known. */
    fun original(current: String): Original? = records[current]?.let { Original(it.originalHash, it.originalSize) }

    companion object {
        private val logger by LoggerDelegate()
    }
}
