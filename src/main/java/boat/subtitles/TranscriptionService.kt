package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.reencode.MissingSubtitles
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.File
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.ByteBuffer
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.UUID

/**
 * The videos to be transcribed with faster-whisper, for those without a subtitle anywhere. boat doesn't transcribe
 * itself: clients on machines with a faster cpu (or a gpu) take a video each ([claim]), fetch its sound from boat
 * ([video], streamed by [TranscriptionAudio]), send a heartbeat while they work and upload the subtitle when done
 * ([complete]), which is written next to the video as "Video.en.srt" in the language they heard.
 * Several clients work in parallel, each on another video. A video is only transcribed in the languages it was queued
 * for: the client finds the spoken language first and [skip]s a video speaking another one (or nothing).
 *
 * What a client is sure it heard ([SURE_PERCENT]) is kept and written into the video ([SpokenLanguages]): a video known
 * to speak another language, e.g. one renamed since, is skipped without a client.
 *
 * The queue is kept in MongoDB ([TranscriptionStore]), so a restart loses nothing. A client which stops answering
 * (no heartbeat for [LEASE]) loses its video, which is queued again ([requeueAbandoned]), after [MAX_ATTEMPTS] the video
 * counts as failed. One which asks again but not for its video (it was started again) loses it after [FORGOTTEN].
 */
@Service
class TranscriptionService internal constructor(
    private val store: TranscriptionStore,
    private val library: () -> File?,
    private val canExtractAudio: () -> Boolean,
    private val clock: () -> Instant,
    /** The languages of the videos queued without any, those of `SUBTITLE_LANGUAGES`. */
    private val defaultLanguages: () -> List<String> = { listOf("en") },
    /** What was heard in the videos before, null to forget it. */
    private val spokenLanguages: SpokenLanguages? = null,
    /** Called with the video, the subtitle file written next to it and its language. */
    private val onWritten: (String, String, String) -> Unit = { _, _, _ -> },
    /** Writes that file, see [SubtitleEmbedding.writing]. */
    private val writing: (String, String, String, () -> File?) -> File? = { _, _, _, write -> write() },
    /** Whether a video is about to get a subtitle put into it, the language heard is written with that. */
    private val isEmbedding: (String) -> Boolean = { false },
    /** Whether subtitles are put into that video at all. */
    private val takesSubtitles: (String) -> Boolean = { false },
) {
    @Autowired
    constructor(store: TranscriptionStore, settings: BoatSettings, audio: TranscriptionAudio, spokenLanguages: SpokenLanguages, embedding: SubtitleEmbedding) : this(
        store,
        { settings.rcloneDir?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory } },
        { audio.isAvailable },
        Instant::now,
        { settings.subtitleLanguages.mapNotNull(MissingSubtitles::language).distinct() },
        spokenLanguages,
        embedding::written,
        embedding::writing,
        embedding::isWaiting,
        embedding::takes,
    ) {
        embedding.onRecovered += { recovered(it.video, it.subtitle, it.language) }
    }

    /**
     * Called with a video queued with `followSpoken` and the language it speaks, if that is another one than it was
     * queued for. It may be called while the queue is locked and has to return at once, and calls the last argument when it
     * is done with it: if boat is stopped before, it is called again after the restart.
     */
    @Volatile
    internal var onOtherLanguage: (String, String, () -> Unit) -> Unit = { _, _, done -> done() }

    /** Whether a subtitle of a video is still to be downloaded. */
    @Volatile
    internal var isToBeDownloaded: (String) -> Boolean = { false }
    private val isWritingLanguages = AtomicBoolean()

    /** A video taken by a client: the [id] to answer with, the spoken [languages] it is transcribed in. */
    data class Claim(val id: String, val relativePath: String, val languages: List<String>)

    sealed interface Result {
        /** Written next to the video. */
        data class Written(val fileName: String) : Result

        /** The video is not (any more) the client's: it took too long, or the video was cleared. */
        data object NotYours : Result

        /** Nothing to write: no speech, not a subtitle, the video is gone, a subtitle was there already. */
        data class Rejected(val reason: String) : Result

        /** Not written: the video speaks another language than it was queued for. */
        data class Skipped(val reason: String) : Result

        /** Not written yet: the library isn't there, e.g. not mounted yet. The video stays the client's, it asks again. */
        data class Unavailable(val reason: String) : Result
    }

    /** The answer to a client which asks for its video, see [video]. */
    sealed interface Video {
        /** [languages]: those it was queued for, to pick the audio track. */
        data class Found(val file: File, val languages: List<String> = emptyList()) : Video

        /** The video is not (any more) the client's. */
        data object NotYours : Video
        data object Gone : Video

        /** The library isn't there, e.g. not mounted yet: worth asking again. */
        data class Unavailable(val reason: String) : Video
    }

    /** What a client did last, to see which clients are working. */
    data class ClientSeen(val client: String, val at: Instant)

    private val lock = Any()
    private val records = LinkedHashMap<String, TranscriptionRecord>()
    private val byPath = HashMap<String, String>()
    // in memory only, a write per minute and client isn't worth it; after a restart the clients have [LEASE] to answer
    private val heartbeats = HashMap<String, Instant>()
    private val clients = HashMap<String, Instant>()
    /** The videos whose language heard was still to be kept or followed when boat was stopped. */
    private val unfinished = LinkedHashSet<String>()
    /** Since when a client asks without a pause of [CLIENT_PAUSE], to tell one which came back. */
    private val onlineSince = HashMap<String, Instant>()

    init {
        val loaded = try {
            store.records()
        } catch (e: Exception) {
            logger.warn("the transcription queue can't be read: {}", e.message)
            emptyList()
        }
        val now = clock()
        loaded.sortedBy { it.queuedAt }.forEach { record ->
            records[record.id] = record
            byPath[record.relativePath] = record.id
            if (record.state == TranscriptionState.WORKING) heartbeats[record.id] = now
            if (record.isToFollow || record.toWrite != null) unfinished += record.id
        }
    }

    /** Whether videos can be handed out: the library is a local folder (the subtitles are written there) and ffmpeg is there. */
    val isConfigured: Boolean get() = notConfiguredReason == null

    /** Why [isConfigured] is false, null if it isn't. */
    val notConfiguredReason: String?
        get() = when {
            library() == null -> NO_LIBRARY
            // the folder a mount goes to is empty until it is mounted
            library()?.list().isNullOrEmpty() -> EMPTY_LIBRARY
            !canExtractAudio() -> "ffmpeg is not installed"
            else -> null
        }

    /** The video [id] if [client] works on it, for its sound. */
    fun video(id: String, client: String): Video = synchronized(lock) {
        seen(client, clock())
        val record = records[id]?.takeIf { isWorkingOn(id, client) } ?: return Video.NotYours
        heartbeats[id] = clock()
        find(record).also { found ->
            if (found !is Video.Found) return@also
            val hash = runCatching { OpenSubtitlesHash.of(found.file) }.getOrNull()
            if (hash != record.heardHash) update(record.copy(heardHash = hash, heardSize = hash?.let { found.file.length() }))
        }
    }

    /**
     * The video of [record] in the library. If it isn't there, neither may be the library: the mount can come up after
     * boat. Then the folder of the movies or series, the first one of the path, is missing or empty.
     */
    private fun find(record: TranscriptionRecord): Video {
        val root = library() ?: return Video.Unavailable(NO_LIBRARY)
        val video = SubtitleEmbedder.current(File(root, record.relativePath))
        return when {
            video.isFile -> Video.Found(video, wanted(record))
            File(root, record.relativePath.substringBefore('/')).list().isNullOrEmpty() -> Video.Unavailable(EMPTY_LIBRARY)
            else -> Video.Gone
        }
    }

    fun count(state: TranscriptionState): Int = synchronized(lock) { records.values.count { it.state == state } }

    fun working(): List<TranscriptionRecord> = synchronized(lock) { records.values.filter { it.state == TranscriptionState.WORKING } }

    fun failed(): List<TranscriptionRecord> = synchronized(lock) { records.values.filter { it.state == TranscriptionState.FAILED } }

    /** The first [limit] videos waiting, the next one first. */
    fun firstQueued(limit: Int): List<TranscriptionRecord> =
        synchronized(lock) { records.values.filter { it.state == TranscriptionState.QUEUED }.take(limit) }

    /** The last [limit] videos which ended in [state] (done, failed or skipped), the latest first. */
    fun lastFinished(state: TranscriptionState, limit: Int): List<TranscriptionRecord> = synchronized(lock) {
        records.values.filter { it.state == state }.sortedByDescending { it.finishedAt ?: 0 }.take(limit)
    }

    /** How many videos were skipped by their spoken language ("" for no speech or not sure which), the most first. */
    fun skippedLanguages(): List<Pair<String, Int>> = synchronized(lock) {
        records.values.filter { it.state == TranscriptionState.SKIPPED }.groupingBy { it.language.orEmpty() }.eachCount()
            .entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    /** Whether [record] may be queued (again) to be transcribed in [languages]: new, failed or skipped for a language of those. */
    fun canQueue(record: TranscriptionRecord?, languages: List<String>): Boolean = when (record?.state) {
        null, TranscriptionState.FAILED -> true
        TranscriptionState.SKIPPED -> record.language != null && record.language in languages
        else -> false
    }

    /**
     * A client which asked within [LEASE] or still has a video: when it asked last ([lastSeen], null if not since boat
     * started), the videos it [working] on, how many it [transcribed] and how long one took it on average.
     */
    data class ClientWork(
        val client: String,
        val lastSeen: Instant?,
        val working: List<TranscriptionRecord>,
        val transcribed: Int,
        val averagePerVideo: Duration?,
    )

    /** The clients at work, see [ClientWork], by name. */
    fun clientsWork(): List<ClientWork> = synchronized(lock) {
        val since = clock().minus(LEASE)
        val working = records.values.filter { it.state == TranscriptionState.WORKING }.groupBy { it.client.orEmpty() }
        val done = records.values.filter { it.state == TranscriptionState.DONE && it.client != null }.groupBy { it.client!! }
        (clients.filterValues { it >= since }.keys + working.keys).filter { it.isNotEmpty() }.sorted().map { client ->
            val durations = done[client].orEmpty().mapNotNull { record ->
                record.claimedAt?.let { claimed -> record.finishedAt?.minus(claimed) }?.takeIf { it >= 0 }
            }
            ClientWork(
                client, clients[client], working[client].orEmpty(), done[client].orEmpty().size,
                durations.takeIf { it.isNotEmpty() }?.let { Duration.ofMillis(it.average().toLong()) },
            )
        }
    }

    /** The clients which asked within [LEASE], the last first. */
    fun clientsSeen(): List<ClientSeen> = synchronized(lock) {
        val since = clock().minus(LEASE)
        clients.filterValues { it >= since }.map { ClientSeen(it.key, it.value) }.sortedByDescending { it.at }
    }

    fun status(relativePath: String): TranscriptionRecord? = synchronized(lock) { byPath[relativePath]?.let(records::get) }

    /** Whether the video at [relativePath] waits to be transcribed in [language] or is worked on: that subtitle may be on its way. */
    fun isUnderway(relativePath: String, language: String): Boolean = synchronized(lock) {
        val record = status(relativePath) ?: return false
        (record.state == TranscriptionState.QUEUED || record.state == TranscriptionState.WORKING) && language in wanted(record)
    }

    /**
     * Queues the [videos] (paths below the library) to be transcribed if they speak one of [languages] (two letter codes,
     * default `SUBTITLE_LANGUAGES`), those which aren't queued, worked on or done; failed ones again, skipped ones if they
     * speak one of [languages]. One which waits already is transcribed in the new [languages] too. How many were added.
     * [followSpoken]: see [TranscriptionRecord.followSpoken].
     */
    fun enqueue(videos: List<String>, languages: List<String> = defaultLanguages(), followSpoken: Boolean = false): Int = synchronized(lock) {
        val now = clock().toEpochMilli()
        val wanted = languages.mapNotNull(MissingSubtitles::language).distinct()
        val retried = mutableListOf<TranscriptionRecord>()
        val added = mutableListOf<TranscriptionRecord>()
        videos.distinct().forEachIndexed { index, path ->
            val existing = byPath[path]?.let(records::get)
            when {
                existing == null -> added += TranscriptionRecord(UUID.randomUUID().toString(), path, now + index, languages = wanted, followSpoken = followSpoken)
                canQueue(existing, wanted) -> retried += queuedAgain(existing, now + index).copy(languages = wanted, followSpoken = followSpoken)
                existing.state == TranscriptionState.QUEUED && (!wanted(existing).containsAll(wanted) || followSpoken && !existing.followSpoken) ->
                    update(existing.copy(languages = (wanted(existing) + wanted).distinct(), followSpoken = followSpoken || existing.followSpoken))
            }
        }
        write { store.insert(added) }
        retried.forEach { record -> write { store.save(record) } }
        append(added + retried)
        added.size + retried.size
    }

    private fun queuedAgain(record: TranscriptionRecord, at: Long) = record.copy(
        state = TranscriptionState.QUEUED, queuedAt = at, attempts = 0, error = null, client = null,
        language = null, finishedAt = null, isToFollow = false, heardHash = null, heardSize = null,
    )

    private fun append(queued: List<TranscriptionRecord>) = queued.forEach { record ->
        records.remove(record.id)
        records[record.id] = record
        byPath[record.relativePath] = record.id
    }

    /**
     * The videos skipped although the client wasn't sure which language they speak: it said so, or it named one boat
     * didn't keep because it was below [SURE_PERCENT]. Not those without speech, and not those listened to again already.
     */
    fun unsure(): List<TranscriptionRecord> = synchronized(lock) { records.values.filter(::isUnsure) }

    private fun isUnsure(record: TranscriptionRecord): Boolean = when {
        record.state != TranscriptionState.SKIPPED || record.isListenedAgain -> false
        record.language == null -> record.error.orEmpty().startsWith(NOT_SURE)
        // no client took it: skipped because its language is known
        record.attempts == 0 || record.toWrite != null -> false
        else -> record.heardHash?.let { spokenLanguages?.isKnown(it) } != true
    }

    /**
     * Queues the [videos] (see [unsure]) again in the languages they were queued for, unless they have a subtitle in one of them
     * by now or are gone. How many were queued.
     */
    fun enqueueUnsure(videos: List<TranscriptionRecord> = unsure()): Int {
        val root = library() ?: return 0
        val wanting = videos.filter { record ->
            val video = SubtitleEmbedder.current(File(root, record.relativePath))
            video.isFile && wanted(record).none { SubtitleDownloadService.existing(video, it) != null }
        }
        return synchronized(lock) {
            val now = clock().toEpochMilli()
            // as they are now, one may have been queued meanwhile
            val queued = wanting.mapNotNull { records[it.id] }.filter(::isUnsure)
                .mapIndexed { index, record -> queuedAgain(record, now + index).copy(isListenedAgain = true) }
            queued.forEach { record -> write { store.save(record) } }
            append(queued)
            queued.size
        }
    }

    /**
     * Those of [rejected] (videos with the languages of the subtitles which didn't fit them) which weren't given to the
     * transcription in these languages yet. The failed ones are left to [retryFailed].
     */
    fun untried(rejected: Map<String, List<String>>): Map<String, List<String>> = synchronized(lock) {
        rejected.filter { (path, languages) -> status(path).let { it?.state != TranscriptionState.FAILED && canQueue(it, languages) } }
    }

    /**
     * Queues the [rejected] videos (see [untried]) in the languages of the subtitles which didn't fit, unless they have
     * a subtitle in that language by now or are gone. How many were added.
     */
    fun enqueueRejected(rejected: Map<String, List<String>>): Int {
        val root = library() ?: return 0
        return rejected.mapValues { (path, languages) ->
            val video = File(root, path)
            if (video.isFile) languages.filter { SubtitleDownloadService.existing(video, it) == null } else emptyList()
        }.filterValues { it.isNotEmpty() }.entries.groupBy({ it.value }, { it.key })
            .entries.sumOf { (languages, videos) -> enqueue(videos, languages, followSpoken = true) }
    }

    /** Queues the failed videos again, in the languages they were queued for. */
    fun retryFailed(): Int = failed().groupBy { wanted(it) to it.followSpoken }.entries
        .sumOf { (key, records) -> enqueue(records.map { it.relativePath }, key.first, key.second) }

    /** The spoken languages [record] is transcribed in. */
    private fun wanted(record: TranscriptionRecord): List<String> = record.languages.ifEmpty { defaultLanguages() }

    /** Removes the videos which wait or failed, those worked on are finished, the done ones are kept (they aren't asked again). */
    fun clear(): Int = synchronized(lock) {
        val removed = records.values.filter { it.state == TranscriptionState.QUEUED || it.state == TranscriptionState.FAILED }
        write { store.delete(removed.map { it.id }) }
        removed.forEach { records.remove(it.id); byPath.remove(it.relativePath) }
        removed.size
    }

    /**
     * The next video for [client], the oldest waiting one or one whose client stopped answering. Null if there is none,
     * or videos can't be handed out ([isConfigured]).
     */
    fun claim(client: String): Claim? = synchronized(lock) {
        val now = clock()
        seen(client, now)
        if (!isConfigured) return null
        expireLeases(now)
        val next = nextToListenTo() ?: return null
        val claimed = next.copy(state = TranscriptionState.WORKING, client = client, claimedAt = now.toEpochMilli(), attempts = next.attempts + 1)
        update(claimed)
        heartbeats[claimed.id] = now
        logger.info("transcription of {} taken by {}", claimed.relativePath, client)
        Claim(claimed.id, claimed.relativePath, wanted(claimed))
    }

    /** The first video waiting, those known to speak another language than they were queued for are skipped. */
    private fun nextToListenTo(): TranscriptionRecord? {
        while (true) {
            val next = records.values.firstOrNull { it.state == TranscriptionState.QUEUED } ?: return null
            val spoken = library()?.let { spokenLanguages?.speaksOther(File(it, next.relativePath), wanted(next)) } ?: return next
            logger.info("transcription of {} skipped, it is known to speak {}", next.relativePath, spoken)
            finishHeard(skippedRecord(next, spoken, skipReason(next, spoken)), null)
        }
    }

    /**
     * What was heard if the client is sure of it ([probability], null from a client which doesn't tell it): a wrong
     * language in the file would be worse than none.
     */
    private fun sure(language: String, probability: Double?, model: String?) =
        HeardLanguage(language, VideoNote.model(model)).takeIf { probability != null && probability * 100 >= SURE_PERCENT }

    /**
     * Finishes [record], whose language was [heard] (null: not surely): that is noted with it first, so a restart doesn't
     * lose it. [then] is called once the language is known of the video, a subtitle put into it takes it along.
     */
    private fun finishHeard(record: TranscriptionRecord, heard: HeardLanguage?, then: () -> Unit = {}) {
        val finished = record.copy(isToFollow = record.followSpoken && record.state == TranscriptionState.SKIPPED, toWrite = heard ?: record.toWrite)
        finish(finished)
        workOff(finished, then)
    }

    private fun change(id: String, change: (TranscriptionRecord) -> TranscriptionRecord) = synchronized(lock) {
        records[id]?.let { record -> change(record).takeIf { it != record }?.let(::update) } ?: Unit
    }

    /** Keeps the language of [record] and follows it, see [writeLanguages] for the rest. */
    private fun workOff(record: TranscriptionRecord, then: () -> Unit = {}) {
        val next = {
            then()
            val language = record.language
            if (record.isToFollow && language != null) onOtherLanguage(record.relativePath, language) { change(record.id) { it.copy(isToFollow = false) } }
        }
        val heard = record.toWrite ?: return next()
        val video = (find(record) as? Video.Found)?.file
        if (video == null || spokenLanguages == null) return next()
        val source = record.heardHash?.let { hash -> record.heardSize?.let { SpokenLanguages.Original(hash, it) } }
        spokenLanguages.heard(video, heard.language, heard.model, wanted(record), source) { isKept ->
            if (!isKept) forget(record.id, heard)
            next()
        }
    }

    private fun forget(id: String, heard: HeardLanguage) = change(id) { if (it.toWrite == heard) it.copy(toWrite = null) else it }

    /**
     * Writes the languages heard into the videos which get no subtitle: the whole video is copied for it, so the others
     * wait for theirs, it is written with that.
     */
    @Scheduled(fixedDelay = 10 * 60 * 1000, initialDelay = 5 * 60 * 1000)
    fun writeLanguages() {
        val languages = spokenLanguages ?: return
        val isAny = synchronized(lock) { records.values.any { it.toWrite != null } }
        if (!isAny || !isWritingLanguages.compareAndSet(false, true)) return
        languages.inBackground {
            try {
                val waiting = synchronized(lock) { records.values.filter { it.toWrite != null && it.id !in unfinished }.map { it.id } }
                for (id in waiting) {
                    val (record, found) = synchronized(lock) { records[id]?.let { it to find(it) } } ?: continue
                    val heard = record.toWrite ?: continue
                    if (found is Video.Unavailable) break
                    if (isAboutToGetSubtitle(record)) continue
                    if (found is Video.Found && !languages.write(found.file)) break
                    forget(id, heard)
                }
            } catch (e: Exception) {
                logger.error("the languages heard can't be written into the videos", e)
            } finally {
                isWritingLanguages.set(false)
            }
        }
    }

    private fun isAboutToGetSubtitle(record: TranscriptionRecord): Boolean = takesSubtitles(record.relativePath) &&
            (record.state == TranscriptionState.QUEUED || record.state == TranscriptionState.WORKING || record.isToFollow ||
                    isEmbedding(record.relativePath) || isToBeDownloaded(record.relativePath))

    /** What was heard before a restart but not worked off, once the library is there. */
    @Scheduled(fixedDelay = 10 * 60 * 1000, initialDelay = 2 * 60 * 1000)
    fun workOffUnfinished(): Unit = synchronized(lock) {
        unfinished.toList().forEach { id ->
            val record = records[id]
            if (record != null && find(record) is Video.Unavailable) return
            unfinished -= id
            record?.let(::workOff)
        }
    }

    /** The subtitle was written before a restart, but the video still counts as being transcribed. */
    internal fun recovered(relativePath: String, fileName: String, language: String): Unit = synchronized(lock) {
        val record = status(relativePath)?.takeIf {
            (it.state == TranscriptionState.WORKING || it.state == TranscriptionState.QUEUED && it.attempts > 0) && language in wanted(it)
        } ?: return
        finish(record.copy(state = TranscriptionState.DONE, fileName = fileName, language = language, error = null, finishedAt = clock().toEpochMilli()))
    }

    /**
     * How many videos wait for a client, those of silent clients included, none if they can't be handed out
     * ([isConfigured]). Takes none, for a client which starts its gpu only when there is something to do.
     */
    fun waiting(): Int = synchronized(lock) {
        if (!isConfigured) return 0
        expireLeases(clock())
        count(TranscriptionState.QUEUED)
    }

    /** The video [id] is still worked on by [client]. False if it isn't its any more: it should stop. */
    fun heartbeat(id: String, client: String): Boolean = synchronized(lock) {
        val now = clock()
        seen(client, now)
        if (!isWorkingOn(id, client)) return false
        heartbeats[id] = now
        true
    }

    /** [client] gives up on [id], it is queued again unless it was tried [MAX_ATTEMPTS] times. */
    fun fail(id: String, client: String, error: String): Boolean = synchronized(lock) {
        seen(client, clock())
        val record = records[id]?.takeIf { isWorkingOn(id, client) } ?: return false
        val reason = error.take(MAX_ERROR_LENGTH)
        logger.info("transcription of {} failed at {}: {}", record.relativePath, client, reason)
        finish(if (record.attempts >= MAX_ATTEMPTS) failedRecord(record, reason) else record.copy(state = TranscriptionState.QUEUED, client = null, error = reason))
        true
    }

    /**
     * [client] found that [id] speaks [language], not one it was queued for: it isn't transcribed, nor offered again
     * unless it is queued in that language. Null [language]: no speech, or the client isn't sure which ([reason]), it
     * isn't offered again at all. [probability]: how sure the client is, 0 to 1, [model]: the whisper model it uses.
     */
    fun skip(id: String, client: String, language: String?, reason: String? = null, probability: Double? = null, model: String? = null): Boolean = synchronized(lock) {
        seen(client, clock())
        val record = records[id]?.takeIf { isWorkingOn(id, client) } ?: return false
        val spoken = MissingSubtitles.language(language)
        val why = reason?.trim()?.ifEmpty { null }?.take(MAX_ERROR_LENGTH) ?: skipReason(record, spoken)
        logger.info("transcription of {} skipped by {}: {}", record.relativePath, client, why)
        val skipped = skippedRecord(record, spoken, why)
        if (spoken == null) finish(skipped) else finishHeard(skipped, sure(spoken, probability, model))
        true
    }

    /** The video [id] of [client] can't be transcribed ([NO_AUDIO], [GONE]): it failed at once, another try wouldn't help. */
    fun failForGood(id: String, client: String, reason: String): Boolean = synchronized(lock) {
        val record = records[id]?.takeIf { isWorkingOn(id, client) } ?: return false
        logger.info("transcription of {} failed: {}", record.relativePath, reason)
        finish(failedRecord(record, reason))
        true
    }

    private fun skipReason(record: TranscriptionRecord, spoken: String?): String {
        val wanted = wanted(record).joinToString(", ") { MissingSubtitles.languageName(it) }
        return if (spoken == null) "no speech found" else "speaks ${MissingSubtitles.languageName(spoken)}, not $wanted"
    }

    private fun skippedRecord(record: TranscriptionRecord, spoken: String?, reason: String) = record.copy(
        state = TranscriptionState.SKIPPED, language = spoken, error = reason, client = null, finishedAt = clock().toEpochMilli(),
    )

    /**
     * The subtitle [srt] of [id] from [client], heard in [language]: written next to the video as "Video.en.srt", an
     * existing subtitle in that language is never replaced. [probability]: how sure the client is of the language, 0 to 1.
     */
    fun complete(id: String, client: String, srt: ByteArray, language: String?, probability: Double? = null, model: String? = null): Result = synchronized(lock) {
        seen(client, clock())
        val record = records[id]?.takeIf { isWorkingOn(id, client) } ?: return Result.NotYours
        // a client which doesn't know the languages (an older one) transcribes whatever it hears
        MissingSubtitles.language(language)?.takeIf { it !in wanted(record) }?.let { spoken ->
            val reason = skipReason(record, spoken)
            finishHeard(skippedRecord(record, spoken, reason), sure(spoken, probability, model))
            return Result.Skipped(reason)
        }
        fun rejected(reason: String): Result {
            finish(failedRecord(record, reason))
            return Result.Rejected(reason)
        }
        rejection(srt, language)?.let { return rejected(it) }
        val code = MissingSubtitles.language(language)!!
        val video = when (val found = find(record)) {
            is Video.Found -> found.file
            is Video.Unavailable -> {
                // the client keeps the transcript and the video, it isn't lost while the library is being mounted
                logger.warn("the transcription of {} by {} has to wait: {}", record.relativePath, client, found.reason)
                heartbeats[id] = clock()
                return Result.Unavailable(found.reason)
            }
            Video.Gone, Video.NotYours -> return rejected(GONE)
        }
        // the very same one: boat was stopped after it wrote it, and the client sends it again
        val before = SubtitleDownloadService.existing(video, code)
        if (before != null && !runCatching { before.readBytes().contentEquals(srt) }.getOrDefault(false)) return rejected("${before.name} is there already")
        val target = File(video.parentFile, "${video.nameWithoutExtension}.$code.srt")
        val written = before ?: writing(record.relativePath, target.name, code) { SubtitleDownloadService.write(srt, target) }
            ?: return rejected("the subtitle can't be written next to the video")
        finishHeard(
            record.copy(state = TranscriptionState.DONE, fileName = written.name, language = code, error = null, finishedAt = clock().toEpochMilli()),
            sure(code, probability, model),
        ) { onWritten(record.relativePath, written.name, code) }
        logger.info("transcription of {} written as {} by {}", record.relativePath, written.name, client)
        Result.Written(written.name)
    }

    /** Why [srt] is no subtitle to be written, null if it is one. */
    private fun rejection(srt: ByteArray, language: String?): String? {
        MissingSubtitles.language(language) ?: return "unknown language [${language?.take(10)}]"
        val text = utf8(srt) ?: return "the subtitle is not UTF-8"
        if (!text.contains("-->")) return "no speech in the transcript"
        return null
    }

    private fun isWorkingOn(id: String, client: String): Boolean {
        val record = records[id] ?: return false
        return record.state == TranscriptionState.WORKING && record.client == client
    }

    /** Queues the videos of silent clients again on its own, not only once another client asks for one. */
    @Scheduled(fixedDelay = 60 * 1000, initialDelay = 60 * 1000)
    fun requeueAbandoned() = synchronized(lock) { expireLeases(clock()) }

    /** The videos whose client didn't answer within [LEASE] go back to the queue, or fail after [MAX_ATTEMPTS]. */
    private fun expireLeases(now: Instant) {
        val expired = records.values.filter { record ->
            record.state == TranscriptionState.WORKING &&
                    ((heartbeats[record.id] ?: Instant.EPOCH) < now.minus(LEASE) || isForgotten(record))
        }
        expired.forEach { record ->
            logger.info("transcription of {} given up: {} stopped answering", record.relativePath, record.client)
            val reason = "${record.client} stopped answering"
            finish(if (record.attempts >= MAX_ATTEMPTS) failedRecord(record, reason) else record.copy(state = TranscriptionState.QUEUED, client = null, error = reason))
        }
    }

    /**
     * Whether the client of [record] is there but sent no heartbeat for it in [FORGOTTEN]: it crashed or was stopped and
     * started again under its name, and knows nothing of the video. One which was only cut off gets that time to send it.
     */
    private fun isForgotten(record: TranscriptionRecord): Boolean {
        val lastSeen = clients[record.client] ?: return false
        val expectedSince = listOfNotNull(heartbeats[record.id], onlineSince[record.client]).maxOrNull() ?: return false
        return Duration.between(expectedSince, lastSeen) > FORGOTTEN
    }

    private fun seen(client: String, now: Instant) {
        val before = clients.put(client, now)
        if (before == null || Duration.between(before, now) > CLIENT_PAUSE) onlineSince[client] = now
    }

    private fun failedRecord(record: TranscriptionRecord, reason: String) =
        record.copy(state = TranscriptionState.FAILED, error = reason, finishedAt = clock().toEpochMilli())

    private fun finish(record: TranscriptionRecord) {
        heartbeats.remove(record.id)
        update(record)
    }

    private fun update(record: TranscriptionRecord) {
        write { store.save(record) }
        records[record.id] = record
    }

    /** A failed write is logged, the queue goes on in memory (and is written with the next change of that video). */
    private fun write(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            logger.warn("the transcription queue can't be written: {}", e.message)
        }
    }

    companion object {
        private val logger by LoggerDelegate()

        /** How long a client may be silent before its video goes to the next one, the clients send a heartbeat every minute. */
        val LEASE: Duration = Duration.ofMinutes(10)
        /** How long a client may ask for other videos without a heartbeat for this one: three of them are missing then. */
        private val FORGOTTEN: Duration = Duration.ofMinutes(3)
        /** A client asks at least every minute (a heartbeat, or for a video), after this pause it was gone. */
        private val CLIENT_PAUSE: Duration = Duration.ofMinutes(2)
        const val MAX_ATTEMPTS = 3
        /** How sure (percent) a client has to be of a language for it to be kept and written into the video. */
        const val SURE_PERCENT = 80
        /** An hour of speech is about 100 KiB of subtitle, 5 MiB is far more than any video. */
        const val MAX_SUBTITLE_BYTES = 5 * 1024 * 1024
        private const val MAX_ERROR_LENGTH = 300
        const val NO_AUDIO = "the video has no audio track"
        const val GONE = "the video is gone"
        /** How the reason of a client starts which isn't sure of the language (`choose_language` in transcriber.py). */
        private const val NOT_SURE = "not sure which language"
        private const val NO_LIBRARY = "RCLONEDIR is not a local folder"
        private const val EMPTY_LIBRARY = "the library is empty, it may not be mounted yet"

        private fun utf8(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            null
        }
    }
}
