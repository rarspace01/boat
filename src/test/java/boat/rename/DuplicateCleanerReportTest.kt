package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** What the cleanup writes in a test run, and what it does with groups which changed since they were analysed. */
internal class DuplicateCleanerReportTest {

    private val infos = mutableMapOf<String, VideoInfo>()
    private val cleaner = DuplicateCleaner({ file -> infos[file.name]?.let { ProbeResult.Read(it) } ?: ProbeResult.Broken("no video") }, probeThreads = 1)

    private fun video(height: Int, codec: String? = "h264", seconds: Double? = 1500.0) = VideoInfo(codec, height * 16 / 9, height, 5_000_000, seconds)

    private fun file(base: File, path: String, info: VideoInfo? = null, bytes: Int = 100) = File(base, path).apply {
        parentFile.mkdirs()
        writeBytes(ByteArray(bytes))
        if (info != null) infos[name] = info
    }

    @Test
    fun shouldWriteWhatATestRunWouldDoWithTheSubtitles(@TempDir base: File) {
        val hd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-1}.1080p.mkv", video(1080))
        val hdEnglish = file(base, "Movies/I/Ivakisaka (2010) {tmdb-1}.1080p.en.srt")
        val sd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-1}.720p.mkv", video(720))
        val sdEnglish = file(base, "Movies/I/Ivakisaka (2010) {tmdb-1}.720p.en.srt")
        val sdGerman = file(base, "Movies/I/Ivakisaka (2010) {tmdb-1}.720p.de.srt")
        val log = File(base, "duplicates.log")

        cleaner.processFilesFromDirectory(base.path, log, isTestRun = true)

        val text = log.readText()
        assertThat(text).contains("DELETE '${sd.path}'", "MOVE '${sdGerman.path}' -> '${File(hd.parentFile, "Ivakisaka (2010) {tmdb-1}.1080p.de.srt").path}' [test run]")
        // the better version has English subtitles of its own
        assertThat(text).contains("DELETE '${sdEnglish.path}' [test run]")
        assertThat(listOf(hd, hdEnglish, sd, sdEnglish, sdGerman)).allMatch { it.exists() }
    }

    @Test
    fun shouldListTheVersionsOfAGroupWhichIsNotDecided(@TempDir base: File) {
        val known = file(base, "Movies/O/Opave (2010) {tmdb-2}.1080p.mkv", video(1080))
        val unknownCodec = file(base, "Movies/O/Opave (2010) {tmdb-2}.720p.mkv", video(720, codec = null))
        val log = File(base, "duplicates.log")

        val result = cleaner.processFilesFromDirectory(base.path, log, isTestRun = false)

        assertThat(result.unsureGroups.single().reason).startsWith("the codec is not known (").contains("h264", "?")
        assertThat(log.readText()).contains("'${known.path}' (1080p", "'${unknownCodec.path}' (720p")
        assertThat(listOf(known, unknownCodec)).allMatch { it.exists() }
    }

    @Test
    fun shouldSkipAGroupWhichChangedSinceTheAnalysis(@TempDir base: File) {
        file(base, "Movies/A/Arapef (2009) {tmdb-1}.1080p.mkv", video(1080))
        val worse = file(base, "Movies/A/Arapef (2009) {tmdb-1}.720p.mkv", video(720))
        file(base, "Movies/O/Opave (2010) {tmdb-2}.1080p.mkv", video(1080))
        val gone = file(base, "Movies/O/Opave (2010) {tmdb-2}.720p.mkv", video(720))
        file(base, "Movies/U/Ubola (2011) {tmdb-3}.1080p.mkv", video(1080))
        val deleted = file(base, "Movies/U/Ubola (2011) {tmdb-3}.720p.mkv", video(720))
        val groups = cleaner.findDuplicates(base.path).groups
        assertThat(groups).hasSize(3)

        worse.writeBytes(ByteArray(200))
        gone.delete()
        val report = cleaner.deleteWorseVersions(groups).text

        assertThat(report).containsPattern("SKIPPED movie \\{tmdb-1}[^:]*: '" + Regex.escape(worse.path) + "' changed since the analysis")
        assertThat(report).containsPattern("SKIPPED movie \\{tmdb-2}[^:]*: '" + Regex.escape(gone.path) + "' changed since the analysis")
        assertThat(report).contains("DELETE '${deleted.path}'")
        assertThat(worse).exists()
        assertThat(deleted).doesNotExist()
        // the folder of the deleted version is still the one of the kept one
        assertThat(deleted.parentFile).exists()
    }

    @Test
    fun shouldFindNothingInAFolderWhichIsNotThere(@TempDir base: File) {
        val result = cleaner.findDuplicates(File(base, "missing").path)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups).isEmpty()
        assertThat(result.probeStats.medianMillis).isZero()
        assertThat(result.probeStats.p95Millis).isZero()
    }

    @Test
    fun shouldRemoveTheEmptyFolderOfADeletedVersionInAnotherFolder(@TempDir base: File) {
        val kept = file(base, "Movies/A/Arapef (2009) {tmdb-1}/Arapef (2009) {tmdb-1}.1080p.mkv", video(1080))
        val other = file(base, "Movies/A/Arapef (2009) {tmdb-1} copy/Arapef (2009) {tmdb-1}.720p.mkv", video(720))

        cleaner.processFilesFromDirectory(base.path, null, isTestRun = false)

        assertThat(kept).exists()
        assertThat(other.parentFile).doesNotExist()
        assertThat(File(base, "Movies/A")).exists()
    }
}
