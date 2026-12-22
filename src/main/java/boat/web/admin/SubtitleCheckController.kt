package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.reencode.AnalysedFile
import boat.reencode.MissingSubtitles
import boat.reencode.ReencodeAnalysisService
import boat.subtitles.SubtitleDownloadQueue
import boat.subtitles.SubtitleDownloadService
import boat.subtitles.SubtitleLookupService
import boat.subtitles.SubtitleMatch
import boat.subtitles.TranscriptionRecord
import boat.subtitles.TranscriptionService
import boat.subtitles.TranscriptionState
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.TranscriptionSummary.transcriptionSummary
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import kotlinx.html.ButtonType
import kotlinx.html.a
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.checkBoxInput
import kotlinx.html.details
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.h4
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.meta
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import kotlinx.html.style
import kotlinx.html.summary
import kotlinx.html.title
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * The videos of a local library without subtitles ([MissingSubtitles]), in any language or in the one chosen. It shows
 * what the re-encode analysis ([ReencodeAnalysisService]) read with ffprobe, one run of it serves both pages, and starts
 * it. The videos without subtitles can be looked up on OpenSubtitles by their hash ([SubtitleLookupService]), which
 * tells which of them have a subtitle timed on that very file. Those can be downloaded ([SubtitleDownloadService]),
 * which writes them next to their videos, over days if the daily limit of the account asks for it.
 */
@RestController
@RequestMapping("/boat/admin")
class SubtitleCheckController(
    private val analysis: ReencodeAnalysisService,
    private val settings: BoatSettings,
    private val lookups: SubtitleLookupService,
    private val downloads: SubtitleDownloadService,
    private val transcriptions: TranscriptionService,
) {
    companion object {
        private val logger by LoggerDelegate()

        /** The shows of a category listed while it runs, the page reloads every 10 seconds. */
        internal const val RUNNING_ROWS = 100

        internal fun page(language: String?): String = "./subtitles" + (language?.let { "?language=" + urlEncode(it) } ?: "")

        /** The `from` of the buttons of [SubtitleQueuesController], which come back to it. */
        internal const val FROM_QUEUES = "queues"

        /** Where a button of the queues goes back to: the page it was pressed on. */
        internal fun back(language: String?, from: String?): String =
            if (from == FROM_QUEUES) "./subtitleQueues" else page(MissingSubtitles.language(language))

        /** "English (en)" */
        private fun languageText(code: String) = "${MissingSubtitles.languageName(code)} ($code)"

        /**
         * ", 850 ms reading the hash and 1200 ms asking for subtitles per video (a search of OpenSubtitles 300 ms,
         * BSPlayer 900 ms)": where the time of a lookup goes, the mount or the subtitle services (with the wait for the
         * turn of a request), and which of them is the slow one. Empty before a video was hashed.
         */
        internal fun timesText(hashMillis: Long?, searchMillis: Long?, sourceMillis: Map<String, Long> = emptyMap()): String {
            if (hashMillis == null) return ""
            val bySource = sourceMillis.entries.takeIf { it.isNotEmpty() }
                ?.joinToString(", ", " (a search of ", ")") { (source, millis) -> "${shortName(source)} $millis ms" } ?: ""
            return ", $hashMillis ms reading the hash" + (searchMillis?.let { " and $it ms asking for subtitles" } ?: "") + " per video" + bySource
        }

        private fun shortName(source: String) = when (source) {
            SubtitleLookupService.OPENSUBTITLES -> "OpenSubtitles"
            "bsplayer" -> "BSPlayer"
            "subtis" -> "Subtis"
            "subvault" -> "Subvault"
            "subdl" -> "SubDL"
            else -> source
        }

        /** "Video.en.srt (synced, fits 85 %)" */
        internal fun downloadedText(downloaded: SubtitleDownloadQueue.Downloaded): String =
            downloaded.fileName + (downloaded.fit?.let { " (synced, fits ${SubtitleDownloadService.percent(it)} %)" } ?: "")

        /** "transcription: queued", "transcription: worked on by anna/pc since 21:02", ... */
        internal fun transcriptionText(record: TranscriptionRecord): String = "transcription: " + when (record.state) {
            TranscriptionState.QUEUED -> "queued" + (record.error?.let { " again ($it)" } ?: "")
            TranscriptionState.WORKING -> "worked on by ${record.client}" + (record.claimedAt?.let { " since ${TIME_FORMAT.format(Instant.ofEpochMilli(it))}" } ?: "")
            TranscriptionState.DONE -> "${record.fileName}"
            TranscriptionState.FAILED -> "failed (${record.error})"
            TranscriptionState.SKIPPED -> "skipped (${record.error})"
        }

        /** "en (2), de": the languages of the subtitles, with how many there are of each. */
        internal fun matchesText(matches: List<SubtitleMatch>): String =
            matches.groupingBy { it.language }.eachCount().entries.sortedByDescending { it.value }
                .joinToString(", ") { (language, count) -> if (count > 1) "$language ($count)" else language }

        /** " from OpenSubtitles, bsplayer": where the [matches] come from, empty if all are of OpenSubtitles. */
        internal fun sourcesText(matches: List<SubtitleMatch>): String {
            if (matches.all { it.provider == null }) return ""
            return " from " + matches.map { it.provider ?: "OpenSubtitles" }.distinct().joinToString(", ")
        }

        /** What [providers] (bsplayer, subvault) look up by. */
        internal fun providersText(providers: List<String>): String = providers.joinToString(", ") { name ->
            when (name) {
                "bsplayer" -> "BSPlayer (by the hash)"
                "subtis" -> "Subtis (Spanish, movies by the hash or the size of the file)"
                "subvault" -> "Subvault (the subtitles of Addic7ed, episodes by the {tvdb-…} of their series)"
                "subdl" -> "SubDL (by the {tmdb-…} or the IMDb id, SUBDL_APIKEY)"
                else -> name
            }
        }
    }

    /** The languages looked up: the one chosen, else the ones of SUBTITLE_LANGUAGES. */
    private fun lookupLanguages(chosen: String?): List<String> =
        chosen?.let(::listOf) ?: settings.subtitleLanguages.mapNotNull(MissingSubtitles::language).distinct()

    /**
     * The subtitles found for [relativePath] in [languages] which count (no forced ones): the hash matches and the ones
     * found by id. Null if it wasn't looked up in them or can't be hashed.
     */
    private fun lookupMatches(relativePath: String, sizeBytes: Long, languages: List<String>): List<SubtitleMatch>? {
        val lookup = lookups.result(relativePath, sizeBytes)?.takeIf { it.hash != null && it.languages.containsAll(languages) } ?: return null
        return lookup.matches.filter { it.language in languages && !it.foreignPartsOnly }
    }

    /**
     * The videos of [files] which were read and have no audio track: there is nothing to transcribe or to sync a
     * subtitle to.
     */
    private fun silentVideos(files: List<AnalysedFile>): Set<String> =
        files.filter { it.streams?.audio?.isEmpty() == true }.map { it.relativePath }.toSet()

    /** The videos without subtitles (in [language]) of the last analysis, empty while it runs. */
    private fun missingVideos(language: String?): List<String> {
        val analysed = analysis.state as? ReencodeAnalysisService.State.Analysed ?: return emptyList()
        return MissingSubtitles.groups(MissingSubtitles.videos(analysed.files, analysed.subtitleFiles), language).flatMap { it.missing }
    }

    @GetMapping("/subtitles")
    fun subtitlesPage(@RequestParam(value = "language", required = false) language: String? = null): String = adminPage {
        val chosen = MissingSubtitles.language(language)
        h3 { +"Missing subtitles" }
        p {
            +("${downloads.queued} subtitles queued to download, ${transcriptions.count(TranscriptionState.QUEUED)} videos to transcribe " +
                    "(${transcriptions.working().size} worked on): ")
            a(href = "./subtitleQueues") { +"Subtitle queues" }
            +", also before the videos are read."
        }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val isLocal = localLibrary(root) != null
        val state = analysis.state
        val isRunning = state is ReencodeAnalysisService.State.Running
        form(action = "./analyseSubtitles", method = FormMethod.post) {
            chosen?.let { hiddenInput(name = "language") { value = it } }
            label { checkBoxInput(name = "includeMovies") { value = "true" }; +" the movies as well" }
            +" "
            button(type = ButtonType.submit) { disabled = !isLocal || isRunning; +"Read the videos" }
        }
        if (isRunning) {
            form(action = "./stopSubtitleCheck", method = FormMethod.post) {
                chosen?.let { hiddenInput(name = "language") { value = it } }
                button(type = ButtonType.submit) { +"Stop" }
            }
        }
        +(if (isLocal) "Reads the subtitle tracks of each video with ffprobe and looks for subtitle files of the same name " +
                "next to it, nothing is changed. It is the same run as the re-encode estimate: a file read before is only " +
                "read again if it changed. Forced subtitles don't count."
        else "The subtitle check needs RCLONEDIR to be a local folder, e.g. a mounted library.")
        br(); br()
        if ((lookups.state is SubtitleLookupService.State.Running || downloads.isRunning) && !isRunning) meta { httpEquiv = "refresh"; content = "10" }
        when (state) {
            ReencodeAnalysisService.State.Idle -> +"Nothing read yet."
            is ReencodeAnalysisService.State.Failed -> +state.message
            is ReencodeAnalysisService.State.Running -> {
                meta { httpEquiv = "refresh"; content = "10" }
                val read = state.files.toList()
                val total = state.total?.let { "of $it videos" } ?: "of ${state.found} videos found so far, still listing"
                p { +"read ${read.size} $total since ${TIME_FORMAT.format(state.since)}, this page reloads itself. The videos read so far:" }
                missing(read, state.subtitleFiles.toList(), chosen, maxRows = RUNNING_ROWS)
            }
            is ReencodeAnalysisService.State.Analysed -> {
                p {
                    +("${state.files.size} videos read at ${TIME_FORMAT.format(state.finishedAt)}" +
                            (if (state.includesMovies) ", movies included" else ", without the movies") + ".")
                    if (state.stopped) { +" "; b { +"Stopped before the end, only the videos read so far are checked." } }
                }
                missing(state.files, state.subtitleFiles, chosen, canLookUp = true)
            }
        }
    }

    private fun FlowContent.missing(
        files: List<AnalysedFile>, subtitleFiles: List<String>, language: String?, maxRows: Int = Int.MAX_VALUE, canLookUp: Boolean = false,
    ) {
        if (files.isEmpty()) return
        val sizes = files.associate { it.relativePath to it.sizeBytes }
        val languages = lookupLanguages(language)
        fun matchesOf(path: String) = lookupMatches(path, sizes[path] ?: -1, languages)
        val silent = silentVideos(files)
        val videos = MissingSubtitles.videos(files, subtitleFiles)
        form(action = "./subtitles", method = FormMethod.get) {
            label {
                +"without subtitles in "
                select {
                    name = "language"
                    option { value = ""; selected = language == null; +"any language" }
                    (MissingSubtitles.languages(videos) + listOfNotNull(language)).distinct().forEach { code ->
                        option { value = code; selected = code == language; +languageText(code) }
                    }
                }
            }
            +" "
            button(type = ButtonType.submit) { +"Show" }
        }
        val groups = MissingSubtitles.groups(videos, language)
        val missing = groups.sumOf { it.missing.size }
        val unknown = groups.sumOf { it.unknown.size }
        val inLanguage = language?.let { " in ${MissingSubtitles.languageName(it)}" } ?: ""
        p {
            b { +"$missing of ${videos.size} videos have no subtitles$inLanguage" }
            if (language != null) +" (a subtitle of unknown language counts for any language)"
            if (unknown > 0) +", $unknown couldn't be read by ffprobe and have no subtitle file"
            +"."
        }
        if (groups.isEmpty()) return
        if (canLookUp) lookup(groups.flatMap { it.missing }, silent, language, languages, ::matchesOf)
        if (canLookUp) transcription(groups.flatMap { it.missing } - silent, language, languages, ::matchesOf)
        groups.groupBy { it.category }.forEach { (category, categoryGroups) ->
            h4 { +"$category: ${categoryGroups.sumOf { it.missing.size }} videos in ${categoryGroups.count { it.missing.isNotEmpty() }} folders" }
            categoryGroups.take(maxRows).forEach { group ->
                details {
                    summary {
                        +"${group.name}: "
                        +(if (group.missing.size == group.videos) "all ${group.videos} videos" else "${group.missing.size} of ${group.videos} videos")
                        if (group.unknown.isNotEmpty()) +", ${group.unknown.size} unread"
                        val withMatch = group.missing.count { path -> matchesOf(path)?.any { it.hashMatch } == true }
                        val byId = group.missing.count { path -> matchesOf(path)?.let { m -> m.isNotEmpty() && m.none { it.hashMatch } } == true }
                        if (withMatch > 0) +", $withMatch with a hash match"
                        if (byId > 0) +", $byId found by id"
                        +" "
                        folderLink(group.folder)
                    }
                    group.missing.forEach { path ->
                        +path.substringAfterLast('/')
                        val downloaded = downloads.downloaded(path).filter { it.language in languages }
                        val queued = languages.filter { downloads.isQueued(path, it) }
                        val (rejected, written) = downloaded.partition { it.rejected != null }
                        if (written.isNotEmpty()) +" – downloaded: ${written.joinToString(", ") { downloadedText(it) }}"
                        if (rejected.isNotEmpty()) +" – not kept: ${rejected.joinToString(", ") { "${it.language} (${it.rejected})" }}"
                        if (queued.isNotEmpty()) +" – queued: ${queued.joinToString(", ")}"
                        if (path in silent) +" – no audio track"
                        val transcription = transcriptions.status(path)
                        transcription?.let { +" – ${transcriptionText(it)}" }
                        if (downloaded.isEmpty() && queued.isEmpty()) matchesOf(path)?.let { matches ->
                            +" – "
                            val (byHash, byId) = matches.partition { it.hashMatch }
                            when {
                                byHash.isNotEmpty() -> b { +"hash match: ${matchesText(byHash)}${sourcesText(byHash)}" }
                                byId.isNotEmpty() -> +"found by id: ${matchesText(byId)}${sourcesText(byId)}"
                                else -> +"nothing found"
                            }
                            matches.firstNotNullOfOrNull { it.feature }?.let { +" ($it)" }
                        }
                        if (canLookUp && path !in silent && downloaded.isEmpty() && queued.isEmpty() && (transcription == null || transcription.state == TranscriptionState.FAILED)) {
                            +" "
                            form(action = "./transcribeSubtitles", method = FormMethod.post) {
                                style = "display:inline"
                                language?.let { hiddenInput(name = "language") { value = it } }
                                hiddenInput(name = "path") { value = path }
                                button(type = ButtonType.submit) { title = "transcribe with faster-whisper"; +"transcribe" }
                            }
                        }
                        br()
                    }
                    group.unknown.forEach { +"${it.substringAfterLast('/')} (ffprobe couldn't read it)"; br() }
                }
            }
            if (categoryGroups.size > maxRows) p { +"… and ${categoryGroups.size - maxRows} more, all are listed when it is done." }
        }
    }

    /** Looking the [missing] videos up on OpenSubtitles and the other providers: the button, how far it is, what it found. */
    private fun FlowContent.lookup(missing: List<String>, silent: Set<String>, language: String?, languages: List<String>, matchesOf: (String) -> List<SubtitleMatch>?) {
        h4 { +"Looking up" }
        if (!lookups.isConfigured) {
            p {
                +("Set OPENSUBTITLES_APIKEY (an api key of opensubtitles.com) to look the videos up by their hash, or turn on " +
                        "the other providers (SUBTITLE_PROVIDERS).")
            }
            return
        }
        val others = lookups.otherProviders
        p {
            when {
                !lookups.usesOpenSubtitles -> +("Without OPENSUBTITLES_APIKEY only ${providersText(others)} are asked. Set it to " +
                        "ask OpenSubtitles first, which has the most subtitles.")
                others.isNotEmpty() -> +"OpenSubtitles first, then for the languages without a hash match ${providersText(others)}."
                else -> +"OpenSubtitles only, SUBTITLE_PROVIDERS turns the other providers off."
            }
        }
        val state = lookups.state
        val isRunning = state is SubtitleLookupService.State.Running
        form(action = "./lookupSubtitles", method = FormMethod.post) {
            language?.let { hiddenInput(name = "language") { value = it } }
            button(type = ButtonType.submit) { disabled = isRunning; +"Look up the ${missing.size} videos" }
            +(" in ${languages.joinToString(", ") { languageText(it) }} by their hash, and by the id in their folder name " +
                    "({tmdb-…}, {tvdb-…}) for a language without a hash match. Only searches, nothing is downloaded " +
                    "and the daily download limit isn't touched. A video looked up before is only asked for again after a while.")
        }
        when (state) {
            SubtitleLookupService.State.Idle -> {}
            is SubtitleLookupService.State.Running -> {
                form(action = "./stopSubtitleLookup", method = FormMethod.post) {
                    language?.let { hiddenInput(name = "language") { value = it } }
                    +("looked up ${state.done} of ${state.total} videos (${state.fromCache} from the cache, ${state.failed} without an answer) " +
                            "since ${TIME_FORMAT.format(state.since)}${timesText(state.hashMillis, state.searchMillis, state.sourceMillis)}, this page reloads itself. ")
                    button(type = ButtonType.submit) { +"Stop" }
                }
            }
            is SubtitleLookupService.State.Done -> p {
                +("Looked up ${state.done} of ${state.total} videos at ${TIME_FORMAT.format(state.finishedAt)} " +
                        "(${state.fromCache} from the cache, ${state.failed} without an answer)${timesText(state.hashMillis, state.searchMillis, state.sourceMillis)}.")
                if (state.stopped) { +" "; b { +"Stopped before the end." } }
                state.problem?.let { +" "; b { +it } }
            }
        }
        val looked = missing.mapNotNull(matchesOf)
        if (looked.isNotEmpty()) p {
            b { +"${looked.count { m -> m.any { it.hashMatch } }} of ${looked.size} videos looked up have a hash match" }
            +", a subtitle timed on that very file. "
            val byId = looked.count { m -> m.isNotEmpty() && m.none { it.hashMatch } }
            if (byId > 0) +("$byId more have subtitles found by id, timed on another release: they are synced to the video " +
                    "with ffsubsync before they are kept.")
        }
        download(missing, silent, language, languages, matchesOf)
    }

    /** Downloading the hash matches: the button, the queue and how far it is. */
    private fun FlowContent.download(missing: List<String>, silent: Set<String>, language: String?, languages: List<String>, matchesOf: (String) -> List<SubtitleMatch>?) {
        h4 { +"Download" }
        if (!downloads.canDownload) {
            p { +"Set OPENSUBTITLES_USER and OPENSUBTITLES_PASSWORD (the account whose daily download limit is used, VIP: 1000) to download the hash matches." }
            return
        }
        if (!downloads.canDownloadFromOpenSubtitles && lookups.usesOpenSubtitles) p {
            +("Only the subtitles of the other providers are downloaded, they need no account of OpenSubtitles. Set " +
                    "OPENSUBTITLES_USER and OPENSUBTITLES_PASSWORD to download those of OpenSubtitles as well.")
        }
        fun open(path: String, lang: String) = downloads.downloaded(path).none { it.language == lang } &&
                !downloads.isQueued(path, lang) && !transcriptions.isUnderway(path, lang)
        val toDownload = missing.count { path ->
            val matches = matchesOf(path) ?: return@count false
            languages.any { lang -> open(path, lang) && matches.any { it.hashMatch && it.language == lang && downloads.canFetch(it) } }
        }
        val toSync = (missing - silent).count { path ->
            val matches = matchesOf(path) ?: return@count false
            languages.any { lang ->
                open(path, lang) && matches.none { it.hashMatch && it.language == lang } && matches.any { it.language == lang && downloads.canFetch(it) }
            }
        }
        form(action = "./downloadSubtitles", method = FormMethod.post) {
            language?.let { hiddenInput(name = "language") { value = it } }
            button(type = ButtonType.submit) { disabled = toDownload == 0; +"Download the hash matches of $toDownload videos" }
            +(" in ${languages.joinToString(", ") { languageText(it) }}: one subtitle per video and language, written next to the " +
                    "video as \"Video.en.srt\", an existing file is never replaced. When the downloads of the day of OpenSubtitles are " +
                    "used up, it goes on by itself when OpenSubtitles renews them; the other providers go on meanwhile (SubDL waits an hour when its limit is reached).")
        }
        if (toSync > 0 || downloads.rejectedCount > 0) {
            if (downloads.canSync) form(action = "./downloadSubtitles", method = FormMethod.post) {
                language?.let { hiddenInput(name = "language") { value = it } }
                hiddenInput(name = "byId") { value = "true" }
                button(type = ButtonType.submit) { disabled = toSync == 0; +"Download and sync the subtitles found by id of $toSync videos" }
                +(" (the hash matches too): the release most like the video is synced to its speech with ffsubsync, which reads " +
                        "the whole video, and only kept when it then fits at least ${SubtitleDownloadService.percent(downloads.minimumFit)} % " +
                        "(SUBTITLE_SYNC_MIN_FIT_PERCENT). One that doesn't fit is not downloaded again, its video is queued for transcription; one of OpenSubtitles counts for the daily limit all the same.")
            } else p { +"$toSync videos have subtitles found by id. Install ffsubsync to sync and download them." }
        }
        p {
            +"${downloads.queued} queued, ${downloads.downloadedCount} downloaded"
            if (downloads.rejectedCount > 0) +", ${downloads.rejectedCount} didn't fit after syncing"
            if (downloads.downloadedSinceStart > 0) +" (${downloads.downloadedSinceStart} since boat started)"
            downloads.remainingToday?.let { +", $it left today" }
            +". "
            val resumeAt = downloads.resumeAt
            when {
                downloads.isRunning -> +"Downloading, this page reloads itself. "
                downloads.isPaused && downloads.queued > 0 -> b { +"Stopped. " }
                resumeAt != null && downloads.queued > 0 -> +"Goes on at ${TIME_FORMAT.format(resumeAt)}. "
            }
            downloads.problem?.let { b { +"$it " } }
        }
        if (downloads.isRunning) {
            form(action = "./pauseSubtitleDownload", method = FormMethod.post) {
                language?.let { hiddenInput(name = "language") { value = it } }
                button(type = ButtonType.submit) { +"Stop" }
            }
        } else if (downloads.queued > 0) {
            form(action = "./resumeSubtitleDownload", method = FormMethod.post) {
                style = "display:inline"
                language?.let { hiddenInput(name = "language") { value = it } }
                button(type = ButtonType.submit) { +"Continue" }
            }
            +" "
            form(action = "./clearSubtitleDownloads", method = FormMethod.post) {
                style = "display:inline"
                language?.let { hiddenInput(name = "language") { value = it } }
                button(type = ButtonType.submit) { +"Clear the queue" }
            }
        }
    }

    /** Transcribing the [missing] videos with the faster-whisper clients: the button, the queue, the clients. */
    private fun FlowContent.transcription(missing: List<String>, language: String?, languages: List<String>, matchesOf: (String) -> List<SubtitleMatch>?) {
        h4 { +"Transcription (faster-whisper)" }
        transcriptions.notConfiguredReason?.let { reason ->
            p { +"$reason, so no video can be transcribed. Videos can be queued already." }
        }
        val toTranscribe = transcribable(missing, languages, matchesOf)
        form(action = "./transcribeSubtitles", method = FormMethod.post) {
            language?.let { hiddenInput(name = "language") { value = it } }
            button(type = ButtonType.submit) { disabled = toTranscribe.isEmpty(); +"Transcribe the ${toTranscribe.size} videos" }
            +(" without a subtitle to download: the clients (a user added with the group Transcription client on the admin page) take one " +
                    "video each, get its sound from boat and send the subtitle back, written next to the video as \"Video.en.srt\". Only videos speaking " +
                    "${languages.joinToString(" or ") { languageText(it) }} are transcribed, the client skips the others when it has heard the language. The queue is kept " +
                    "over restarts, a client which stops answering for ${TranscriptionService.LEASE.toMinutes()} minutes loses its video to the next one.")
        }
        val failed = transcriptions.count(TranscriptionState.FAILED)
        transcriptionSummary(transcriptions)
        if (failed > 0) form(action = "./retryTranscriptions", method = FormMethod.post) {
            style = "display:inline"
            language?.let { hiddenInput(name = "language") { value = it } }
            button(type = ButtonType.submit) { +"Try the failed again" }
            +" "
        }
        if (transcriptions.count(TranscriptionState.QUEUED) + failed > 0) form(action = "./clearTranscriptions", method = FormMethod.post) {
            style = "display:inline"
            language?.let { hiddenInput(name = "language") { value = it } }
            button(type = ButtonType.submit) { +"Clear the queue" }
        }
    }

    /**
     * The [missing] videos to transcribe: nothing found on OpenSubtitles that can be downloaded (if they were looked up),
     * nothing downloaded or queued and not transcribed yet. In a language whose subtitle didn't fit nothing is
     * downloaded anymore, what else was found in it doesn't count.
     */
    private fun transcribable(missing: List<String>, languages: List<String>, matchesOf: (String) -> List<SubtitleMatch>?): List<String> =
        missing.filter { path ->
            transcriptions.canQueue(transcriptions.status(path), languages) &&
                    downloads.downloaded(path).none { it.rejected == null } && languages.none { downloads.isQueued(path, it) } &&
                    matchesOf(path)?.none { match ->
                        downloads.canFetch(match) && downloads.downloaded(path).none { it.language == match.language && it.rejected != null }
                    } != false
        }

    /** Queues the videos without subtitles (in [language]) for the transcription clients, only [path] if given. */
    @PostMapping("/transcribeSubtitles")
    fun transcribeSubtitles(
        @RequestParam(value = "language", required = false) language: String? = null,
        @RequestParam(value = "path", required = false) path: String? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        val chosen = MissingSubtitles.language(language)
        val analysed = analysis.state as? ReencodeAnalysisService.State.Analysed
        val missing = missingVideos(chosen) - silentVideos(analysed?.files.orEmpty())
        val videos = if (path != null) listOf(path).filter { it in missing } else analysed?.let {
            val sizes = it.files.associate { file -> file.relativePath to file.sizeBytes }
            val languages = lookupLanguages(chosen)
            transcribable(missing, languages) { p -> lookupMatches(p, sizes[p] ?: -1, languages) }
        }.orEmpty()
        val added = transcriptions.enqueue(videos, lookupLanguages(chosen))
        logger.info("{} videos queued for transcription (admin {})", added, authentication?.name)
        return seeOther(page(chosen))
    }

    @PostMapping("/retryTranscriptions")
    fun retryTranscriptions(
        @RequestParam(value = "language", required = false) language: String? = null,
        @RequestParam(value = "from", required = false) from: String? = null,
    ): ResponseEntity<Void> {
        transcriptions.retryFailed()
        return seeOther(back(language, from))
    }

    /** Removes the videos waiting or failed, those worked on are finished. */
    @PostMapping("/clearTranscriptions")
    fun clearTranscriptions(
        @RequestParam(value = "language", required = false) language: String? = null,
        @RequestParam(value = "from", required = false) from: String? = null,
    ): ResponseEntity<Void> {
        transcriptions.clear()
        return seeOther(back(language, from))
    }

    /**
     * Queues the hash matches of the videos without subtitles (in [language]) and starts downloading them, with [byId]
     * the subtitles found by id too, to be synced.
     */
    @PostMapping("/downloadSubtitles")
    fun downloadSubtitles(
        @RequestParam(value = "language", required = false) language: String? = null,
        @RequestParam(value = "byId", required = false) byId: Boolean = false,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        val chosen = MissingSubtitles.language(language)
        val silent = silentVideos((analysis.state as? ReencodeAnalysisService.State.Analysed)?.files.orEmpty())
        val (withoutSound, withSound) = missingVideos(chosen).partition { it in silent }
        var added = downloads.enqueue(withSound, lookupLanguages(chosen), byId)
        // a hash match is timed on that very file and needs no sync
        if (withoutSound.isNotEmpty()) added += downloads.enqueue(withoutSound, lookupLanguages(chosen))
        logger.info("{} subtitles queued for download (admin {})", added, authentication?.name)
        return seeOther(page(chosen))
    }

    /** Stops the download after the subtitle being downloaded, the queue is kept. */
    @PostMapping("/pauseSubtitleDownload")
    fun pauseSubtitleDownload(
        @RequestParam(value = "language", required = false) language: String? = null,
        @RequestParam(value = "from", required = false) from: String? = null,
    ): ResponseEntity<Void> {
        downloads.pause()
        return seeOther(back(language, from))
    }

    /** Goes on with the queue, at once unless it waits for the daily limit. */
    @PostMapping("/resumeSubtitleDownload")
    fun resumeSubtitleDownload(
        @RequestParam(value = "language", required = false) language: String? = null,
        @RequestParam(value = "from", required = false) from: String? = null,
    ): ResponseEntity<Void> {
        downloads.resume()
        return seeOther(back(language, from))
    }

    /** Empties the queue, what was downloaded stays. */
    @PostMapping("/clearSubtitleDownloads")
    fun clearSubtitleDownloads(
        @RequestParam(value = "language", required = false) language: String? = null,
        @RequestParam(value = "from", required = false) from: String? = null,
    ): ResponseEntity<Void> {
        downloads.clear()
        return seeOther(back(language, from))
    }

    /** Looks the videos without subtitles (in [language]) up on OpenSubtitles, nothing is downloaded. */
    @PostMapping("/lookupSubtitles")
    fun lookupSubtitles(
        @RequestParam(value = "language", required = false) language: String? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        val chosen = MissingSubtitles.language(language)
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            val videos = missingVideos(chosen)
            if (lookups.lookup(library, videos, lookupLanguages(chosen))) {
                logger.info("subtitle lookup of {} videos started (admin {})", videos.size, authentication?.name)
            }
        }
        return seeOther(page(chosen))
    }

    /** Stops the running lookup, what was found so far is kept. */
    @PostMapping("/stopSubtitleLookup")
    fun stopSubtitleLookup(@RequestParam(value = "language", required = false) language: String? = null): ResponseEntity<Void> {
        lookups.stop()
        return seeOther(page(MissingSubtitles.language(language)))
    }

    /** Starts reading the videos (the re-encode analysis), nothing changes. */
    @PostMapping("/analyseSubtitles")
    fun analyseSubtitles(
        @RequestParam(value = "includeMovies", required = false) includeMovies: Boolean?,
        @RequestParam(value = "language", required = false) language: String? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            if (analysis.analyse(library, includeMovies == true)) logger.info("subtitle check started (admin {})", authentication?.name)
        }
        return seeOther(page(MissingSubtitles.language(language)))
    }

    /** Stops the running analysis, what was read so far is shown. */
    @PostMapping("/stopSubtitleCheck")
    fun stopSubtitleCheck(@RequestParam(value = "language", required = false) language: String? = null): ResponseEntity<Void> {
        analysis.stop()
        return seeOther(page(MissingSubtitles.language(language)))
    }
}
