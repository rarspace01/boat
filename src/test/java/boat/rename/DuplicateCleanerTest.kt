package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

internal class DuplicateCleanerTest {

    /** What the fake ffprobe says about a file, by the start of its name: null is a file it rejects. */
    private val infos = mutableMapOf<String, VideoInfo?>()

    /** Files the fake ffprobe can't read (a timeout, an I/O error), by name, with how often it fails for them. */
    private val failing = mutableMapOf<String, Int>()

    private val probe = VideoProbe { file ->
        val failures = failing[file.name] ?: 0
        if (failures > 0) {
            failing[file.name] = failures - 1
            ProbeResult.Failed("timeout after 60s")
        } else {
            (infos.entries.firstOrNull { file.name.startsWith(it.key) }?.value ?: infos[file.name])?.let { ProbeResult.Read(it) }
                ?: ProbeResult.Broken("Invalid data found when processing input")
        }
    }

    private val cleaner = DuplicateCleaner(probe, probeThreads = 2, codecWeightPercent = 100, betterCodecMarginPercent = 20)

    private fun video(codec: String = "h264", height: Int = 1080, width: Int = height * 16 / 9, bitrate: Long = 5_000_000, seconds: Double = 1500.0) =
        VideoInfo(codec, width, height, bitrate, seconds)

    /** A file, the probe knows it under its whole name. */
    private fun file(base: File, relativePath: String, info: VideoInfo? = video(), bytes: Int = 100): File =
        File(base, relativePath).apply {
            parentFile.mkdirs()
            writeBytes(ByteArray(bytes) { 'x'.code.toByte() })
            infos[name] = info
        }

    private fun run(base: File, isTestRun: Boolean = false, logFile: File? = null) =
        cleaner.processFilesFromDirectory(base.absolutePath, logFile, isTestRun)

    @Test
    fun `should group a version the rename run marked as duplicate with the plain one`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val plain = file(base, "Movies/O/Opave (2010) {tmdb-2}.1080p.x264.mkv", video(height = 1080), bytes = 100)
        val marked = file(base, "Movies/O/Opave (2010) {tmdb-2}.480p.x264.dup1.mkv", video(height = 480), bytes = 100)
        val episode = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.1080p.x264.mkv", video(height = 1080))
        val markedEpisode = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.720p.x264.dup1.mkv", video(height = 720))

        val result = run(base)

        assertThat(result.groups.map { it.keep.file }).containsExactlyInAnyOrder(plain, episode)
        assertThat(marked).doesNotExist()
        assertThat(markedEpisode).doesNotExist()
    }

    @Test
    fun `should delete the marked copy of identical versions and keep the plain name`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        // the path alone would keep the marked one, "X.dup1.mkv" sorts before "X.mkv"
        val plain = file(base, "Movies/O/Opave (2010) {tmdb-2}.mkv", video(height = 1080), bytes = 100)
        val marked = file(base, "Movies/O/Opave (2010) {tmdb-2}.dup1.mkv", video(height = 1080), bytes = 100)
        val markedSubtitle = File(marked.parentFile, "Opave (2010) {tmdb-2}.dup1.en.srt").apply { writeText("1") }
        val episode = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv", video(height = 720), bytes = 100)
        val secondMark = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.dup2.mkv", video(height = 720), bytes = 100)
        val firstMark = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.dup1.mkv", video(height = 720), bytes = 100)

        val result = run(base)

        assertThat(result.groups.map { it.keep.file }).containsExactlyInAnyOrder(plain, episode)
        assertThat(plain).exists()
        assertThat(episode).exists()
        assertThat(marked).doesNotExist()
        assertThat(firstMark).doesNotExist()
        assertThat(secondMark).doesNotExist()
        assertThat(markedSubtitle).doesNotExist()
        assertThat(File(plain.parentFile, "Opave (2010) {tmdb-2}.en.srt")).exists()
    }

    @Test
    fun `should read the duplicate mark of a file name`() {
        assertThat(DuplicateCleaner.duplicateMarkOf(File("Opave (2010) {tmdb-2}.mkv"))).isEqualTo(0)
        assertThat(DuplicateCleaner.duplicateMarkOf(File("Opave (2010) {tmdb-2}.dup1.mkv"))).isEqualTo(1)
        assertThat(DuplicateCleaner.duplicateMarkOf(File("Dobi.S01E01.1080p.dup12.mkv"))).isEqualTo(12)
        assertThat(DuplicateCleaner.duplicateMarkOf(File("Dupont.S01E01.mkv"))).isEqualTo(0)
    }

    // ---- dubbed versions

    @Test
    fun `should keep the original instead of a better dubbed version`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val original = file(base, "Movies/O/Opave (2010) {tmdb-2}.480p.mkv", video(height = 480))
        val originalSubtitle = File(original.parentFile, "Opave (2010) {tmdb-2}.480p.de.srt").apply { writeText("original") }
        val dubbed = file(base, "Movies/O/Opave (2010) {tmdb-2}.1080p.dub-de.mp4", video(height = 1080))
        val episode = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv", video(height = 480))
        val dubbedEpisode = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.1080p.dub-de.mp4", video(height = 1080))

        val result = run(base)

        assertThat(result.groups.map { it.keep.file }).containsExactlyInAnyOrder(original, episode)
        assertThat(result.groups.flatMap { it.reasons.values }).hasSize(2).allMatch { it.startsWith("dubbed (de)") }
        assertThat(dubbed).doesNotExist()
        assertThat(dubbedEpisode).doesNotExist()
        assertThat(originalSubtitle).hasContent("original")
    }

    @Test
    fun `should keep the dubbed version if the original is broken or cut off`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val broken = file(base, "Movies/O/Opave (2010) {tmdb-2}.1080p.mkv", info = null)
        val dubbed = file(base, "Movies/O/Opave (2010) {tmdb-2}.720p.dub-de.mp4", video(height = 720))
        val cutOff = file(base, "Movies/K/Kolu (2011) {tmdb-3}.1080p.mkv", video(seconds = 1000.0))
        val whole = file(base, "Movies/K/Kolu (2011) {tmdb-3}.720p.dub-de.mp4", video(height = 720, seconds = 6000.0))

        run(base)

        assertThat(dubbed).exists()
        assertThat(whole).exists()
        assertThat(broken).doesNotExist()
        assertThat(cutOff).doesNotExist()
    }

    @Test
    fun `should only move the subtitles of a dubbed version which is equally long`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        fun movie(id: Int, dubbedSeconds: Double): Pair<File, File> {
            val original = file(base, "Movies/O/Opave (2010) {tmdb-$id}.1080p.mkv", video(seconds = 6000.0))
            val dubbed = file(base, "Movies/O/Opave (2010) {tmdb-$id}.1080p.dub-de.mp4", video(seconds = dubbedSeconds))
            val subtitle = File(dubbed.parentFile, dubbed.nameWithoutExtension + ".de.srt").apply { writeText("dubbed") }
            return subtitle to File(original.parentFile, original.nameWithoutExtension + ".de.srt")
        }
        val (same, sameTarget) = movie(2, 6001.0)
        // a broadcast runs 4% faster
        val (faster, fasterTarget) = movie(3, 5760.0)

        run(base)

        assertThat(sameTarget).hasContent("dubbed")
        assertThat(fasterTarget).doesNotExist()
        assertThat(same).doesNotExist()
        assertThat(faster).doesNotExist()
    }

    @Test
    fun `should keep the better one of two dubbed versions`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        file(base, "Movies/O/Opave (2010) {tmdb-2}.720p.dub-de.mp4", video(height = 720))
        val better = file(base, "Movies/O/Opave (2010) {tmdb-2}.1080p.dub-de.mp4", video(height = 1080))

        assertThat(run(base).groups.single().keep.file).isEqualTo(better)
    }

    // ---- ranking by what the video really is

    @Test
    fun `should decide by the real resolution and not by the name`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        // no resolution in the names, the file with the bigger size is the one with the lower resolution
        val hd = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mkv", video(height = 1080), bytes = 100)
        val sd = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mp4", video(height = 480), bytes = 300)

        val result = run(base)

        assertThat(result.groups).hasSize(1)
        assertThat(result.groups.single().keep.file).isEqualTo(hd)
        assertThat(hd).exists()
        assertThat(sd).doesNotExist()
    }

    @Test
    fun `should not trust a resolution in the name that the video does not have`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val fake1080 = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x265.mkv", video(codec = "hevc", height = 480))
        val real720 = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.720p.x264.mkv", video(codec = "h264", height = 720))

        run(base)

        assertThat(real720).exists()
        assertThat(fake1080).doesNotExist()
    }

    @Test
    fun `should treat a cropped widescreen picture as its resolution class`() {
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", 1920, 800, null, null))).isEqualTo(1080)
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", 1280, 536, null, null))).isEqualTo(720)
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", 3840, 2160, null, null))).isEqualTo(2160)
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", 720, 576, null, null))).isEqualTo(576)
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", 640, 480, null, null))).isEqualTo(480)
        assertThat(DuplicateCleaner.resolutionClassOf(VideoInfo("h264", null, null, null, null))).isEqualTo(0)
    }

    // ---- the same resolution: the bitrate in terms of what the codec needs for the same quality

    private fun keptOf(tempDir: Path, weight: Int, margin: Int, a: VideoInfo, b: VideoInfo): String {
        val base = File(tempDir.toFile(), "case${System.nanoTime()}")
        val first = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", a)
        val second = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", b)
        DuplicateCleaner(probe, 2, weight, margin).processFilesFromDirectory(base.absolutePath, null, false)
        return when {
            first.exists() && !second.exists() -> "first"
            second.exists() && !first.exists() -> "second"
            else -> "?"
        }
    }

    @Test
    fun `a hevc file is worth about twice its bitrate in h264`(@TempDir tempDir: Path) {
        val h264 = video(codec = "h264", bitrate = 4_000_000)

        // without a margin: hevc needs 55 percent of the bitrate of h264 for the same quality, 2.2 Mbit/s are 4 Mbit/s of h264
        assertThat(keptOf(tempDir, 100, 0, video(codec = "hevc", bitrate = 2_500_000), h264)).isEqualTo("first")
        assertThat(keptOf(tempDir, 100, 0, video(codec = "hevc", bitrate = 2_000_000), h264)).isEqualTo("second")
        assertThat(keptOf(tempDir, 100, 0, video(codec = "hevc", bitrate = 4_000_000), h264)).isEqualTo("first")
    }

    @Test
    fun `the better codec stays against up to 20 percent more quality bitrate`(@TempDir tempDir: Path) {
        // hevc 2.0 Mbit/s = 3.64 Mbit/s of h264; with the margin it counts 4.36 against the h264 file
        val hevc = video(codec = "hevc", bitrate = 2_000_000)

        assertThat(keptOf(tempDir, 100, 20, hevc, video(codec = "h264", bitrate = 4_000_000))).isEqualTo("first")
        assertThat(keptOf(tempDir, 100, 20, hevc, video(codec = "h264", bitrate = 4_300_000))).isEqualTo("first")
        // above the margin the higher bitrate wins even with the older codec
        assertThat(keptOf(tempDir, 100, 20, hevc, video(codec = "h264", bitrate = 4_500_000))).isEqualTo("second")
        assertThat(keptOf(tempDir, 100, 20, hevc, video(codec = "h264", bitrate = 9_000_000))).isEqualTo("second")
        // without the margin the same file already loses at 4 Mbit/s
        assertThat(keptOf(tempDir, 100, 0, hevc, video(codec = "h264", bitrate = 4_000_000))).isEqualTo("second")
    }

    @Test
    fun `every generation of the codec has the head start`(@TempDir tempDir: Path) {
        // hevc 4 Mbit/s = 7.27 of h264; xvid is two generations behind: the head start is 44 percent, 10.5 are needed
        val hevc = video(codec = "hevc", bitrate = 4_000_000)

        assertThat(keptOf(tempDir, 100, 20, hevc, video(codec = "mpeg4", bitrate = 19_000_000))).isEqualTo("first")
        assertThat(keptOf(tempDir, 100, 20, hevc, video(codec = "mpeg4", bitrate = 21_000_000))).isEqualTo("second")
        // the same generation (av1, hevc) has no head start: the quality bitrate decides
        assertThat(keptOf(tempDir, 100, 20, video(codec = "av1", bitrate = 3_000_000), video(codec = "hevc", bitrate = 3_000_000))).isEqualTo("first")
        assertThat(keptOf(tempDir, 100, 20, video(codec = "av1", bitrate = 2_000_000), video(codec = "hevc", bitrate = 3_000_000))).isEqualTo("second")
    }

    @Test
    fun `the better codec never wins with less bitrate than the other needs`(@TempDir tempDir: Path) {
        assertThat(keptOf(tempDir, 100, 20, video(codec = "h264", bitrate = 3_000_000), video(codec = "hevc", bitrate = 3_000_000))).isEqualTo("second")
        // an old xvid file needs nearly twice the bitrate of h264: 20 Mbit/s are 10.5 Mbit/s of h264
        assertThat(keptOf(tempDir, 100, 20, video(codec = "mpeg4", bitrate = 20_000_000), video(codec = "h264", bitrate = 5_000_000))).isEqualTo("first")
        assertThat(keptOf(tempDir, 100, 20, video(codec = "mpeg4", bitrate = 8_000_000), video(codec = "h264", bitrate = 5_000_000))).isEqualTo("second")
    }

    @Test
    fun `the weight takes the codec efficiency out of the comparison step by step`(@TempDir tempDir: Path) {
        val hevc = video(codec = "hevc", bitrate = 2_000_000)
        val h264 = video(codec = "h264", bitrate = 3_000_000)

        // without a margin: hevc has 2.0 / 0.55 = 3.6 of h264 against 3.0; at half the weight 2.0 / 0.55^0.5 = 2.7
        assertThat(keptOf(tempDir, 100, 0, hevc, h264)).isEqualTo("first")
        assertThat(keptOf(tempDir, 50, 0, hevc, h264)).isEqualTo("second")
        assertThat(keptOf(tempDir, 0, 0, hevc, h264)).isEqualTo("second")
        assertThat(keptOf(tempDir, 0, 0, video(codec = "hevc", bitrate = 4_000_000), video(codec = "h264", bitrate = 4_000_000))).isEqualTo("first")
    }

    @Test
    fun `the order of several versions is consistent`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val hevc = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(codec = "hevc", bitrate = 3_000_000))
        val h264 = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", video(codec = "h264", bitrate = 5_500_000))
        val mpeg4 = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.avi", video(codec = "mpeg4", bitrate = 8_000_000))

        val result = run(base)

        // hevc 3.0 / 0.55 * 1.2 = 6.5 > h264 5.5 > mpeg4 8.0 / 1.9 = 4.2
        assertThat(result.groups.single().keep.file).isEqualTo(hevc)
        assertThat(result.groups.single().remove.map { it.file }).containsExactly(h264, mpeg4)
    }

    @Test
    fun `should not decide groups with a codec it does not know`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val known = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(codec = "h264"))
        val odd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", video(codec = "prores"))

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups.single().reason).contains("codec is not known").contains("prores")
        assertThat(listOf(known, odd)).allMatch { it.exists() }
    }

    @Test
    fun `codecs belong to generations`() {
        assertThat(DuplicateCleaner.codecGenerationOf("av1")).isEqualTo(2)
        assertThat(DuplicateCleaner.codecGenerationOf("hevc")).isEqualTo(2)
        assertThat(DuplicateCleaner.codecGenerationOf("vp9")).isEqualTo(2)
        assertThat(DuplicateCleaner.codecGenerationOf("h264")).isEqualTo(1)
        assertThat(DuplicateCleaner.codecGenerationOf("vc1")).isEqualTo(1)
        assertThat(DuplicateCleaner.codecGenerationOf("mpeg4")).isEqualTo(0)
        assertThat(DuplicateCleaner.codecGenerationOf("mpeg2video")).isEqualTo(0)
    }

    @Test
    fun `the codecs which ffprobe names are known with their efficiency`() {
        assertThat(DuplicateCleaner.bitrateNeededByCodec("h264")).isEqualTo(1.0)
        assertThat(DuplicateCleaner.bitrateNeededByCodec("HEVC")).isLessThan(1.0)
        assertThat(DuplicateCleaner.bitrateNeededByCodec("av1")).isLessThan(DuplicateCleaner.bitrateNeededByCodec("hevc")!!)
        assertThat(DuplicateCleaner.bitrateNeededByCodec("mpeg4")).isGreaterThan(1.0)
        assertThat(DuplicateCleaner.bitrateNeededByCodec("mpeg2video")).isGreaterThan(DuplicateCleaner.bitrateNeededByCodec("mpeg4")!!)
        assertThat(DuplicateCleaner.bitrateNeededByCodec("unknown")).isNull()
        assertThat(DuplicateCleaner.bitrateNeededByCodec(null)).isNull()
    }

    @Test
    fun `the resolution counts before bitrate and codec`(@TempDir tempDir: Path) {
        listOf(0, 50, 100).forEach { weight ->
            val base = File(tempDir.toFile(), "weight$weight")
            val hd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(height = 1080, codec = "h264", bitrate = 1_000_000))
            val sd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", video(height = 480, codec = "hevc", bitrate = 9_000_000))

            DuplicateCleaner(probe, 2, weight, 20).processFilesFromDirectory(base.absolutePath, null, false)

            assertThat(hd).describedAs("weight $weight").exists()
            assertThat(sd).describedAs("weight $weight").doesNotExist()
        }
    }

    @Test
    fun `should keep exactly one of identical versions`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val first = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv")
        val second = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4")

        run(base)

        assertThat(listOf(first, second).count { it.exists() }).isEqualTo(1)
    }

    // ---- groups which are not decided

    @Test
    fun `should not decide groups with versions of different length`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val full = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mkv", video(seconds = 3000.0))
        val cut = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mp4", video(height = 480, seconds = 1500.0))
        val log = File(base, "duplicates.log")

        val result = run(base, logFile = log)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups).hasSize(1)
        assertThat(result.unsureGroups.single().reason).contains("not equally long").contains("0:50:00").contains("0:25:00")
        assertThat(full).exists()
        assertThat(cut).exists()
        assertThat(log.readText()).contains("UNSURE series {tvdb-334824} S01E01: the versions are not equally long")
    }

    @Test
    fun `should decide versions which differ in length by a few percent`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        // 24 and 25 frames per second
        val a = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(height = 1080, seconds = 8880.0))
        val b = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", video(height = 720, seconds = 8520.0))

        val result = run(base)

        assertThat(result.groups).hasSize(1)
        assertThat(a).exists()
        assertThat(b).doesNotExist()
    }

    @Test
    fun `should read every file and not keep a version by its size`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val big = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(height = 480), bytes = 400)
        val small = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", video(height = 1080), bytes = 100)

        val result = run(base)

        assertThat(result.probeStats.files).isEqualTo(2)
        assertThat(result.groups.single().keep.file).isEqualTo(small)
        assertThat(big).doesNotExist()
        assertThat(small).exists()
    }

    @Test
    fun `should not decide episodes with different titles`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Series-Shows/B/Bogabo {tvdb-77084}/Season 1/Bogabo TAS.S01E02.1080p.mp4", video(height = 1080, seconds = 1500.0))
        val b = file(base, "Series-Shows/B/Bogabo {tvdb-77084}/Season 1/The Nuk Bogabo Apuziperot.S01E02.1080p.mp4", video(height = 720, seconds = 1490.0))
        val c = file(base, "Series-Shows/C/The Cike Gofe {tvdb-447357}/Season 1/The.Cike.Gofe.S01E01.mkv", video(height = 1080))
        val d = file(base, "Series-Shows/C/The Cike Gofe {tvdb-447357}/Season 1/Cike Gofe.S01E01.mp4", video(height = 720))

        val result = run(base)

        assertThat(result.groups.map { it.key }).containsExactly("series {tvdb-447357} S01E01")
        assertThat(result.unsureGroups.single().reason).contains("different titles")
        assertThat(a).exists()
        assertThat(b).exists()
        assertThat(c).exists()
        assertThat(d).doesNotExist()
    }

    @Test
    fun `should decide episodes with different titles which are equally long`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Series-Shows/B/Bogabo {tvdb-77084}/Season 1/Bogabo - Nuk Apuziperot.S01E19.mkv", video(height = 720, seconds = 1420.0))
        val b = file(base, "Series-Shows/B/Bogabo {tvdb-77084}/Season 1/Bogabo.S01E19.mkv", video(height = 1080, seconds = 1421.5))

        val result = run(base)

        assertThat(result.unsureGroups).isEmpty()
        assertThat(a).doesNotExist()
        assertThat(b).exists()
    }

    @Test
    fun `should not decide a sequel which is equally long`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Series-Shows/B/Bogabo {tvdb-77084}/Season 1/Bogabo.S01E02.mkv", video(height = 720, seconds = 1420.0))
        val b = file(base, "Series-Shows/B/Bogabo {tvdb-77084}/Season 1/Bogabo Nuk Apuziperot.S01E02.mkv", video(height = 1080, seconds = 1420.0))

        val result = run(base)

        assertThat(result.unsureGroups.single().reason).contains("different titles")
        assertThat(a).exists()
        assertThat(b).exists()
    }

    @Test
    fun `should take spellings of a title and a left out possessive as the same`() {
        fun differ(vararg titles: String) = DuplicateCleaner.haveDifferentTitles(titles.map { File("$it.S06E06.mkv") })

        assertThat(differ("Bogabos Nuk of D.O.B.I", "Bogabos Nuk Of DOBI", "Nuk of DOBI", "Bogabo's Nuk of DOBI")).isFalse()
        assertThat(differ("Nuk of DOBI", "Cike of DOBI")).isTrue()
        assertThat(differ("Bogabo Nuk of DOBI", "Nuk of DOBI")).isTrue()
        assertThat(differ("Bogabos Dobi", "Dobi")).isTrue()
        assertThat(differ("Nuk Cike Tag", "Nuk Cike The Apuziperot Gofe")).isFalse()
        assertThat(differ("Nuk Cike Tag", "Nuk Cike The Apuziperot Dobi")).isTrue()
        assertThat(differ("Nuk Cike Tag", "Nuk Dobi The Apuziperot Gofe")).isTrue()
        assertThat(differ("}{serie}{ Bogabo Dobi", "Bogabo Dobi")).isFalse()
        assertThat(differ("{serie} Bogabo Dobi", "Bogabo.Dobi")).isFalse()
        assertThat(differ("}{serie}{ Bogabo Dobi", "Cike Dobi")).isTrue()
    }

    @Test
    fun `should take a country, words in front of the title of the show and a digit in an abbreviation as the same title`() {
        fun differ(folder: String, vararg titles: String) =
            DuplicateCleaner.haveDifferentTitles(titles.map { File("Series-Shows/B/$folder/Season 1/$it.S01E01.mkv") })

        assertThat(differ("Bogabo (US) {tvdb-1}", "Bogabo US", "Bogabo")).isFalse()
        assertThat(differ("Bogabo {tvdb-1}", "Bogabo UK", "Bogabo")).isFalse()
        // the creator or the franchise in front of the title of the show
        assertThat(differ("Dobi (2001) {tvdb-2}", "Nuk Cikes Dobi", "Dobi")).isFalse()
        assertThat(differ("Dobi {tvdb-2}", "Gofe Wars Dobi", "Dobi")).isFalse()
        assertThat(differ("Bogabo Deep Space Nine {tvdb-3}", "Bogabo DS9", "Bogabo Deep Space Nine")).isFalse()
        // words behind the title are a sequel or a season
        assertThat(differ("Dobi {tvdb-2}", "Dobi III", "Dobi")).isTrue()
        assertThat(differ("Dobi {tvdb-2}", "Dobi - OAV", "Dobi")).isTrue()
        // words in front of a title which is not the one of the show
        assertThat(differ("Nuk Dobi {tvdb-2}", "Gofe Dobi", "Dobi")).isTrue()
        assertThat(differ("Bogabo Deep Space Nine {tvdb-3}", "Bogabo DS8", "Bogabo Deep Space Nine")).isTrue()
    }

    @Test
    fun `should take numerals and a title cut off at a dash as the same title`() {
        fun differ(folder: String, vararg titles: String) =
            DuplicateCleaner.haveDifferentTitles(titles.map { File("Series-Shows/B/$folder/Season 1/$it.S01E01.mkv") })

        assertThat(differ("Dobi III {tvdb-1}", "Dobi III", "Dobi the Third")).isFalse()
        assertThat(differ("Dobi {tvdb-1}", "Dobi 2nd Nuk", "Dobi II Nuk", "Dobi Second Nuk")).isFalse()
        assertThat(differ("Dobi III {tvdb-1}", "Dobi III", "Dobi III Part II", "Dobi the Third")).isTrue()
        assertThat(differ("Bogabo Nuk-0 {tvdb-2}", "Bogabo Nuk-0", "Bogabo Nuk")).isFalse()
        assertThat(differ("Bogabo Nuk-0 {tvdb-2}", "Bogabo Nuk-0", "Bogabo")).isTrue()
        // a dash between spaces is an alternative title or a sequel, not a cut
        assertThat(differ("Bogabo {tvdb-2}", "Bogabo - OAV", "Bogabo")).isTrue()
    }

    @Test
    fun `should take titles which are both official names of the show as the same`() {
        fun differ(folder: String, names: List<String>, vararg titles: String) =
            DuplicateCleaner.differentTitlesOf(titles.map { File("Series-Shows/B/$folder/Season 1/$it.S01E01.mkv") }, names).size > 1

        assertThat(differ("Hrefib {tvdb-1}", listOf("Hrefib", "Hrefib, M.D."), "Hrefib", "Hrefib MD")).isFalse()
        assertThat(differ("Re Cike, Nuk Dobi {tvdb-2}", listOf("Re:Cike - Nuk Dobi", "Re:Cike kara Gofe Tag"), "Re Cike, Nuk Dobi", "Re Cike kara Gofe Tag")).isFalse()
        assertThat(differ("Hrefib {tvdb-1}", emptyList(), "Hrefib", "Hrefib MD")).isTrue()
        assertThat(differ("Hrefib {tvdb-1}", listOf("Hrefib", "Hrefib, M.D."), "Hrefib", "Hrefib Apuziperot")).isTrue()
        // the title and the original one joined by a dash
        assertThat(differ("Gofe on Tag {tvdb-4}", listOf("Gofe on Tag", "Nuk no Cike"), "Gofe on Tag", "Gofe on Tag - Nuk no Cike")).isFalse()
        assertThat(differ("Gofe on Tag {tvdb-4}", listOf("Gofe on Tag", "Nuk no Cike"), "Gofe on Tag", "Gofe on Tag - OVA")).isTrue()
        // a sequel or a part the database lists as a name of the show is another work
        assertThat(differ("Dobi {tvdb-3}", listOf("Dobi", "Dobi III"), "Dobi III", "Dobi")).isTrue()
        assertThat(differ("Dobi Nuk Final {tvdb-3}", listOf("Dobi Nuk Final", "Dobi Nuk"), "Dobi Nuk", "Dobi Nuk Final")).isTrue()
        assertThat(differ("Dobi III {tvdb-3}", listOf("Dobi III", "Dobi"), "Dobi III", "Dobi")).isTrue()
    }

    @Test
    fun `should decide the equally long versions of an episode with the title and the original one`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val dir = "Series-Shows/G/Gofe on Tag {tvdb-267440}/Season 2"
        val a = file(base, "$dir/Gofe on Tag.S02E07.720p.x265.mkv", video(codec = "hevc", height = 720, seconds = 1420.0))
        val b = file(base, "$dir/Gofe on Tag.S02E07.1080p.x265.mkv", video(codec = "hevc", seconds = 1421.0))
        val c = file(base, "$dir/Gofe on Tag - Nuk no Cike.S02E07.1080p.x265.mkv", video(codec = "hevc", seconds = 2600.0))
        val cleaner = DuplicateCleaner(
            probe, probeThreads = 2, codecWeightPercent = 100, betterCodecMarginPercent = 20,
            showNames = ShowNames { listOf("Gofe on Tag", "Nuk no Cike") },
        )

        val result = cleaner.processFilesFromDirectory(base.absolutePath, null, false)

        // not "different titles": the lengths decide, the equally long versions are the same content
        assertThat(result.unsureGroups.single().reason).contains("not equally long")
        assertThat(a).doesNotExist()
        assertThat(b).exists()
        assertThat(c).exists()
    }

    @Test
    fun `should decide episodes whose titles are official names of the show`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Series-Shows/H/Hrefib {tvdb-73255}/Season 1/Hrefib MD.S01E02.avi", video(codec = "mpeg4", height = 480, seconds = 2600.0))
        val b = file(base, "Series-Shows/H/Hrefib {tvdb-73255}/Season 1/Hrefib.S01E02.1080p.x265.mkv", video(codec = "hevc", seconds = 2610.0))
        val asked = mutableListOf<String>()
        val cleaner = DuplicateCleaner(
            probe, probeThreads = 2, codecWeightPercent = 100, betterCodecMarginPercent = 20,
            showNames = ShowNames { id -> asked.add(id); listOf("Hrefib", "Hrefib, M.D.") },
        )

        val result = cleaner.processFilesFromDirectory(base.absolutePath, null, false)

        assertThat(asked).containsExactly("tvdb-73255")
        assertThat(result.unsureGroups).isEmpty()
        assertThat(a).doesNotExist()
        assertThat(b).exists()
    }

    @Test
    fun `should decide versions of an episode which differ in length by up to 25 percent but not a double episode`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mkv", video(height = 1080, seconds = 2800.0))
        val b = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mp4", video(height = 720, seconds = 2700.0))
        val c = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E02.mkv", video(height = 1080, seconds = 2900.0))
        val d = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E02.mp4", video(height = 720, seconds = 1500.0))

        val result = run(base)

        assertThat(result.groups.map { it.key }).containsExactly("series {tvdb-334824} S01E01")
        assertThat(result.unsureGroups.map { it.key }).containsExactly("series {tvdb-334824} S01E02")
        assertThat(a).exists()
        assertThat(b).doesNotExist()
        assertThat(c).exists()
        assertThat(d).exists()
    }

    @Test
    fun `should not decide episodes whose numbering is shifted against another release`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val dir = "Series-Shows/C/Cotobebuf {tvdb-94571}/Season 6"
        // the x264 release has the episodes in another order: its E01 is the E02 of the other release
        val mkv1 = file(base, "$dir/Cotobebuf.S06E01.mkv", video(codec = "hevc", seconds = 1650.0))
        val x2641 = file(base, "$dir/Cotobebuf.S06E01.1080p.x264.mkv", video(seconds = 1710.0))
        val mkv2 = file(base, "$dir/Cotobebuf.S06E02.mkv", video(codec = "hevc", seconds = 1710.0))
        val x2642 = file(base, "$dir/Cotobebuf.S06E02.1080p.x264.mkv", video(seconds = 1650.0))

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups.map { it.key }).containsExactlyInAnyOrder("series {tvdb-94571} S06E01", "series {tvdb-94571} S06E02")
        assertThat(result.unsureGroups.first().reason).contains("numbering is probably shifted")
        listOf(mkv1, x2641, mkv2, x2642).forEach { assertThat(it).exists() }
    }

    @Test
    fun `should not suspect the numbering if one release is longer by the same in both episodes`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val dir = "Series-Shows/C/Cotobebuf {tvdb-94571}/Season 4"
        // the 2160p release has a longer intro, its E02 is by chance as long as the E06 of the other one
        val worse = listOf(3517.0 to 2, 3711.0 to 6).map { (seconds, episode) -> file(base, "$dir/Cotobebuf.S04E0$episode.mkv", video(seconds = seconds)) }
        val better = listOf(3713.0 to 2, 3913.0 to 6).map { (seconds, episode) ->
            file(base, "$dir/Cotobebuf.S04E0$episode.2160p.h265.mkv", video(codec = "hevc", height = 2160, seconds = seconds))
        }

        val result = run(base)

        assertThat(result.unsureGroups).isEmpty()
        assertThat(better).allMatch { it.isFile }
        assertThat(worse).noneMatch { it.isFile }
    }

    @Test
    fun `should offer to delete the worse versions if the numbering is only suspected`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val dir = "Series-Shows/C/Cotobebuf {tvdb-94571}/Season 6"
        listOf(1854.0 to 4, 1688.0 to 6).forEach { (seconds, episode) -> file(base, "$dir/Cotobebuf.S06E0$episode.x265.mkv", video(height = 720, seconds = seconds)) }
        listOf(1687.0 to 4, 1619.0 to 6).forEach { (seconds, episode) -> file(base, "$dir/Cotobebuf.S06E0$episode.x264.mkv", video(seconds = seconds)) }

        val solutions = run(base, isTestRun = true).unsureGroups.map { it.solutions.single() }

        assertThat(solutions).hasSize(2).allMatch { it.label == UnsureSolution.DELETE_WORSE }
        assertThat(solutions.flatMap { it.group.remove }).allMatch { "x265" in it.file.name }
    }

    @Test
    fun `should take a much shorter episode for incomplete if the longest one is not several episodes`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val dir = "Series-Shows/B/Bogabo {tvdb-1}/Season 3"
        val whole = file(base, "$dir/Bogabo.S03E01.1080p.mkv", video(seconds = 2599.0))
        val part = file(base, "$dir/Bogabo.S03E01.720p.mkv", video(height = 360, seconds = 1060.0))
        fun runWith(minutes: Double?) = DuplicateCleaner(probe, probeThreads = 1, runtimeLookup = { _, _, _ -> minutes }).findDuplicates(base.path)

        // the runtime of the slot with the ads
        assertThat(runWith(60.0).groups.single().remove.map { it.file }).containsExactly(part)
        val unsure = runWith(null).unsureGroups.single()
        assertThat(unsure.work).isEqualTo("series {tvdb-1}")
        assertThat(unsure.solutions.associate { it.label to it.group.remove.map { version -> version.file } })
            .isEqualTo(mapOf(UnsureSolution.DELETE_SHORTER to listOf(part), UnsureSolution.DELETE_LONGER to listOf(whole)))
        // the longer one is the wrong one if the other one has the official length
        val tooLong = runWith(18.0).unsureGroups.single().solutions.single()
        assertThat(tooLong.label).isEqualTo(UnsureSolution.DELETE_LONGER_THAN_OFFICIAL)
        assertThat(tooLong.group.remove.map { it.file }).containsExactly(whole)
    }

    @Test
    fun `should offer to delete the files of each title and leave the extras out`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val dir = "Series-Shows/B/Bogabo Nuk {tvdb-1}"
        val first = file(base, "$dir/Season 1/Bogabo Nuk.S01E02.mkv", video(seconds = 1348.0))
        val second = file(base, "$dir/Season 1/The New Apuziperot.S01E02.mkv", video(seconds = 1277.0))
        file(base, "$dir/Featurettes/Deleted Scenes - S01E02 Dobi - Scene 1.mkv", video(height = 480, seconds = 96.0))

        val unsure = run(base).unsureGroups.single()

        assertThat(unsure.files).containsExactlyInAnyOrder(first, second)
        assertThat(unsure.solutions.associate { it.label to it.group.remove.single().file }).isEqualTo(
            mapOf("Delete the files of 'Bogabo Nuk'" to first, "Delete the files of 'The New Apuziperot'" to second)
        )
    }

    @Test
    fun `should not take equally long episodes or truncated files for shifted numbering`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val dir = "Series-Shows/F/Fecorisu {tvdb-73871}/Season 2"
        // a cartoon: every episode is about 22:32, the avi is a PAL version
        (1..3).forEach { file(base, "$dir/Fecorisu.S02E0$it.1080p.x264.mkv", video(seconds = 1352.0 + it)) }
        (1..3).forEach { file(base, "$dir/Fecorisu.S02E0$it.avi", video(codec = "mpeg4", height = 480, seconds = 1295.0)) }
        val full = file(base, "$dir/Fecorisu.S02E04.mkv", video(seconds = 1300.0))
        val sample = file(base, "$dir/Fecorisu.S02E04.mp4", video(seconds = 129.0))
        file(base, "$dir/Fecorisu.S02E05.mkv", video(seconds = 1300.0))
        file(base, "$dir/Fecorisu.S02E05.mp4", video(seconds = 129.0))

        val result = run(base)

        assertThat(result.unsureGroups.filter { it.reason.contains("shifted") }).isEmpty()
        assertThat(result.groups.map { it.key }).contains("series {tvdb-73871} S02E04", "series {tvdb-73871} S02E05")
        assertThat(full).exists()
        assertThat(sample).doesNotExist()
    }

    @Test
    fun `should not take an equally long episode of the same release for shifted numbering`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val dir = "Series-Shows/B/Bogabo {tvdb-80379}/Season 5"
        // E20 and E22 of the mkv release are equally long by chance, the avi is a PAL version
        val mkv = file(base, "$dir/Bogabo.S05E20.mkv", video(seconds = 1301.0))
        val avi = file(base, "$dir/Bogabo.S05E20.avi", video(codec = "mpeg4", height = 480, seconds = 1250.0))
        file(base, "$dir/Bogabo.S05E22.mkv", video(seconds = 1301.5))
        file(base, "$dir/Bogabo.S05E22.avi", video(codec = "mpeg4", height = 480, seconds = 1262.0))

        val result = run(base)

        assertThat(result.unsureGroups).isEmpty()
        assertThat(result.groups.map { it.key }).containsExactlyInAnyOrder("series {tvdb-80379} S05E20", "series {tvdb-80379} S05E22")
        assertThat(mkv).exists()
        assertThat(avi).doesNotExist()
    }

    @Test
    fun `should decide the equally long versions of a group which is not decided because of the lengths`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        // two encodings of the extended cut, 7 seconds apart, and the theatrical cut
        val extended = file(base, "Movies/A/Arapef (2002) {tmdb-121}.2160p.x265.mkv", video(codec = "hevc", height = 2160, seconds = 14132.0))
        val extendedWorse = file(base, "Movies/A/Arapef (2002) {tmdb-121}.1080p.x264.mkv", video(seconds = 14125.0))
        val theatrical = file(base, "Movies/A/Arapef (2002) {tmdb-121}.1080p.x264.mp4", video(seconds = 13429.0))
        // two encodings of an episode and one which is as long as two episodes
        val dir = "Series-Shows/I/Isatuno {tvdb-71361}/Season 1"
        val episode = file(base, "$dir/Isatuno.S01E29.x265.mkv", video(codec = "hevc", seconds = 1454.0))
        val episodeWorse = file(base, "$dir/Isatuno.S01E29.avi", video(codec = "mpeg4", height = 480, seconds = 1454.0))
        val shorter = file(base, "$dir/Isatuno.S01E29.ogm", video(codec = "mpeg4", height = 480, seconds = 2830.0))

        val result = run(base)

        assertThat(result.groups.map { it.keep.file }).containsExactlyInAnyOrder(extended, episode)
        assertThat(result.groups.first().reasons.values.single()).contains("other versions are not decided")
        assertThat(result.unsureGroups.map { it.files.toSet() }).containsExactlyInAnyOrder(setOf(extended, theatrical), setOf(episode, shorter))
        assertThat(result.unsureGroups).allSatisfy { assertThat(it.reason).contains("not equally long") }
        assertThat(extendedWorse).doesNotExist()
        assertThat(episodeWorse).doesNotExist()
        listOf(extended, theatrical, episode, shorter).forEach { assertThat(it).exists() }
    }

    @Test
    fun `should treat Reki & Mugol and Reki and Mugol as the same title`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        file(base, "Series-Shows/R/Reki and Mugol {tvdb-275274}/Season 1/Reki & Mugol.S01E01.mkv", video(height = 1080))
        val sd = file(base, "Series-Shows/R/Reki and Mugol {tvdb-275274}/Season 1/Reki and Mugol.S01E01.mp4", video(height = 480))

        val result = run(base)

        assertThat(result.groups).hasSize(1)
        assertThat(sd).doesNotExist()
    }

    @Test
    fun `should delete a broken file which ffprobe cannot read and a version shorter than 80 percent`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val good = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mkv", video(seconds = 3000.0))
        val partial = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.mp4", video(seconds = 2000.0))
        val stub = file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.avi", null, bytes = 265)
        val log = File(base, "duplicates.log")

        val result = run(base, logFile = log)

        assertThat(result.groups.single().keep.file).isEqualTo(good)
        assertThat(good).exists()
        assertThat(partial).doesNotExist()
        assertThat(stub).doesNotExist()
        assertThat(log.readText()).contains("incomplete, shorter than 80% of the longest version").contains("broken file, not readable")
    }

    @Test
    fun `should not delete broken files if nothing else is readable`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", null, bytes = 200)
        val b = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", null, bytes = 200)

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups).hasSize(1)
        assertThat(a).exists()
        assertThat(b).exists()
    }

    @Test
    fun `should not delete a file which ffprobe could not read because of a timeout or an I-O error`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(height = 1080))
        val b = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", video(height = 2160))
        failing[b.name] = 2

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups.single().reason).contains("could not read").contains("timeout")
        assertThat(a).exists()
        assertThat(b).exists()
    }

    @Test
    fun `should read a file once more which could not be read the first time`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(height = 1080))
        val b = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", video(height = 2160))
        failing[b.name] = 1

        val result = run(base)

        assertThat(result.groups.single().keep.file).isEqualTo(b)
        assertThat(a).doesNotExist()
        assertThat(b).exists()
        assertThat(result.probeStats.failed).isZero()
    }

    @Test
    fun `should only delete a file as broken which ffprobe rejects both times`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val good = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video())
        val broken = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", null)
        // a timeout first, then rejected: once is not enough
        failing[broken.name] = 1

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups).hasSize(1)
        assertThat(good).exists()
        assertThat(broken).exists()
    }

    private fun withRuntime(vararg minutes: Pair<String, Double>) = DuplicateCleaner(
        probe, probeThreads = 2, codecWeightPercent = 100, betterCodecMarginPercent = 20,
        runtimeLookup = RuntimeLookup { id, season, episode -> minutes.toMap()["$id S$season E$episode"] },
    )

    @Test
    fun `should decide versions which differ in length if both match the official runtime`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Series-Shows/H/Hrefib {tvdb-79501}/Season 3/Hrefib.S03E15.1080p.x265.mkv", video(codec = "hevc", seconds = 2489.0))
        val b = file(base, "Series-Shows/H/Hrefib {tvdb-79501}/Season 3/Hrefib.S03E15.xvid.avi", video(codec = "mpeg4", height = 360, seconds = 2369.0))

        val result = withRuntime("tvdb-79501 S3 E15" to 41.0).processFilesFromDirectory(base.path, null, false)

        assertThat(result.groups.single().keep.file).isEqualTo(a)
        assertThat(b).doesNotExist()
    }

    @Test
    fun `should delete the version shorter than the official runtime`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val good = file(base, "Series-Shows/H/Hrefib {tvdb-79501}/Season 1/Hrefib.S01E01.mkv", video(seconds = 2600.0))
        val partial = file(base, "Series-Shows/H/Hrefib {tvdb-79501}/Season 1/Hrefib.S01E01.mp4", video(seconds = 1500.0))

        withRuntime("tvdb-79501 S1 E1" to 43.0).processFilesFromDirectory(base.path, null, false)

        assertThat(good).exists()
        assertThat(partial).doesNotExist()
    }

    @Test
    fun `should not decide if a version is longer than the official runtime`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val episode = file(base, "Series-Shows/N/Nikulo {tvdb-78857}/Season 1/Nikulo.S01E28.avi", video(seconds = 1329.0))
        val merged = file(base, "Series-Shows/N/Nikulo {tvdb-78857}/Season 1/Nikulo.S01E28.mkv", video(seconds = 7602.0))

        val result = withRuntime("tvdb-78857 S1 E28" to 22.0).processFilesFromDirectory(base.path, null, false)

        assertThat(result.unsureGroups.single().reason).contains("longer than the official runtime")
        assertThat(episode).exists()
        assertThat(merged).exists()
    }

    @Test
    fun `should fall back to the lengths without a runtime or if no version matches it`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(seconds = 8880.0))
        file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", video(seconds = 6000.0))

        val unknown = withRuntime().processFilesFromDirectory(base.path, null, true)
        val noMatch = withRuntime("tmdb-27205 Snull Enull" to 60.0).processFilesFromDirectory(base.path, null, true)

        assertThat(unknown.unsureGroups).hasSize(1)
        assertThat(noMatch.unsureGroups).hasSize(1)
    }

    @Test
    fun `should delete a large file which ffprobe cannot read if a version is readable`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val good = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(), bytes = 1_500_000)
        val broken = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", null, bytes = 2_000_000)
        val log = File(base, "duplicates.log")

        val result = run(base, logFile = log)

        assertThat(result.groups.single().keep.file).isEqualTo(good)
        assertThat(result.unsureGroups).isEmpty()
        assertThat(result.probeStats.failed).isEqualTo(1)
        assertThat(good).exists()
        assertThat(broken).doesNotExist()
        assertThat(log.readText()).contains("broken file, not readable")
    }

    @Test
    fun `should compare the versions of a movie whose title holds the word of an extra`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Movies/B/The Bogabo Interview (2014) {tmdb-3}.1080p.mkv", video(height = 1080))
        val b = file(base, "Movies/B/The Bogabo Interview (2014) {tmdb-3}.480p.avi", video(height = 480, codec = "mpeg4"))

        run(base)

        assertThat(a).exists()
        assertThat(b).doesNotExist()
    }

    @Test
    fun `should not decide groups if the length is not known`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video())
        val b = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mp4", VideoInfo("h264", 1920, 1080, 1_000_000, null))

        val result = run(base)

        assertThat(result.unsureGroups.single().reason).contains("length")
        assertThat(listOf(a, b)).allMatch { it.exists() }
    }

    // ---- what is not compared

    @Test
    fun `should not touch other movies parts extras files without id and files which are no video`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val files = listOf(
            file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.mkv"),
            file(base, "Movies/D/Daca (2021) {tmdb-438631}.720p.x264.mkv"),
            // two parts of one movie are two files
            file(base, "Movies/K/Kofo Bubi (2003) {tmdb-24}.1080p.x264 - pt1.mkv"),
            file(base, "Movies/K/Kofo Bubi (2003) {tmdb-24}.720p.x264 - pt2.mkv"),
            // not renamed, no id
            file(base, "Movies/M/Minuzu.1999.1080p.mkv"),
            file(base, "Movies/M/Minuzu.1999.720p.mkv"),
            // extras and samples keep their names
            file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.sample.mkv"),
            // no video
            file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.nfo"),
            file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.720p.x264.srt"),
        )

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups).isEmpty()
        assertThat(files).allMatch { it.exists() }
        // only files which could be duplicates are read
        assertThat(result.probeStats.files).isEqualTo(0)
    }

    @Test
    fun `should find duplicates in different folders of the movies`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val a = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(height = 1080))
        val b = file(base, "Movies/Old/Ivakisaka (2010) {tmdb-27205}.avi", video(height = 480, codec = "mpeg4"))

        run(base)

        assertThat(a).exists()
        assertThat(b).doesNotExist()
    }

    @Test
    fun `should keep the best version of every episode`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val show = "Series-Shows/D/Dobi {tvdb-334824}/Season 1"
        val e1hd = file(base, "$show/Dobi.S01E01.mkv", video(codec = "hevc"))
        val e1sd = file(base, "$show/Dobi.S01E01.mp4", video(height = 720))
        val e2 = file(base, "$show/Dobi.S01E02.mkv", video(height = 720))
        val e3a = file(base, "$show/Dobi.S01E03.mkv", video(bitrate = 4_000_000))
        val e3b = file(base, "$show/Dobi.S01E03.mp4", video(bitrate = 6_000_000))

        val result = run(base)

        assertThat(result.groups.map { it.key }).containsExactly("series {tvdb-334824} S01E01", "series {tvdb-334824} S01E03")
        assertThat(e1hd).exists()
        assertThat(e1sd).doesNotExist()
        assertThat(e2).exists()
        assertThat(e3b).exists()
        assertThat(e3a).doesNotExist()
    }

    @Test
    fun `should not mix up shows seasons double episodes and parts`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val files = listOf(
            file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 1/Dobi.S01E01.1080p.x264.mkv"),
            file(base, "Series-Shows/D/Dobi {tvdb-334824}/Season 2/Dobi.S02E01.720p.x264.mkv"),
            file(base, "Series-Shows/O/Other {tvdb-1}/Season 1/Other.S01E01.720p.x264.mkv"),
            file(base, "Series-Shows/L/Lecu {tvdb-73739}/Season 4/Lecu.S04E13.1080p.mkv"),
            file(base, "Series-Shows/L/Lecu {tvdb-73739}/Season 4/Lecu.S04E13-E14.720p.mkv"),
            file(base, "Series-Shows/K/Kim {tvdb-78259}/Season 2/Kim.S02E06.1080p.mp4"),
            file(base, "Series-Shows/K/Kim {tvdb-78259}/Season 2/Kim.S02E06b.720p.mp4"),
            file(base, "Series-Shows/D/Dobi {tvdb-334824}/Featurettes/Making of.1080p.mkv"),
            file(base, "Series-Shows/N/NoId/Season 1/NoId.S01E01.1080p.mkv"),
            file(base, "Series-Shows/N/NoId/Season 1/NoId.S01E01.720p.mkv"),
        )

        assertThat(run(base).groups).isEmpty()
        assertThat(files).allMatch { it.exists() }
    }

    // ---- test run, log, benchmark and subtitles

    @Test
    fun `a test run only writes to the log and tells how fast ffprobe was`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val hd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(codec = "hevc", bitrate = 3_000_000, seconds = 8880.0))
        val sd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.avi", video(codec = "mpeg4", height = 480, bitrate = 1_000_000, seconds = 8880.0))
        val subtitle = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.en.srt")
        val log = File(base, "duplicates.log")

        val result = run(base, isTestRun = true, logFile = log)

        assertThat(result.groups).hasSize(1)
        assertThat(listOf(hd, sd, subtitle)).allMatch { it.exists() }
        val text = log.readText()
        assertThat(text).contains("ffprobe: 2 files in ").contains("with 2 threads").contains("files/s), per file avg ").contains("median ").contains("95% under ").contains("max ")
        assertThat(text).contains("KEEP '${hd.path}' (1080p, hevc, 3.0 Mbit/s, 2:28:00,")
        assertThat(text).contains("DELETE '${sd.path}' (480p, mpeg4, 1.0 Mbit/s, 2:28:00,")
        assertThat(text).doesNotContain("srt")
        assertThat(text).contains("1 duplicates found, 1 worse versions (test run, nothing was deleted), 0 groups not decided")
    }

    @Test
    fun `should keep the subtitles which versions with the same name share`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val hd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(height = 1080))
        val sd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.avi", video(height = 480))
        val subtitle = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.en.srt")

        run(base)

        assertThat(hd).exists()
        assertThat(sd).doesNotExist()
        assertThat(subtitle).exists()
    }

    @Test
    fun `the benchmark counts the files and the time`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        repeat(6) { index ->
            file(base, "Movies/A/Film $index (2000) {tmdb-$index}.mkv")
            file(base, "Movies/A/Film $index (2000) {tmdb-$index}.mp4")
        }
        val slowCleaner = DuplicateCleaner({ Thread.sleep(20); ProbeResult.Read(video()) }, probeThreads = 3)

        val stats = slowCleaner.findDuplicates(base.absolutePath).probeStats

        assertThat(stats.files).isEqualTo(12)
        assertThat(stats.failed).isEqualTo(0)
        assertThat(stats.threads).isEqualTo(3)
        assertThat(stats.durationsMillis).hasSize(12)
        assertThat(stats.averageMillis).isGreaterThanOrEqualTo(20)
        assertThat(stats.maxMillis).isGreaterThanOrEqualTo(stats.medianMillis)
        // 12 files of 20 ms on 3 threads are faster than one after the other
        assertThat(stats.wallMillis).isLessThan(stats.durationsMillis.sum())
        assertThat(stats.filesPerSecond).isGreaterThan(0.0)
    }

    @Test
    fun `should move the subtitles of the deleted version to the one which stays and delete the ones it already has`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val hd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.mkv", video(height = 1080))
        val hdEnglish = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.en.srt")
        val sd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.720p.x264.mkv", video(height = 720))
        val sdEnglish = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.720p.x264.en.srt")
        val sdGerman = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.720p.x264.de.srt")
        val sdNfo = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.720p.x264.nfo")

        run(base)

        assertThat(hd).exists()
        assertThat(hdEnglish).exists()
        assertThat(File(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.de.srt")).exists()
        assertThat(listOf(sd, sdEnglish, sdGerman, sdNfo)).noneMatch { it.exists() }
    }

    @Test
    fun `should not move a subtitle whose language the version which stays has under another code`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val movie = "Movies/I/Ivakisaka (2010) {tmdb-27205}"
        file(base, "$movie.1080p.mkv", video(height = 1080))
        val english = file(base, "$movie.1080p.en.srt")
        file(base, "$movie.720p.mkv", video(height = 720))
        val worse = listOf("eng.srt", "en.ass", "eng.forced.srt", "ger.idx", "ger.sub").map { file(base, "$movie.720p.$it") }

        run(base)

        assertThat(english).exists()
        assertThat(worse).noneMatch { it.exists() }
        assertThat(File(base, "Movies/I").list()!!.filter { !it.endsWith(".mkv") }.map { it.substringAfter("1080p.") })
            .containsExactlyInAnyOrder("en.srt", "eng.forced.srt", "ger.idx", "ger.sub")
    }

    @Test
    fun `should move the only subtitle of a marked version to the plain one`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        file(base, "Movies/O/Opave (2010) {tmdb-2}.mkv", video(height = 1080))
        file(base, "Movies/O/Opave (2010) {tmdb-2}.dup1.mkv", video(height = 480))
        file(base, "Movies/O/Opave (2010) {tmdb-2}.dup1.en.srt")

        run(base)

        assertThat(File(base, "Movies/O").list()).containsExactlyInAnyOrder("Opave (2010) {tmdb-2}.mkv", "Opave (2010) {tmdb-2}.en.srt")
    }

    @Test
    fun `should leave the subtitles alone and log it if a version can't be deleted`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.mkv", video(height = 1080))
        val sd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.720p.x264.mkv", video(height = 720))
        val sdEnglish = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.720p.x264.en.srt")
        val log = File(base, "duplicates.log")
        // gone after it was read: deleting it fails
        val cleaner = DuplicateCleaner({ file -> probe.probe(file).also { if (file == sd) file.delete() } }, probeThreads = 1)

        cleaner.processFilesFromDirectory(base.absolutePath, log, isTestRun = false)

        assertThat(sdEnglish).exists()
        assertThat(File(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.en.srt")).doesNotExist()
        assertThat(log.readText()).contains("FAILED to delete '${sd.path}'").doesNotContain("DELETE '${sd.path}'").doesNotContain("MOVE")
    }

    @Test
    fun `should not take the subtitles of the better version for those of a version with a shorter name`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val shortName = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.mkv", video(height = 720))
        val longName = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.mkv", video(height = 1080))
        val longNameSubtitle = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.1080p.x264.en.srt")

        run(base)

        assertThat(longName).exists()
        assertThat(shortName).doesNotExist()
        assertThat(longNameSubtitle).exists()
    }

    @Test
    fun `should remove folders which are empty afterwards but keep the library folders`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val hd = file(base, "Movies/I/Ivakisaka (2010) {tmdb-27205}.mkv", video(height = 1080))
        val sd = file(base, "Movies/Old/Sub/Ivakisaka (2010) {tmdb-27205}.avi", video(height = 480))

        run(base)

        assertThat(hd).exists()
        assertThat(sd).doesNotExist()
        assertThat(File(base, "Movies/Old")).doesNotExist()
        assertThat(File(base, "Movies/I")).exists()
        assertThat(File(base, "Movies")).exists()
    }

    @Test
    fun `should decide the versions of an episode which differ by a recap or an intro and keep the better one`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val better = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E73.mkv", video(height = 480, seconds = 1414.0))
        val worse = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E73.avi", video(codec = "mpeg4", height = 480, bitrate = 900_000, seconds = 1328.0))

        val result = run(base)

        assertThat(result.groups.single().keep.file).isEqualTo(better)
        assertThat(result.unsureGroups).isEmpty()
        assertThat(worse).doesNotExist()
    }

    @Test
    fun `should not decide movies whose versions differ in length, a second file may be a part`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val first = file(base, "Movies/N/Nuk Cike (2004) {tmdb-9}.xvid.avi", video(codec = "mpeg4", height = 360, seconds = 2364.0))
        val second = file(base, "Movies/N/Nuk Cike (2004) {tmdb-9}.xvid.dup1.avi", video(codec = "mpeg4", height = 360, seconds = 2667.0))

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups.single().reason).contains("not equally long")
        assertThat(first).exists()
        assertThat(second).exists()
    }

    @Test
    fun `should not delete an episode which is half as long as another version, that one may have several episodes`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val single = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 5/Dobi.S05E176.mkv", video(height = 480, seconds = 1476.0))
        val double = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 5/Dobi.S05E176.720p.mkv", video(height = 720, seconds = 2827.0))

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups.single().reason).contains("not equally long")
        assertThat(single).exists()
        assertThat(double).exists()
    }

    @Test
    fun `should delete an episode which is much shorter than the other version, it is cut off`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val full = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 3/Dobi.S03E18.mkv", video(seconds = 1253.0))
        val cut = file(base, "Series-Shows/D/Dobi {tvdb-1}/Season 3/Dobi.S03E18.1080p.x264.mkv", video(seconds = 797.0))

        val result = run(base)

        assertThat(result.groups.single().keep.file).isEqualTo(full)
        assertThat(cut).doesNotExist()
    }

    @Test
    fun `should take a romanization with long vowels and the show with its last words left out as the same title`() {
        fun differ(folder: String, vararg titles: String) =
            DuplicateCleaner.haveDifferentTitles(titles.map { File("Series-Shows/B/$folder/Season 1/$it.S01E01.mkv") })

        assertThat(differ("Nuk Gofuu {tvdb-1}", "Nuk Gofu", "Nuk Gofuu")).isFalse()
        assertThat(differ("Dobi Tankoufu {tvdb-1}", "Dobi Tankofu", "Dobi Tankoufu")).isFalse()
        assertThat(differ("Nuk Cike Girl {tvdb-2}", "Nuk Cike", "Nuk Cike Girl")).isFalse()
        // a sequel, a number or a special is another work
        assertThat(differ("Nuk Cike Final {tvdb-2}", "Nuk Cike", "Nuk Cike Final")).isTrue()
        assertThat(differ("Nuk Cike Ova {tvdb-2}", "Nuk Cike", "Nuk Cike Ova")).isTrue()
        // one word is too little to say it is the show
        assertThat(differ("Nuk Girl {tvdb-2}", "Nuk", "Nuk Girl")).isTrue()
    }

    @Test
    fun `should not mark the odd one of an episode if the same length is the odd one of another episode`() {
        fun group(key: String, vararg lengths: Double) = DuplicateCleaner.UnsureGroup(
            key, emptyList(), "the episode numbering is probably shifted",
            lengths.mapIndexed { index, seconds -> DuplicateCleaner.Version(File.createTempFile("vid$index", ".mkv").apply { deleteOnExit() }, video(seconds = seconds)) },
            officialSeconds = 2700.0,
        )
        // E12 and E13 of two releases have swapped their content: the 1528 s one is the odd one of both
        val twelve = group("series {tvdb-1} S01E12", 2645.0, 2548.0)
        val thirteen = group("series {tvdb-1} S01E13", 2548.0, 2644.0)
        // an episode whose odd one is alone with its length
        val five = group("series {tvdb-1} S01E05", 3000.0, 2700.0)

        val marked = DuplicateCleaner.UnsureGroup.markedOddOnes(listOf(twelve, thirteen, five))

        assertThat(marked.keys).containsExactly(five)
    }

    @Test
    fun `should not take Part 2 in the title of a movie for its second file`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val better = file(base, "Movies/I/Ivakisaka Dobi - Part 2 (2015) {tmdb-131634}.2160p.x265.mkv", video(codec = "hevc", height = 2160))
        val worse = file(base, "Movies/I/Ivakisaka Dobi - Part 2 (2015) {tmdb-131634}.720p.x264.mkv", video(height = 720))
        // a real second file of it is another one
        val second = file(base, "Movies/I/Ivakisaka Dobi - Part 2 (2015) {tmdb-131634}.720p.x264 - pt2.mkv", video(height = 720))

        val result = run(base)

        assertThat(result.groups.single().key).isEqualTo("movie {tmdb-131634} pt0")
        assertThat(result.groups.single().keep.file).isEqualTo(better)
        assertThat(worse).doesNotExist()
        assertThat(second).exists()
    }

    // ---- a movie whole and in parts

    @Test
    fun `should delete the parts of a movie which is there whole in better quality`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val whole = file(base, "Movies/K/Kuvelo (2010) {tmdb-7}.1080p.mkv", video(height = 1080, seconds = 6000.0))
        val pt1 = file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt1.mkv", video(height = 720, seconds = 3010.0))
        val pt2 = file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt2.mkv", video(height = 720, seconds = 2980.0))
        val subtitleOfPart = File(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt1.en.srt").apply { writeText("1") }
        val log = File(tempDir.toFile(), "log.txt")

        val result = run(base, logFile = log)

        val group = result.groups.single()
        assertThat(group.key).isEqualTo("movie {tmdb-7} whole and in parts")
        assertThat(group.keep.file).isEqualTo(whole)
        assertThat(whole).exists()
        assertThat(listOf(pt1, pt2)).noneMatch { it.exists() }
        // the subtitle of a part doesn't fit the whole movie
        assertThat(subtitleOfPart).doesNotExist()
        assertThat(File(base, "Movies/K/Kuvelo (2010) {tmdb-7}.1080p.en.srt")).doesNotExist()
        assertThat(log.readText()).contains("a part of the movie, which is also there whole")
    }

    @Test
    fun `should delete the whole movie if its parts are better and keep all parts`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val whole = file(base, "Movies/K/Kuvelo (2010) {tmdb-7}.mkv", video(height = 480, codec = "mpeg4", seconds = 6000.0))
        val pt1 = file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt1.mkv", video(height = 1080, seconds = 3000.0))
        val pt2 = file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt2.mkv", video(height = 1080, seconds = 3000.0))
        val subtitleOfWhole = File(base, "Movies/K/Kuvelo (2010) {tmdb-7}.en.srt").apply { writeText("1") }
        val log = File(tempDir.toFile(), "log.txt")

        val result = run(base, logFile = log)

        val group = result.groups.single()
        assertThat(group.kept.map { it.file }).containsExactly(pt1, pt2)
        assertThat(whole).doesNotExist()
        assertThat(listOf(pt1, pt2)).allMatch { it.exists() }
        assertThat(subtitleOfWhole).doesNotExist()
        assertThat(File(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt1.en.srt")).doesNotExist()
        assertThat(log.readText()).contains("KEEP '${pt1.path}'").contains("KEEP '${pt2.path}'")
    }

    @Test
    fun `should compare the better of several whole versions with the parts`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        val whole = file(base, "Movies/K/Kuvelo (2010) {tmdb-7}.1080p.mkv", video(height = 1080, seconds = 6000.0))
        val worseWhole = file(base, "Movies/K/Kuvelo (2010) {tmdb-7}.480p.mkv", video(height = 480, seconds = 6000.0))
        val pt1 = file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt1.mkv", video(height = 720, seconds = 3000.0))
        val pt2 = file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt2.mkv", video(height = 720, seconds = 3000.0))

        val result = run(base)

        assertThat(result.groups.map { it.keep.file }).containsOnly(whole)
        assertThat(whole).exists()
        assertThat(listOf(worseWhole, pt1, pt2)).noneMatch { it.exists() }
    }

    @Test
    fun `should not decide a movie whole and in parts if a part is missing or the lengths differ`(@TempDir tempDir: Path) {
        val base = tempDir.toFile()
        // pt2 is missing
        val files = listOf(
            file(base, "Movies/K/Kuvelo (2010) {tmdb-7}.mkv", video(height = 480, seconds = 6000.0)),
            file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt1.mkv", video(height = 1080, seconds = 3000.0)),
            file(base, "Movies/K/Kuvelo (2010) {tmdb-7} - pt3.mkv", video(height = 1080, seconds = 3000.0)),
            // only one part of two is there, it is half of the movie
            file(base, "Movies/D/Daca (2021) {tmdb-8}.mkv", video(height = 480, seconds = 6000.0)),
            file(base, "Movies/D/Daca (2021) {tmdb-8} - pt1.mkv", video(height = 1080, seconds = 3000.0)),
        )

        val result = run(base)

        assertThat(result.groups).isEmpty()
        assertThat(result.unsureGroups.map { it.key to it.reason }).containsExactlyInAnyOrder(
            "movie {tmdb-7} whole and in parts" to "the movie is there whole and in parts, but not all parts are there (pt1, pt3)",
            "movie {tmdb-8} whole and in parts" to "the whole movie (1:40:00) and its parts (0:50:00) are not equally long",
        )
        assertThat(files).allMatch { it.exists() }
    }

    @Test
    fun `should list a movie whole and in parts`() {
        val keyed = listOf(
            "movie {tmdb-7} pt0" to "a",
            "movie {tmdb-7} pt1" to "b",
            "movie {tmdb-7} pt2" to "c",
            // only parts, or only whole: nothing to compare
            "movie {tmdb-8} pt1" to "d",
            "movie {tmdb-8} pt2" to "e",
            "movie {tmdb-9} pt0" to "f",
            "series {tvdb-1} S01E01" to "g",
        )

        val movies = DuplicateCleaner.wholeAndInParts(keyed)

        assertThat(movies.map { it.key to it.files }).containsExactly("movie {tmdb-7} whole and in parts" to listOf("a", "b", "c"))
    }
}
