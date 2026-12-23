package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.core.ShutdownGuard
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * The languages the transcription clients heard in the videos ([heard]). They are kept by the hash of the file, so a
 * video renamed since isn't listened to again ([of]), and written into the video itself ([AudioLanguageTag],
 * [VideoNotes]) unless `TRANSCRIPTION_TAG_AUDIO` is false. Whatever boat changes in a video ([replace]) changes the hash
 * the subtitle services know it by, the one of before is kept for them ([original]). What isn't in the database is read
 * from the note in the video.
 */
@Service
class SpokenLanguages internal constructor(
    private val store: SpokenLanguageStore,
    private val executor: Executor,
    /** Writes the language into the video, false if it was left as it is. */
    private val tag: (File, String) -> Boolean,
    private val hash: (File) -> String? = OpenSubtitlesHash::of,
    private val writeNote: (File, VideoNote) -> Boolean = { _, _ -> false },
    private val readNote: (File) -> VideoNote? = { null },
    /** The audio track listened to for the languages wanted, see [AudioTracks.pick]. */
    private val track: (File, List<String>) -> Int = { _, _ -> 0 },
    private val guard: ShutdownGuard = ShutdownGuard(),
) {
    @Autowired
    constructor(store: SpokenLanguageStore, settings: BoatSettings, guard: ShutdownGuard) : this(store, AudioLanguageTag(), VideoNotes(), settings, guard)

    private constructor(store: SpokenLanguageStore, tag: AudioLanguageTag, notes: VideoNotes, settings: BoatSettings, guard: ShutdownGuard) : this(
        store,
        Executor { Thread.ofVirtual().start(it) },
        { video, language -> settings.transcriptionTagAudio && tag.write(video, language) },
        OpenSubtitlesHash::of,
        { video, note -> (settings.transcriptionTagAudio || settings.subtitleEmbed) && notes.write(video, note) },
        notes::read,
        AudioTracks()::pick,
        guard,
    )

    /** The hash and size of a video before boat changed it. */
    data class Original(val hash: String, val size: Long)

    /** Called with a video boat changed: as it was, its size then, as it is now and its hash now. */
    @Volatile
    internal var onChanged: (File, Long, File, String?) -> Unit = { _, _, _, _ -> }

    private val writing = Any()
    private val records = ConcurrentHashMap<String, SpokenLanguageRecord>()

    init {
        try {
            store.records().forEach { records[it.id] = it }
        } catch (e: Exception) {
            logger.warn("the languages of the videos can't be read: {}", e.message)
        }
    }

    /**
     * [video] speaks [language] (a two letter code): kept and written into it, in the background, one video at a time.
     * Only for the first audio track: another one was listened to because it is tagged as one of the languages [wanted].
     * [then] is called once the video is written, or if it can't be; not if boat is ending.
     */
    fun heard(video: File, language: String, model: String? = null, wanted: List<String> = emptyList(), then: () -> Unit = {}) = executor.execute {
        try {
            if (track(video, wanted) == 0 && !keep(video, language, model)) return@execute
        } catch (e: Exception) {
            logger.warn("the language {} of {} can't be kept: {}", language, video, e.message)
        }
        then()
    }

    /** Waits for the videos being written when boat ends. */
    @PreDestroy
    fun terminate() {
        if (!guard.terminate()) logger.warn("a video is still being written while boat ends")
    }

    /** False if nothing was done as boat is ending. */
    private fun keep(video: File, language: String, model: String?): Boolean = synchronized(writing) {
        if (!guard.beginStep()) return false
        try {
            write(video, language, model)
        } finally {
            guard.endStep()
        }
        true
    }

    /** What the note in [video] tells is known from now on: boat was stopped after it wrote the video. */
    fun adopt(video: File): Unit = synchronized(writing) {
        val current = hash(video)
        val known = current?.let { fromNote(video, it) } ?: return
        save(known)
        writeInto(video, known.language)
    }

    private fun write(video: File, language: String, model: String?) {
        val size = video.length()
        val before = hash(video)
        val original = before?.let { original(video, it) ?: Original(it, size) }
        // kept first, so it is known even if the video can't be written
        if (before != null && original != null) save(SpokenLanguageRecord(before, language, original.hash, original.size, model))
        writeInto(video, language)
    }

    /** Writes the [language] and the note into [video], for what of it the video can take. */
    private fun writeInto(video: File, language: String?) {
        val note = note(video)
        replace(video) {
            // first the note: the original hash is in the video then before anything else changes it
            val noted = note != null && writeNote(video, note)
            val tagged = language != null && tag(video, language)
            if (tagged) logger.info("{} tagged as speaking {}", video, language)
            video.takeIf { tagged || noted }
        }
    }

    /**
     * Runs [write], which gives the video as it is now (null if it didn't change), and keeps what is known of [video] for
     * its new hash. One at a time, so two don't write the same video. With [annotate] the new file (e.g. a mkv made of an
     * avi) gets the language and the note, too.
     */
    fun replace(video: File, annotate: Boolean = false, write: () -> File?): Unit = synchronized(writing) {
        val size = video.length()
        val before = hash(video)
        val known = before?.let { records[it] ?: fromNote(video, it) ?: SpokenLanguageRecord(it, null, it, size) }
        val written = write() ?: return
        val after = hash(written)
        if (known != null && after != null && after != before) save(known.copy(id = after))
        onChanged(video, size, written, after)
        if (annotate) writeInto(written, known?.language)
    }

    /** What boat knows of [video], to be written into it. */
    fun note(video: File): VideoNote? {
        val current = hash(video) ?: return null
        val known = records[current] ?: fromNote(video, current) ?: return VideoNote(null, null, current, video.length())
        return VideoNote(known.language, known.model, known.originalHash, known.originalSize)
    }

    private fun fromNote(video: File, current: String): SpokenLanguageRecord? =
        readNote(video)?.let { SpokenLanguageRecord(current, it.language, it.hash, it.size, it.model) }

    private fun save(record: SpokenLanguageRecord) {
        records[record.id] = record
        try {
            store.save(record)
        } catch (e: Exception) {
            logger.warn("the language of a video can't be written: {}", e.message)
        }
    }

    /** The language heard in [video] before, whatever its name was then. Null if it isn't known. [hash] saves reading it. */
    fun of(video: File, hash: String? = null): String? {
        if (records.isEmpty() || !video.isFile) return null
        return (hash ?: runCatching { this.hash(video) }.getOrNull())?.let { records[it]?.language }
    }

    /**
     * The language [video] is known to speak if it is none of [wanted], so listening to it is for nothing. Null as well
     * if another audio track is tagged with one of them.
     */
    fun speaksOther(video: File, wanted: List<String>): String? {
        if (!video.isFile) return null
        val spoken = of(video) ?: readNote(video)?.language ?: return null
        return spoken.takeIf { it !in wanted && track(video, wanted) == 0 }
    }

    /** What [video] with the hash [current] was before boat changed it, null if it didn't. */
    fun original(video: File, current: String): Original? =
        (records[current] ?: fromNote(video, current))?.let { Original(it.originalHash, it.originalSize) }

    companion object {
        private val logger by LoggerDelegate()
    }
}
