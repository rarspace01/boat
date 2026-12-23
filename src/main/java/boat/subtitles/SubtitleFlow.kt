package boat.subtitles

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.core.Workers
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.reencode.AnalysedFile
import boat.reencode.MissingSubtitles
import boat.reencode.ReencodeAnalysisService
import boat.releases.TorrentType
import boat.rename.SubtitleLanguageDetector
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

/**
 * Adds the missing subtitles: every movie and episode shall have one in its own language, the one the title was made in
 * (TMDB, TVDB; English if they don't know it). One run
 * 1. reads the videos ([ReencodeAnalysisService]), names the srt files without a language by their text and asks for the original language of their titles,
 * 2. looks those without a subtitle in it up by their hash and id ([SubtitleLookupService]),
 * 3. queues what was found to be downloaded, found by id to be synced ([SubtitleDownloadService]), and
 * 4. queues the others to be transcribed ([TranscriptionService]), as is later a video whose subtitle didn't fit.
 *
 * What is queued to be downloaded already stays and comes first, the new ones are put behind it. Everything asked for
 * comes from the caches if they have it: the streams of the videos, the languages of the titles and the lookups.
 *
 * A file may speak another language than its title was made in (a dub), which only a transcription client finds out.
 * Then that language counts: it is looked up in it and downloaded or transcribed ([follow]). A video whose lookup got no
 * answer is left to the next run, it isn't transcribed for nothing.
 */
@Service
class SubtitleFlow internal constructor(
    private val analysis: ReencodeAnalysisService,
    private val lookups: SubtitleLookupService,
    private val downloads: SubtitleDownloadService,
    private val transcriptions: TranscriptionService,
    private val spokenLanguages: SpokenLanguages,
    private val originalLanguage: (String, MediaType) -> String?,
    private val library: () -> File?,
    private val executor: Executor,
    /** For the requests to TMDB and TVDB, one per title. */
    private val requests: Executor,
    private val pause: () -> Unit = { Thread.sleep(500) },
) {
    @Autowired
    constructor(
        analysis: ReencodeAnalysisService, lookups: SubtitleLookupService, downloads: SubtitleDownloadService, transcriptions: TranscriptionService,
        spokenLanguages: SpokenLanguages, media: MediaProxyService, settings: BoatSettings, workers: Workers,
    ) : this(
        analysis, lookups, downloads, transcriptions, spokenLanguages, media::originalLanguageOf,
        { settings.rcloneDir?.let(::File)?.takeIf { it.isAbsolute && it.isDirectory } },
        Executor { Thread.ofVirtual().start(it) },
        workers.mediaLookups,
    )

    init {
        transcriptions.onOtherLanguage = { relativePath, spoken -> executor.execute { follow(relativePath, spoken) } }
    }

    enum class Step(val text: String) {
        READING("reading the videos"), SUBTITLES("reading the subtitles without a language"), LANGUAGES("asking for the original languages"), LOOKING_UP("looking the subtitles up"), QUEUING("queuing")
    }

    /**
     * What a run found: of [videos] so many are [missing] a subtitle in their language ([languages]: how many in
     * which); [downloading] and [transcribing] were queued, [underway] were already, [unanswered] weren't looked up,
     * [without] can't get one (no speech, or it was written and is gone). [unknownTitles] took English.
     * [named] srt files got the language of their text into their name.
     */
    data class Outcome(
        val videos: Int, val missing: Int, val languages: Map<String, Int>, val downloading: Int, val transcribing: Int,
        val underway: Int, val unanswered: Int, val without: Int, val unknownTitles: Int, val named: Int = 0,
    )

    sealed interface State {
        data object Idle : State
        class Running(val since: Instant) : State {
            @Volatile
            var step = Step.READING
                internal set

            @Volatile
            var stopRequested = false
                internal set
        }

        class Done(val finishedAt: Instant, val outcome: Outcome) : State
        class Failed(val reason: String) : State
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /** The subtitles queued to be downloaded, by a run or by the admin. */
    val queuedDownloads: Int get() = downloads.queued

    private class Ended(reason: String) : Exception(reason, null, false, false)

    /** Starts a run, false if one is running or the library is no local folder. */
    @Synchronized
    fun start(): Boolean {
        val root = library() ?: return false
        if (state is State.Running) return false
        val running = State.Running(Instant.now())
        currentState = running
        executor.execute {
            currentState = try {
                State.Done(Instant.now(), run(root, running).also { logger.info("missing subtitles: {}", it) })
            } catch (e: Ended) {
                logger.info("missing subtitles: {}", e.message)
                State.Failed(e.message!!)
            } catch (e: Exception) {
                logger.error("adding the missing subtitles failed", e)
                State.Failed("it failed: ${e.message}")
            }
        }
        return true
    }

    /** Stops the run, what is queued already goes on. */
    fun stop() {
        val running = state as? State.Running ?: return
        running.stopRequested = true
        when (running.step) {
            Step.READING -> analysis.stop()
            Step.LOOKING_UP -> lookups.stop()
            else -> {}
        }
    }

    private fun waitWhile(running: State.Running, condition: () -> Boolean) {
        while (condition()) pause()
        if (running.stopRequested) throw Ended("stopped")
    }

    private fun run(root: File, running: State.Running): Outcome {
        val analysed = read(root, running)
        running.step = Step.SUBTITLES
        val (subtitleFiles, named) = nameByText(root, analysed, running)
        running.step = Step.LANGUAGES
        val files = analysed.files.filter { it.streams != null && it.streams.audio.isNotEmpty() }
        val originals = originalLanguages(files.map { it.relativePath })
        if (running.stopRequested) throw Ended("stopped")
        val subtitles = MissingSubtitles.videos(files, subtitleFiles).associateBy { it.relativePath }
        fun lacks(path: String, language: String) = subtitles[path]?.let { MissingSubtitles.lacks(it, language) } == true
        // what was heard counts more than the original language, it is only asked for the videos which miss that one
        val missing = files.map { it.relativePath }.mapNotNull { path ->
            val original = originalOf(path, originals) ?: DEFAULT_LANGUAGE
            if (!lacks(path, original)) return@mapNotNull null
            val language = heardIn(root, path) ?: original
            if (lacks(path, language)) path to language else null
        }.toMap()

        val queuedDownloads = downloads.queuedLanguages()
        val underway = missing.filter { (path, language) -> names(path).any { language in queuedDownloads[it].orEmpty() || isTranscribing(it) } }
        val without = missing.filter { (path, language) -> path !in underway && isHopeless(path, language) }
        val open = missing - underway.keys - without.keys
        running.step = Step.LOOKING_UP
        if (open.isNotEmpty() && lookups.isConfigured) {
            // the admin may have started one
            waitWhile(running) { lookups.state is SubtitleLookupService.State.Running }
            lookups.lookup(root, open.mapValues { listOf(it.value) })
            waitWhile(running) { lookups.state is SubtitleLookupService.State.Running }
        }
        running.step = Step.QUEUING
        val (answered, unanswered) = open.entries.partition { (path, language) -> !lookups.isConfigured || matches(root, path, language) != null }
        val queued = answered.groupBy({ it.value }, { it.key }).map { (language, paths) -> queue(root, paths, language) }
        return Outcome(
            videos = files.size, missing = missing.size, languages = missing.values.groupingBy { it }.eachCount(),
            downloading = queued.sumOf { it.first }, transcribing = queued.sumOf { it.second }, underway = underway.size,
            unanswered = unanswered.size, without = without.size, unknownTitles = missing.keys.count { originalOf(it, originals) == null }, named = named,
        )
    }

    /** The videos of the whole library, read now. */
    private fun read(root: File, running: State.Running): ReencodeAnalysisService.State.Analysed {
        // another page may have started it, for a part of the library
        do waitWhile(running) { analysis.state is ReencodeAnalysisService.State.Running }
        while (!analysis.analyse(root, includeMovies = true))
        waitWhile(running) { analysis.state is ReencodeAnalysisService.State.Running }
        return when (val state = analysis.state) {
            is ReencodeAnalysisService.State.Analysed -> state.takeIf { !it.stopped } ?: throw Ended("reading the videos was stopped")
            is ReencodeAnalysisService.State.Failed -> throw Ended(state.message)
            else -> throw Ended("the videos couldn't be read")
        }
    }

    /**
     * The subtitle files with the language in the name for the srt files whose text tells it, and how many were renamed.
     * One whose text isn't clear, or whose new name is taken, keeps its name.
     */
    private fun nameByText(root: File, analysed: ReencodeAnalysisService.State.Analysed, running: State.Running): Pair<List<String>, Int> {
        val unnamed = MissingSubtitles.withoutLanguage(analysed.files, analysed.subtitleFiles)
        var renamed = 0
        val paths = analysed.subtitleFiles.map { path ->
            if (running.stopRequested) throw Ended("stopped")
            val named = unnamed[path]?.let { name -> SubtitleLanguageDetector.detect(File(root, path))?.let(name) } ?: return@map path
            try {
                // fails if there is a file of that name
                Files.move(File(root, path).toPath(), File(root, named).toPath())
                renamed++
                logger.info("{} renamed to {}, the language of its text", path, named.substringAfterLast('/'))
            } catch (e: Exception) {
                logger.info("{} can't be renamed to {}: {}", path, named.substringAfterLast('/'), e.toString())
            }
            // its language is known even so
            named
        }
        return paths to renamed
    }

    /** The original languages of the titles of [paths] by their id and type, all asked for at the same time. */
    private fun originalLanguages(paths: List<String>): Map<Pair<String, MediaType>, String> {
        val titles = paths.mapNotNull(::title).distinct()
        val languages = titles.map { title -> CompletableFuture.supplyAsync({ title to originalLanguage(title.first, title.second) }, requests) }
            .map { it.join() }.mapNotNull { (title, language) -> language?.let { title to it } }.toMap()
        // not a title without a language, but nobody who could tell: English would be wrong for all others
        if (languages.isEmpty() && titles.size >= TITLES_TO_TELL) throw Ended("neither TMDB nor TVDB told the original language of any title, check TMDB_APIKEY and TVDB_APIKEY")
        return languages
    }

    private fun title(path: String): Pair<String, MediaType>? =
        SubtitleQueries.titleId(path)?.let { it to if (path.startsWith(TorrentType.MOVIES.type + "/")) MediaType.Movie else MediaType.Series }

    private fun originalOf(path: String, originals: Map<Pair<String, MediaType>, String>): String? = title(path)?.let(originals::get)

    /** The language a client heard in the video, if one listened to it. */
    private fun heardIn(root: File, path: String): String? =
        transcriptions.status(path)?.takeIf { it.state == TranscriptionState.SKIPPED }?.language ?: File(root, path).let { spokenLanguages.of(it, lookups.knownHash(path, it)) }

    /** The names the video at [path] may be queued by: a mkv may have been an avi. */
    private fun names(path: String): List<String> = if (path.endsWith(".mkv")) listOf(path, path.removeSuffix("mkv") + "avi") else listOf(path)

    private fun isTranscribing(path: String) =
        transcriptions.status(path)?.state.let { it == TranscriptionState.QUEUED || it == TranscriptionState.WORKING }

    /** No client heard speech in it, or its subtitle was written already and isn't there (deleted by someone). */
    private fun isHopeless(path: String, language: String): Boolean {
        val record = transcriptions.status(path)
        return record?.state == TranscriptionState.DONE || record?.state == TranscriptionState.SKIPPED && record.language == null ||
                downloads.downloaded(path).any { it.language == language && it.rejected == null }
    }

    /** The subtitles found in [language], null if it wasn't looked up. */
    private fun matches(root: File, path: String, language: String): List<SubtitleMatch>? =
        lookups.result(path, File(root, path).length())?.takeIf { language in it.languages }?.matches?.filter { it.language == language }

    /** Queues the videos at [paths] to be downloaded or else transcribed in [language], how many of each. */
    private fun queue(root: File, paths: List<String>, language: String): Pair<Int, Int> {
        val (found, others) = paths.partition { path ->
            // in a language whose subtitle didn't fit nothing is downloaded anymore
            downloads.downloaded(path).none { it.language == language } && matches(root, path, language).orEmpty()
                .any { !it.foreignPartsOnly && downloads.canFetch(it) && (it.hashMatch || downloads.canSync) }
        }
        val downloading = if (found.isEmpty()) 0 else downloads.enqueue(found, listOf(language), byId = true)
        val transcribing = if (others.isEmpty()) 0 else transcriptions.enqueue(others, listOf(language), followSpoken = true)
        return downloading to transcribing
    }

    /** The video at [relativePath] speaks [spoken], not the language it was to be transcribed in: a subtitle in that is wanted. */
    private fun follow(relativePath: String, spoken: String) {
        try {
            val root = library() ?: return
            val video = File(root, relativePath)
            if (!video.isFile || SubtitleDownloadService.existing(video, spoken) != null || hasTrack(root, relativePath, spoken)) return
            lookups.lookupNow(root, relativePath, listOf(spoken))
            val (downloading, _) = queue(root, listOf(relativePath), spoken)
            logger.info("{} speaks {}, its subtitle is {}", relativePath, spoken, if (downloading > 0) "downloaded" else "transcribed")
        } catch (e: Exception) {
            logger.warn("the subtitle of {} in {} can't be queued: {}", relativePath, spoken, e.message)
        }
    }

    /** Whether the last analysis read a subtitle track in [language] in the video. */
    private fun hasTrack(root: File, relativePath: String, language: String): Boolean {
        val analysed = analysis.state as? ReencodeAnalysisService.State.Analysed ?: return false
        val file: AnalysedFile = analysed.files.firstOrNull { it.relativePath == relativePath && it.sizeBytes == File(root, relativePath).length() } ?: return false
        return MissingSubtitles.videos(listOf(file), emptyList()).any { MissingSubtitles.lacks(it, language) == false }
    }

    companion object {
        private val logger by LoggerDelegate()
        const val DEFAULT_LANGUAGE = "en"
        private const val TITLES_TO_TELL = 5
    }
}
