package boat.web.admin

import boat.core.BoatSettings
import boat.reencode.AnalysedFile
import boat.reencode.AudioStream
import boat.reencode.MediaStreams
import boat.reencode.ReencodeAnalysisService
import boat.reencode.SubtitleStream
import boat.subtitles.SubtitleDownloadQueue
import boat.subtitles.SubtitleDownloadService
import boat.subtitles.SubtitleLookupCache
import boat.subtitles.SubtitleLookupService
import boat.subtitles.SubtitleMatch
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.http.HttpHeaders
import boat.subtitles.InMemoryTranscriptionStore
import boat.subtitles.TranscriptionService
import boat.subtitles.TranscriptionState
import java.io.File
import java.time.Instant

internal class SubtitleCheckControllerTest {

    private val analysis: ReencodeAnalysisService = mockk(relaxed = true)
    private var libraryRoot: String? = "remote:Library"
    private var languages: String? = null
    private val settings = BoatSettings { key ->
        when (key) {
            BoatSettings.RCLONE_DIR -> libraryRoot
            BoatSettings.SUBTITLE_LANGUAGES -> languages
            else -> null
        }
    }
    private val lookups: SubtitleLookupService = mockk(relaxed = true)
    private val downloads: SubtitleDownloadService = mockk<SubtitleDownloadService>(relaxed = true).also { downloads ->
        every { downloads.canFetch(any()) } answers { firstArg<SubtitleMatch>().downloadable }
    }
    private val transcriptionStore = InMemoryTranscriptionStore()
    private var canExtractAudio = false
    private val transcriptions = TranscriptionService(transcriptionStore, { libraryRoot?.let(::File)?.takeIf { it.isDirectory } }, { canExtractAudio }, Instant::now)
    private val controller = SubtitleCheckController(analysis, settings, lookups, downloads, transcriptions)

    private fun streams(vararg subtitles: SubtitleStream) =
        MediaStreams("h264", 1920, 1080, 8_000_000, listOf(AudioStream("aac", 2, 128_000, null)), 2700.0, subtitles = subtitles.toList())

    private fun analysed(files: List<AnalysedFile>, subtitleFiles: List<String> = emptyList()) =
        ReencodeAnalysisService.State.Analysed(Instant.now(), Instant.now(), files, includesMovies = false, stopped = false, fromCache = 0, subtitleFiles)

    @Test
    fun `should tell that the library is not set`() {
        libraryRoot = null

        assertThat(controller.subtitlesPage()).contains("RCLONEDIR is not set")
    }

    @Test
    fun `should not read a remote library`() {
        every { analysis.state } returns ReencodeAnalysisService.State.Idle

        assertThat(controller.subtitlesPage()).contains("needs RCLONEDIR to be a local folder", "disabled", "Nothing read yet.")
        controller.analyseSubtitles(true)

        verify(exactly = 0) { analysis.analyse(any(), any()) }
    }

    @Test
    fun `should start the analysis of a local library and keep the language`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.analyse(any(), any()) } returns true

        val response = controller.analyseSubtitles(true, language = "ger")

        verify { analysis.analyse(base, true) }
        assertThat(response.headers[HttpHeaders.LOCATION]).containsExactly("./subtitles?language=de")
    }

    @Test
    fun `should list the videos without subtitles by show`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(
            listOf(
                AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1000, streams(SubtitleStream("subrip", "eng"))),
                AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E02.mkv", 1000, streams()),
                AnalysedFile("Series-Shows/K/Kebi/Kebi.S01E01.mkv", 1000, streams()),
            ),
            subtitleFiles = listOf("Series-Shows/K/Kebi/Kebi.S01E01.de.srt"),
        )

        val any = controller.subtitlesPage()
        assertThat(any).contains("1 of 3 videos have no subtitles", "Dobi: 1 of 2 videos", "Dobi.S01E02.mkv", "English (en)", "German (de)")
        assertThat(any).doesNotContain("Kebi:")

        val english = controller.subtitlesPage(language = "en")
        assertThat(english).contains("2 of 3 videos have no subtitles in English", "Kebi: all 1 videos")
    }

    @Test
    fun `should show what was read so far while it runs, with a stop button`(@TempDir base: File) {
        libraryRoot = base.path
        val running = ReencodeAnalysisService.State.Running(Instant.now(), includesMovies = false)
        running.files += AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1000, streams())
        every { analysis.state } returns running

        val page = controller.subtitlesPage()

        assertThat(page).contains("read 1 of 0 videos found so far, still listing", "refresh", "stopSubtitleCheck", "Dobi: all 1 videos")
        controller.stopSubtitleCheck()
        verify { analysis.stop() }
    }

    private fun match(language: String, forced: Boolean = false) = SubtitleMatch(language, null, false, forced, 1, true, 7, "Dobi S01E02")

    private fun lookup(vararg matches: SubtitleMatch, languages: List<String> = listOf("en", "de")) =
        SubtitleLookupCache.Lookup(1000, 1, "8e245d9679d31e12", languages, 0, matches.toList())

    private val twoEpisodes = listOf(
        AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1000, streams()),
        AnalysedFile("Series-Shows/D/Dobi/Dobi.S01E02.mkv", 1000, streams()),
    )

    @Test
    fun `should ask for the api key of OpenSubtitles`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(twoEpisodes)
        every { lookups.isConfigured } returns false

        assertThat(controller.subtitlesPage()).contains("Set OPENSUBTITLES_APIKEY").doesNotContain("lookupSubtitles")
    }

    @Test
    fun `should show the hash matches of the videos looked up, forced ones don't count`(@TempDir base: File) {
        libraryRoot = base.path
        languages = "en,ger"
        every { analysis.state } returns analysed(twoEpisodes)
        every { lookups.isConfigured } returns true
        every { lookups.state } returns SubtitleLookupService.State.Done(Instant.now(), 2, 2, 0, 0, listOf("en", "de"), stopped = false, problem = null)
        every { lookups.result("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1000) } returns lookup(match("de", forced = true))
        every { lookups.result("Series-Shows/D/Dobi/Dobi.S01E02.mkv", 1000) } returns lookup(match("en"), match("en"), match("de"))

        val page = controller.subtitlesPage()

        assertThat(page).contains(
            "Look up the 2 videos", "English (en), German (de)", "1 of 2 videos looked up have a hash match", "1 with a hash match",
            "Dobi.S01E01.mkv – nothing found", "hash match: en (2), de", "(Dobi S01E02)",
        )
        // looked up in English and German only, not for French
        assertThat(controller.subtitlesPage(language = "fr")).doesNotContain("hash match:")
    }

    @Test
    fun `should look up the videos without subtitles in the language chosen`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(
            twoEpisodes + AnalysedFile("Series-Shows/K/Kebi/Kebi.S01E01.mkv", 1000, streams(SubtitleStream("subrip", "ger"))),
        )
        every { lookups.lookup(any(), any(), any()) } returns true

        val response = controller.lookupSubtitles(language = "de")

        verify { lookups.lookup(base, listOf("Series-Shows/D/Dobi/Dobi.S01E01.mkv", "Series-Shows/D/Dobi/Dobi.S01E02.mkv"), listOf("de")) }
        assertThat(response.headers[HttpHeaders.LOCATION]).containsExactly("./subtitles?language=de")
        controller.lookupSubtitles()
        // without a language the ones of SUBTITLE_LANGUAGES, English if it isn't set
        verify { lookups.lookup(base, any(), listOf("en")) }
    }

    @Test
    fun `should show how far the lookup is, with a stop button`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(twoEpisodes)
        every { lookups.isConfigured } returns true
        every { lookups.state } returns SubtitleLookupService.State.Running(Instant.now(), total = 2, languages = listOf("en"))

        assertThat(controller.subtitlesPage()).contains("looked up 0 of 2 videos", "stopSubtitleLookup", "refresh", "disabled")
        assertThat(SubtitleCheckController.timesText(null, null)).isEmpty()
        assertThat(SubtitleCheckController.timesText(850, 1200)).isEqualTo(", 850 ms reading the hash and 1200 ms asking for subtitles per video")
        assertThat(SubtitleCheckController.timesText(3, 1200, linkedMapOf("opensubtitles" to 300L, "bsplayer" to 900L)))
            .isEqualTo(", 3 ms reading the hash and 1200 ms asking for subtitles per video (a search of OpenSubtitles 300 ms, BSPlayer 900 ms)")
        controller.stopSubtitleLookup()
        verify { lookups.stop() }
    }

    @Test
    fun `should ask for the user of OpenSubtitles to download`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(twoEpisodes)
        every { lookups.isConfigured } returns true
        every { lookups.state } returns SubtitleLookupService.State.Idle
        every { downloads.canDownload } returns false

        assertThat(controller.subtitlesPage()).contains("Set OPENSUBTITLES_USER and OPENSUBTITLES_PASSWORD").doesNotContain("downloadSubtitles")
    }

    @Test
    fun `should offer to download the hash matches and show what was downloaded and when it goes on`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(twoEpisodes)
        every { lookups.isConfigured } returns true
        every { lookups.state } returns SubtitleLookupService.State.Idle
        every { downloads.canDownload } returns true
        every { lookups.result("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1000) } returns lookup(match("en"))
        every { lookups.result("Series-Shows/D/Dobi/Dobi.S01E02.mkv", 1000) } returns lookup(match("en"))
        every { downloads.downloaded("Series-Shows/D/Dobi/Dobi.S01E02.mkv") } returns
                listOf(SubtitleDownloadQueue.Downloaded("en", "Dobi.S01E02.en.srt", 0))
        every { downloads.queued } returns 3
        every { downloads.downloadedCount } returns 1
        every { downloads.remainingToday } returns 0
        every { downloads.resumeAt } returns Instant.parse("2026-12-21T06:01:00Z")

        val page = controller.subtitlesPage()

        assertThat(page).contains(
            "Download the hash matches of 1 videos", "Dobi.S01E02.mkv – downloaded: Dobi.S01E02.en.srt",
            "3 queued, 1 downloaded, 0 left today", "Goes on at 2026-12-21 06:01 UTC", "resumeSubtitleDownload", "clearSubtitleDownloads",
        )
    }

    @Test
    fun `should not count a video being transcribed as one to download`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(twoEpisodes)
        every { lookups.isConfigured } returns true
        every { lookups.state } returns SubtitleLookupService.State.Idle
        every { downloads.canDownload } returns true
        every { lookups.result(any(), 1000) } returns lookup(match("en"))
        assertThat(controller.subtitlesPage()).contains("Download the hash matches of 2 videos")

        transcriptions.enqueue(listOf("Series-Shows/D/Dobi/Dobi.S01E01.mkv"), listOf("en"))

        assertThat(controller.subtitlesPage()).contains("Download the hash matches of 1 videos")
    }

    @Test
    fun `should queue the videos without subtitles in the languages looked up`(@TempDir base: File) {
        libraryRoot = base.path
        languages = "en,de"
        every { analysis.state } returns analysed(twoEpisodes)

        controller.downloadSubtitles()
        controller.pauseSubtitleDownload()
        controller.resumeSubtitleDownload()
        controller.clearSubtitleDownloads()

        verify { downloads.enqueue(listOf("Series-Shows/D/Dobi/Dobi.S01E01.mkv", "Series-Shows/D/Dobi/Dobi.S01E02.mkv"), listOf("en", "de")) }
        verify { downloads.pause(); downloads.resume(); downloads.clear() }
        controller.downloadSubtitles(byId = true)
        verify { downloads.enqueue(any(), listOf("en", "de"), true) }
    }

    @Test
    fun `should offer to sync the subtitles found by id and show how well they fit`(@TempDir base: File) {
        libraryRoot = base.path
        languages = "en,de"
        every { analysis.state } returns analysed(twoEpisodes)
        every { lookups.isConfigured } returns true
        every { lookups.state } returns SubtitleLookupService.State.Idle
        every { downloads.canDownload } returns true
        every { downloads.canSync } returns true
        every { downloads.minimumFit } returns 0.3
        every { downloads.rejectedCount } returns 1
        val byId = SubtitleMatch("en", "Dobi.S01E01.WEB", false, false, 1, hashMatch = false, fileId = 8, feature = null)
        every { lookups.result("Series-Shows/D/Dobi/Dobi.S01E01.mkv", 1000) } returns lookup(byId)
        every { lookups.result("Series-Shows/D/Dobi/Dobi.S01E02.mkv", 1000) } returns lookup(byId)
        every { downloads.downloaded("Series-Shows/D/Dobi/Dobi.S01E02.mkv") } returns listOf(
            SubtitleDownloadQueue.Downloaded("en", "Dobi.S01E02.en.srt", 0, fit = 0.854),
            SubtitleDownloadQueue.Downloaded("de", "", 0, fit = 0.1, rejected = "fits only 10 % after syncing"),
        )

        val page = controller.subtitlesPage()

        assertThat(page).contains(
            "2 more have subtitles found by id", "2 found by id", "Dobi.S01E01.mkv – found by id: en",
            "Download and sync the subtitles found by id of 1 videos", "at least 30 %",
            "downloaded: Dobi.S01E02.en.srt (synced, fits 85 %)", "not kept: de (fits only 10 % after syncing)",
            "1 didn't fit after syncing",
        )
        every { downloads.canSync } returns false
        assertThat(controller.subtitlesPage()).contains("Install ffsubsync").doesNotContain("Download and sync")
    }

    @Test
    fun `should queue the videos for transcription and show who works on them`(@TempDir base: File) {
        // a library without any file counts as not mounted
        File(base, "Movies/Opave/Opave.mkv").apply { parentFile.mkdirs(); writeText("x") }
        libraryRoot = base.path
        every { analysis.state } returns analysed(twoEpisodes)

        assertThat(controller.subtitlesPage()).contains("ffmpeg is not installed, so no video can be transcribed", "Transcribe the 2 videos", "No client asked")
        controller.transcribeSubtitles(path = "Series-Shows/D/Dobi/Dobi.S01E02.mkv")
        assertThat(transcriptions.count(TranscriptionState.QUEUED)).isEqualTo(1)
        controller.transcribeSubtitles()
        assertThat(transcriptions.count(TranscriptionState.QUEUED)).isEqualTo(2)

        canExtractAudio = true
        transcriptions.claim("anna/pc")
        val page = controller.subtitlesPage()
        assertThat(page).contains("<th>Queued</th>", "worked on by anna/pc", "<td>anna/pc</td>", "Transcribe the 0 videos")
        assertThat(page).doesNotContain("no video can be transcribed")
        assertThat(page).contains("Only videos speaking English (en) are transcribed")
        val japanese = transcriptions.working().single()
        transcriptions.skip(japanese.id, "anna/pc", "ja")
        assertThat(controller.subtitlesPage()).contains("Skipped, by the language spoken", "<td>Japanese (ja)</td>", "skipped (speaks Japanese, not English)", "Transcribe the 0 videos")
        assertThat(controller.subtitlesPage(language = "ja")).contains("Transcribe the 1 videos")
        transcriptions.claim("anna/pc")
        controller.clearTranscriptions()
        assertThat(transcriptions.count(TranscriptionState.QUEUED)).isEqualTo(0)
        assertThat(transcriptions.working()).hasSize(1)
    }

    @Test
    fun `should transcribe a video whose downloaded subtitle didn't fit, whatever else was found in that language`(@TempDir base: File) {
        libraryRoot = base.path
        val path = "Series-Shows/D/Dobi/Dobi.S01E01.mkv"
        every { analysis.state } returns analysed(twoEpisodes)
        every { lookups.result(any(), any()) } returns lookup(match("en"))
        assertThat(controller.subtitlesPage()).contains("Transcribe the 0 videos")

        every { downloads.downloaded(path) } returns listOf(SubtitleDownloadQueue.Downloaded("en", "", 0, fit = 0.1, rejected = "fits only 10 %"))

        assertThat(controller.subtitlesPage()).contains("Transcribe the 1 videos")
        controller.transcribeSubtitles()
        assertThat(transcriptions.status(path)!!.state).isEqualTo(TranscriptionState.QUEUED)
    }

    @Test
    fun `should neither transcribe nor sync a video without an audio track`(@TempDir base: File) {
        libraryRoot = base.path
        val silent = "Series-Shows/D/Dobi/Dobi.S01E01.mkv"
        val unread = "Series-Shows/D/Dobi/Dobi.S01E03.mkv"
        // the one ffprobe couldn't read has a subtitle in another language next to it: it may have sound
        every { analysis.state } returns analysed(
            listOf(twoEpisodes[0].copy(streams = streams().copy(audio = emptyList())), twoEpisodes[1], AnalysedFile(unread, 1000, null)),
            listOf("Series-Shows/D/Dobi/Dobi.S01E03.de.srt"),
        )
        every { lookups.isConfigured } returns true
        every { lookups.state } returns SubtitleLookupService.State.Idle
        every { downloads.canDownload } returns true
        every { downloads.canSync } returns true

        assertThat(controller.subtitlesPage(language = "en")).contains("Dobi.S01E01.mkv – no audio track", "Transcribe the 2 videos")
        controller.transcribeSubtitles(language = "en", path = silent)
        controller.transcribeSubtitles(language = "en")
        assertThat(transcriptions.status(silent)).isNull()
        assertThat(transcriptions.firstQueued(5).map { it.relativePath }).containsExactly(twoEpisodes[1].relativePath, unread)

        every { lookups.result(any(), 1000) } returns lookup(match("en").copy(hashMatch = false))
        assertThat(controller.subtitlesPage(language = "en")).doesNotContain("Download and sync")
        transcriptions.clear()
        assertThat(controller.subtitlesPage(language = "en")).contains("Download and sync the subtitles found by id of 2 videos")
        controller.downloadSubtitles(language = "en", byId = true)
        verify { downloads.enqueue(listOf(twoEpisodes[1].relativePath, unread), listOf("en"), true) }
        verify { downloads.enqueue(listOf(silent), listOf("en"), false) }
    }

    @Test
    fun `should only queue a video for transcription which has no subtitles`(@TempDir base: File) {
        libraryRoot = base.path
        every { analysis.state } returns analysed(twoEpisodes)

        controller.transcribeSubtitles(path = "Series-Shows/Elsewhere/Other.mkv")

        assertThat(transcriptions.count(TranscriptionState.QUEUED)).isEqualTo(0)
    }
}
