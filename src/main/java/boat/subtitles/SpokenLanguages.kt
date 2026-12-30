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
 * video renamed since isn't listened to again ([of]), and written into the video itself (with its
 * subtitle or by [write]) if `TRANSCRIPTION_TAG_AUDIO` is true. Whatever boat changes in a video ([replace]) changes the hash
 * the subtitle services know it by, the one of before is kept for them ([original]). What isn't in the database is read
 * from the note in the video.
 */
@Service
class SpokenLanguages internal constructor(
    private val store: SpokenLanguageStore,
    private val executor: Executor,
    private val hash: (File) -> String? = OpenSubtitlesHash::of,
    /** Writes the language and the note into a copy of the video which takes its place, null if there is nothing to write, see [VideoLabeler.label]. */
    private val label: (File, String, VideoNote, (File) -> Boolean) -> SubtitleEmbedder.Result? = { _, _, _, _ -> null },
    private val readNote: (File) -> VideoNote? = { null },
    /** The audio track listened to for the languages wanted, see [AudioTracks.pick]. */
    private val track: (File, List<String>) -> Int = { _, _ -> 0 },
    private val guard: ShutdownGuard = ShutdownGuard(),
) {
    @Autowired
    constructor(store: SpokenLanguageStore, settings: BoatSettings, guard: ShutdownGuard) : this(store, VideoLabeler(), settings, guard)

    private constructor(store: SpokenLanguageStore, labeler: VideoLabeler, settings: BoatSettings, guard: ShutdownGuard) : this(
        store,
        Executor { Thread.ofVirtual().start(it) },
        OpenSubtitlesHash::of,
        { video, language, note, beforeSwap -> if (settings.transcriptionTagAudio) labeler.label(video, language, note, beforeSwap) else null },
        VideoNotes()::read,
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
     * [video] speaks [language] (a two letter code): kept, in the background, the video itself stays as it is until
     * [write]. Only for the first audio track: another one was listened to because it is tagged as one of the languages
     * [wanted]. It is kept for the file it was heard in ([source], null: as it is now), [video] may be another one by now.
     * [then] is told whether it is kept.
     */
    fun heard(video: File, language: String, model: String? = null, wanted: List<String> = emptyList(), source: Original? = null, then: (Boolean) -> Unit = {}) = executor.execute {
        val isKept = try {
            (track(video, wanted) == 0).also { if (it) keep(video, language, model, source) }
        } catch (e: Exception) {
            logger.warn("the language {} of {} can't be kept: {}", language, video, e.message)
            false
        }
        then(isKept)
    }

    internal fun inBackground(block: () -> Unit) = executor.execute(block)

    /**
     * Writes what was [heard] in [video] into it, if its audio has no language. The whole video is copied for it, so not
     * if it is about to get a subtitle: that is written with it. False if boat is ending, then it is to be tried again.
     */
    fun write(video: File): Boolean = synchronized(writing) {
        if (!guard.beginJob()) return false
        var isStep = false
        try {
            val known = hash(video)?.let { records[it] ?: fromNote(video, it) } ?: return true
            val language = known.language ?: return true
            var result: SubtitleEmbedder.Result? = null
            replace(video) {
                result = label(video, language, VideoNote(language, known.model, known.originalHash, known.originalSize)) { copy ->
                    isStep = guard.beginStep()
                    // before it takes the place of the video: a mp4 has no note to know it by
                    if (isStep) hash(copy)?.let { save(known.copy(id = it)) }
                    isStep
                }
                (result as? SubtitleEmbedder.Result.Embedded)?.video
            }
            when (val outcome = result) {
                is SubtitleEmbedder.Result.Embedded -> logger.info("{} tagged as speaking {}", video, language)
                is SubtitleEmbedder.Result.Failed -> logger.warn("the language {} can't be written into {}: {}", language, video, outcome.reason)
                SubtitleEmbedder.Result.Interrupted -> return false
                null -> {}
            }
        } catch (e: Exception) {
            logger.warn("the language of {} can't be written: {}", video, e.message)
        } finally {
            if (isStep) guard.endStep()
            guard.endJob()
        }
        true
    }

    /** Waits for the videos being written when boat ends. */
    @PreDestroy
    fun terminate() {
        if (!guard.terminate()) logger.warn("a video is still being written while boat ends")
    }

    private fun keep(video: File, language: String, model: String?, source: Original?): Unit = synchronized(writing) {
        val current = hash(video)
        val now = current?.let { original(video, it) ?: Original(it, video.length()) }
        val heard = source?.let { file -> records[file.hash]?.let { Original(it.originalHash, it.originalSize) } ?: file }
        if (source != null && heard != null) save(SpokenLanguageRecord(source.hash, language, heard.hash, heard.size, model))
        // also as it is now, if only boat changed it meanwhile; another file may speak another language
        if (current != null && now != null && current != source?.hash && (heard == null || heard.hash == now.hash)) {
            save(SpokenLanguageRecord(current, language, now.hash, now.size, model))
        }
    }

    /** What the note in [video] tells is known from now on: boat was stopped after it wrote the video. */
    fun adopt(video: File): Unit = synchronized(writing) {
        hash(video)?.let { fromNote(video, it) }?.let(::save)
    }

    /**
     * Runs [write], which gives the video as it is now (null if it didn't change), and keeps what is known of [video] for
     * its new hash. One at a time, so two don't write the same video.
     */
    fun replace(video: File, write: () -> File?): Unit = synchronized(writing) {
        val size = video.length()
        val before = hash(video)
        val known = before?.let { records[it] ?: fromNote(video, it) ?: SpokenLanguageRecord(it, null, it, size) }
        val written = write() ?: return
        val after = hash(written)
        if (known != null && after != null && after != before) save(known.copy(id = after))
        onChanged(video, size, written, after)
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

    /** Whether a language is kept for the file with this [hash], without reading any file. */
    fun isKnown(hash: String): Boolean = records[hash]?.language != null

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
