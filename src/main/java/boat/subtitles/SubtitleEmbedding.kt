package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.core.ShutdownGuard
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Puts the srt files boat wrote next to the videos (downloaded or transcribed) into them ([SubtitleEmbedder]), one after
 * the other in the background, and deletes the file then: players would list the subtitle twice. Only those written
 * since boat does this, not what was in the library before. If it fails the file stays, which players take as well.
 * Only with `SUBTITLE_EMBED=true`, else all of them stay files. The queue is kept in MongoDB
 * and goes on after a restart, whenever boat was stopped: [writing], [SubtitleEmbedRecord.newHash], [ShutdownGuard].
 */
@Service
class SubtitleEmbedding internal constructor(
    private val store: SubtitleEmbedStore,
    private val library: () -> File?,
    private val isEnabled: () -> Boolean,
    private val executor: Executor,
    private val spokenLanguages: SpokenLanguages,
    private val embed: (video: File, subtitle: File, language: String, hearingImpaired: Boolean, note: VideoNote?, beforeSwap: (File) -> Boolean) -> SubtitleEmbedder.Result,
    private val clock: () -> Instant = Instant::now,
    private val guard: ShutdownGuard = ShutdownGuard(),
    private val hash: (File) -> String? = OpenSubtitlesHash::of,
) {
    @Autowired
    constructor(store: SubtitleEmbedStore, settings: BoatSettings, spokenLanguages: SpokenLanguages, guard: ShutdownGuard) : this(
        store,
        { settings.rcloneDir?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory } },
        { settings.subtitleEmbed },
        Executor { Thread.ofVirtual().start(it) },
        spokenLanguages,
        SubtitleEmbedder(tag = { video, language, extension -> settings.transcriptionTagAudio && AudioLanguageTag().write(video, language, extension) })::embed,
        guard = guard,
    )

    private val lock = Any()
    private val records = LinkedHashMap<String, SubtitleEmbedRecord>()
    /** Those which were being written when boat was stopped. */
    private val unconfirmed = HashSet<String>()
    private val running = AtomicBoolean()

    @Volatile
    private var embeddedCount = 0

    init {
        try {
            store.records().sortedBy { it.queuedAt }.forEach { records[it.id] = it }
            records.values.filter { !it.isWritten }.mapTo(unconfirmed) { it.id }
        } catch (e: Exception) {
            logger.warn("the subtitles to be put into their videos can't be read: {}", e.message)
        }
    }

    val embeddedSinceStart: Int get() = embeddedCount
    val waiting: Int get() = synchronized(lock) { records.values.count { it.problem == null } }

    /** Whether a subtitle written for [video] is put into it: what is known of the video is written with it. */
    fun takes(video: String): Boolean = isEnabled() && video.substringAfterLast('.').lowercase() in SubtitleEmbedder.EXTENSIONS

    /** Whether [video] (a path below the library) is about to get a subtitle. */
    fun isWaiting(video: String): Boolean = isEnabled() && synchronized(lock) { records.values.any { it.problem == null && it.video == video } }

    /** Those which couldn't be put into their video, their files are still there. */
    fun failed(): List<SubtitleEmbedRecord> = synchronized(lock) { records.values.filter { it.problem != null } }

    /**
     * Called with a subtitle which was written right before boat was stopped, so who wrote it knows that it is done with it.
     */
    internal val onRecovered: MutableList<(SubtitleEmbedRecord) -> Unit> = CopyOnWriteArrayList()

    private fun record(video: String, subtitle: String, language: String): SubtitleEmbedRecord? {
        if (!takes(video) || !subtitle.endsWith(".srt", ignoreCase = true)) return null
        val folder = video.substringBeforeLast('/', "")
        return SubtitleEmbedRecord(if (folder.isEmpty()) subtitle else "$folder/$subtitle", video, subtitle, language, clock().toEpochMilli())
    }

    /**
     * Writes the file [subtitle] in [language] next to [video] (a path below the library) with [write], which gives null if it
     * can't. It is noted before, so it isn't forgotten if boat is stopped before [written] tells that all is done.
     */
    fun writing(video: String, subtitle: String, language: String, write: () -> File?): File? {
        val record = record(video, subtitle, language)?.takeIf { record -> library()?.let { !File(it, record.id).exists() } == true } ?: return write()
        synchronized(lock) { unconfirmed -= record.id }
        save(record.copy(isWritten = false))
        return write().also { if (it == null) remove(record) }
    }

    /** boat wrote the file [subtitle] in [language] next to [video] (a path below the library), it can be put into it. */
    fun written(video: String, subtitle: String, language: String) {
        save(record(video, subtitle, language) ?: return)
        start()
    }

    /** Tries those again which failed. */
    fun retryFailed() {
        failed().forEach { save(it.copy(problem = null, newHash = null)) }
        start()
    }

    /** Before MongoDB is closed: waits for the video being replaced, a copy which isn't done is dropped. */
    @PreDestroy
    fun terminate() {
        guard.terminate()
    }

    /** Goes on with what is left, e.g. after a restart. */
    @Scheduled(fixedDelay = 10 * 60 * 1000, initialDelay = 3 * 60 * 1000)
    fun start() {
        if (!isEnabled() || waiting == 0 || !running.compareAndSet(false, true)) return
        executor.execute {
            try {
                work()
            } catch (e: Exception) {
                logger.error("putting the subtitles into the videos failed", e)
            } finally {
                running.set(false)
            }
        }
    }

    private fun work() {
        while (isEnabled() && guard.beginJob()) {
            try {
                if (!embedNext()) return
            } finally {
                guard.endJob()
            }
        }
    }

    /** False if there is nothing to do, or not now. */
    private fun embedNext(): Boolean {
        val next = synchronized(lock) { records.values.firstOrNull { it.problem == null && (it.isWritten || it.id in unconfirmed) } } ?: return false
        // not mounted: later
        val root = library()?.takeIf { !it.list().isNullOrEmpty() } ?: return false
        val subtitle = File(root, next.id)
        val named = File(root, next.video)
        val record = if (next.isWritten) next else recover(next, subtitle) ?: return true
        if (isInPlace(record, named)) {
            // boat was stopped after the new video took the place of the old one
            logger.info("{} was put into its video before the restart", record.id)
            if (named != SubtitleEmbedder.target(named) && named.isFile) named.delete()
            spokenLanguages.adopt(SubtitleEmbedder.target(named))
            finish(record, subtitle)
            return true
        }
        val video = SubtitleEmbedder.current(named)
        if (!video.isFile || !subtitle.isFile) {
            File(named.path + VideoReplacement.PART).delete()
            remove(record)
            return true
        }
        if (!isUtf8(subtitle)) {
            save(record.copy(problem = "the subtitle is not UTF-8"))
            return true
        }
        return embed(record, video, subtitle)
    }

    /** The [record] of a subtitle boat was writing when it was stopped, null if it isn't there. */
    private fun recover(record: SubtitleEmbedRecord, subtitle: File): SubtitleEmbedRecord? {
        File(subtitle.path + ".part").delete()
        synchronized(lock) { unconfirmed -= record.id }
        if (!subtitle.isFile) {
            remove(record)
            return null
        }
        // before it is put into the video: its file is gone then, and it would be fetched or transcribed again
        onRecovered.forEach { it(record) }
        return record.copy(isWritten = true).also(::save)
    }

    private fun isInPlace(record: SubtitleEmbedRecord, named: File): Boolean = record.isEmbedded ||
            record.newHash != null && SubtitleEmbedder.target(named).let { video -> video.isFile && runCatching { hash(video) }.getOrNull() == record.newHash }

    private fun embed(record: SubtitleEmbedRecord, video: File, subtitle: File): Boolean {
        var result: SubtitleEmbedder.Result? = null
        var isStep = false
        // from here on until everything is written down boat isn't ended
        val beforeSwap = { newVideo: File ->
            isStep = guard.beginStep()
            if (isStep) save(record.copy(newHash = hash(newVideo)))
            isStep
        }
        try {
            spokenLanguages.replace(video) {
                result = embed(video, subtitle, record.language, ".sdh." in record.subtitle, spokenLanguages.note(video), beforeSwap)
                (result as? SubtitleEmbedder.Result.Embedded)?.video?.also { save(record.copy(isEmbedded = true)) }
            }
        } catch (e: Exception) {
            // e.g. a video whose hash can't be read: the others go on
            logger.warn("putting {} into {} went wrong", subtitle, video, e)
            if (result == null) result = SubtitleEmbedder.Result.Failed("the video can't be read: ${e.message}")
        } finally {
            try {
                (result as? SubtitleEmbedder.Result.Embedded)?.let { finish(record, subtitle) }
            } finally {
                if (isStep) guard.endStep()
            }
        }
        when (val outcome = result) {
            is SubtitleEmbedder.Result.Embedded -> logger.info("{} put into {}", record.subtitle, outcome.video)
            // tried again by [start]
            SubtitleEmbedder.Result.Interrupted -> return false
            is SubtitleEmbedder.Result.Failed -> {
                logger.warn("{} can't be put into its video: {}", record.id, outcome.reason)
                save(record.copy(problem = outcome.reason))
            }
            null -> save(record.copy(problem = "it can't be put into the video"))
        }
        return true
    }

    private fun finish(record: SubtitleEmbedRecord, subtitle: File) {
        if (subtitle.isFile && !subtitle.delete()) logger.warn("{} can't be deleted, it is in the video too", subtitle)
        embeddedCount++
        remove(record)
    }

    private fun isUtf8(file: File): Boolean = runCatching {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(file.readBytes()))
    }.isSuccess

    private fun save(record: SubtitleEmbedRecord) = synchronized(lock) {
        records[record.id] = record
        write { store.save(record) }
    }

    private fun remove(record: SubtitleEmbedRecord) = synchronized(lock) {
        records.remove(record.id)
        write { store.delete(record.id) }
    }

    private fun write(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            logger.warn("the subtitles to be put into their videos can't be written: {}", e.message)
        }
    }

    companion object {
        private val logger by LoggerDelegate()
    }
}
