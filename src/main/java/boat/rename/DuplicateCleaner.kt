package boat.rename

import boat.releases.DubbedVersion
import boat.releases.SmallestFirst
import boat.rename.FileAttributes.isMovieExtra
import boat.rename.FileAttributes.subtitleExtensions
import boat.rename.FileAttributes.videoExtensions
import boat.core.LoggerDelegate
import boat.core.BoatSettings
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.io.StringWriter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow

/**
 * Finds the same movie or episode more than once in the (renamed) library and deletes the worse versions.
 *
 * Two files are the same if they have the same remote media id (`{tmdb-27205}`, `{tvdb-79008}`) and, for episodes, the
 * same season and episode (parts of a movie "- pt1" and of an episode "S01E06b" or "S01E01-E02" are different files).
 * Files without id, extras and everything which is not a video are never touched, so the library has to be renamed
 * first ([ContentRenamer]).
 *
 * Which version is better is not taken from the file names (they often have no resolution or codec) but from the
 * video itself, read with ffprobe ([FfprobeVideoProbe]): the higher resolution first. At the same resolution the
 * version with the higher quality bitrate wins: its bitrate divided by what the codec needs for the same picture
 * quality ([CODEC_BITRATE_NEEDS], H.264 is 1.0, HEVC about 0.55, an old xvid file about 1.9), so a HEVC file with 2.2
 * Mbit/s is worth an H.264 file with 4 Mbit/s. The better codec has a head start of [betterCodecMarginPercent] for
 * every generation it is ahead (modern: AV1, HEVC, VP9; H.264 class; older), so it stays against a version of an
 * older generation which has up to 20% more quality bitrate, only above that the higher bitrate wins. The bitrate,
 * not the size: a bigger file of a longer video is not better. With [codecWeightPercent] below 100 the efficiency of
 * the codec counts less and the plain bitrate more (0: only the bitrate, which keeps the most material for a later
 * re-encode). The source (remux, web) and the language of the audio are not known, a German and an English version
 * of the same episode are duplicates to it. Only a version marked as dubbed ([DubbedVersion]) is known not to be in the
 * original language: it is worse than any complete version without the mark, whatever its quality. Its subtitles only
 * move to a version which is equally long.
 *
 * If the versions differ in length, the official runtime of TMDB/TVDB ([RuntimeLookup]) decides: the versions from 15% shorter
 * to 30% longer than it compete (whatever their differences among each other), shorter ones are incomplete and deleted, a longer one
 * (several episodes in one file) leaves the group undecided. If all versions are shorter than that (the runtime often counts
 * the ads), the longest one is no file with several episodes, so much shorter ones are incomplete.
 *
 * A file which ffprobe rejects (twice, every file which can't be read is read once more) is broken, it is deleted if a
 * readable version exists. A file which ffprobe could not read for another reason (a timeout, an I/O error of the
 * mount) may be fine, its group is [UnsureGroup]. A version shorter than half of the longest one is an incomplete file (or another cut) and is deleted too.
 *
 * Episodes whose file names have different titles in front of the episode number ("Bogabo TAS.S01E02" and "The New
 * Bogabo Adventures.S01E02" in the same show) may not be the same episode, such a group is [UnsureGroup] unless all of
 * them are equally long ([SAME_LENGTH_TOLERANCE_SECONDS]) and the longer title is the shorter one with an addition after
 * a dash ("Bogabo - Nuk Apuziperot"), then they are one episode under two names. The length alone says too little, the
 * episodes of a show and of its sequel are often equally long. Spellings of a title, a left out possessive in front
 * of it, abbreviations (also with a digit for a number word, "DS9"), a country behind the title ("Bogabo US"), words in
 * front of the title of the show in whose folder the files are (the creator or the franchise, "Nuk Bogabo" in the folder
 * "Bogabo") and left over placeholders of a naming template ("}{serie}{ Bogabo") don't count as different, nor do
 * numerals ("III", "the Third", "3rd"), a number from 5 on which is left out at the end of the title of the show
 * ("Bogabo" in the folder "Bogabo 5", a lower one may be a sequel), a title cut off at a dash in its last word ("Nuk" of "Nuk-0") and two titles
 * which are both official names of the show ([ShowNames], TVDB aliases, TMDB alternative titles: "Bogabo" and "Bogabo
 * MD"); a name which is a sequel or a part of the show ("Bogabo III", "Bogabo OVA") doesn't count as one of them.
 *
 * Shifted episode numbers: if the versions of a decided episode differ in length by more than [SHIFT_MIN_DIFFERENCE]
 * and one of them has (to the second, [SHIFT_TOLERANCE_SECONDS]) the length of a version of exactly one other episode of
 * the same season (incomplete files, lengths which many episodes have and files of the same release, with the same tags
 * behind the episode number, don't count), one of the files is probably numbered differently (S06E01 of one release is S06E04 of the other). The
 * official runtime doesn't help there, all episodes have about the same one. Such a group is [UnsureGroup]. Not if one
 * release is longer than the other by about the same in both episodes ([hasSameOffset]): it has a longer intro or
 * credits then, and the numbers are right.
 *
 * What a person could decide about a whole show at once is in the [UnsureGroup.solutions]. Episodes in a folder of
 * extras ("Featurettes/Deleted Scenes - S01E01 ...") are not compared.
 *
 * With [spaceSaving] the smallest version which is good enough ([SpaceSaving.isGoodEnough]) stays instead of the best one,
 * among those of about its size ([SmallestFirst]) the best. At [SpaceSaving.isAnyQuality] of those it is the one with the most efficient codec. Everything above on dubbed, broken, incomplete and
 * undecided files stays as it is, and without a version which is good enough the best one stays. A movie which is there
 * whole and in parts is always decided by the quality.
 *
 * A group is otherwise only decided if the codecs are known and they are about equally long (an episode: 25%, another recap, intro or ad breaks, a PAL speed-up of 4% differ by that much, an episode shorter than 80% of the longest version is cut off and deleted; a movie: 5%, a longer one is another cut). More is another episode, a mislabeled number, or several episodes in one file (an episode between 1/6 and 1/1.8 of the longest version is never deleted for that). Otherwise it is
 * [UnsureGroup]: a file which is much shorter might be cut or damaged, or a different cut or a double episode. Only
 * the versions of such a group which are equally long among each other (1%, [PARTIAL_SAME_LENGTH]) are decided, they
 * are the same content: the worse of them are deleted, the others stay. The subtitles next to a deleted version are moved to the version which stays if it has
 * none for that language, otherwise they are deleted with it.
 *
 * Run it as a test run first, it only writes what it would delete to the log. The log also tells how fast the probe is.
 */
class DuplicateCleaner(
    private val videoProbe: VideoProbe = FfprobeVideoProbe(),
    /** `DUPLICATE_PROBE_THREADS` in boat.cfg: how many files ffprobe reads at once. */
    private val probeThreads: Int = BoatSettings.DEFAULT_DUPLICATE_PROBE_THREADS,
    /** `DUPLICATE_CODEC_WEIGHT_PERCENT` in boat.cfg: how much the efficiency of the codec counts, 100 fully, 0 not at all. */
    private val codecWeightPercent: Int = BoatSettings.DEFAULT_DUPLICATE_CODEC_WEIGHT_PERCENT,
    /** `DUPLICATE_BETTER_CODEC_MARGIN_PERCENT` in boat.cfg: the head start of the better codec per generation, 0 for none. */
    private val betterCodecMarginPercent: Int = BoatSettings.DEFAULT_DUPLICATE_BETTER_CODEC_MARGIN_PERCENT,
    /** The official runtime from TMDB/TVDB decides groups whose versions differ in length, none: only the lengths are compared. */
    private val runtimeLookup: RuntimeLookup? = null,
    /** The official names of a show from TMDB/TVDB, a title of a file which is one of them is the show; none: only the name of the folder. */
    private val showNames: ShowNames? = null,
    /** TMDB and TVDB ids of the same series, a show of the library under both ids has its duplicates found; none: ids are compared as they are. */
    private val seriesIdUnifier: SeriesIdUnifier? = null,
    /** Keeps the smallest version which is good enough instead of the best one, null: always the best one. */
    private val spaceSaving: SpaceSaving? = null,
) {

    private val logger by LoggerDelegate()

    /** A video file of the library with what decides which version is the better one. */
    class Version(val file: File, val info: VideoInfo) {
        val resolutionClass: Int = resolutionClassOf(info)
        val bitrate: Long = info.bitrate ?: 0
        val size: Long = file.length()

        /** The language of a dubbed version, null for the original, see [DubbedVersion]. */
        val dubbedIn: String? = DubbedVersion.languageOf(file.name)

        /**
         * The bitrate in H.264 terms (what an H.264 file would need for the quality of this one, [codecWeightPercent]
         * 100 is full), with the head start of the generation of the codec ([betterCodecMarginPercent]) on top.
         */
        fun score(codecWeightPercent: Int, betterCodecMarginPercent: Int): Double =
            bitrate / (bitrateNeededByCodec(info.codec) ?: 1.0).pow(codecWeightPercent / 100.0) *
                    (1 + betterCodecMarginPercent / 100.0).pow(codecGenerationOf(info.codec))

        fun description(): String = listOf(
            if (resolutionClass > 0) "${resolutionClass}p" else "?",
            info.codec ?: "?",
            info.bitrate?.let { String.format(Locale.ROOT, "%.1f Mbit/s", it / 1_000_000.0) } ?: "? Mbit/s",
            info.durationSeconds?.let { formatDuration(it) } ?: "?",
            String.format(Locale.ROOT, "%.2f GB", size / 1024.0 / 1024.0 / 1024.0),
        ).joinToString(", ")
    }

    /**
     * [reasons] tells why a version of [remove] is not just the worse one: a broken or incomplete file. [alsoKeep] are
     * the other files of what is kept, the further parts of a movie which is kept in parts. Without [moveSubtitles] the
     * subtitles of a deleted version go with it: those of a part don't fit the whole movie and the other way round.
     */
    class DuplicateGroup(
        val key: String, val keep: Version, val remove: List<Version>, val reasons: Map<File, String> = emptyMap(),
        val alsoKeep: List<Version> = emptyList(), val moveSubtitles: Boolean = true,
        /** Why someone should look at it before anything is deleted, null if nothing speaks against it. */
        val warning: String? = null,
    ) {
        /** What stays, [keep] and [alsoKeep]. */
        val kept: List<Version> get() = listOf(keep) + alsoKeep
    }

    /** Files which are the same by name, but can't be decided: [reason] says why. Nothing of it is deleted. */
    class UnsureGroup(
        val key: String, val files: List<File>, val reason: String, val versions: List<Version>,
        /** The runtime of the movie or episode from TMDB/TVDB, null if unknown. */
        val officialSeconds: Double? = null,
        /** What could be done with it, for a person to choose from. */
        val solutions: List<UnsureSolution> = emptyList(),
    ) {
        /** The movie or show, the same for all of its episodes: "series {tvdb-1}". */
        val work: String get() = key.replace(episodeOfKeyPattern, "")

        /**
         * The odd ones of the [groups] to show as "delete this one?": only if the same length is not the odd one of
         * another episode of the season. If two releases have the numbers of two episodes swapped, the length of the odd
         * one of each episode is the same content, following both marks would delete it from both releases.
         */
        companion object {
            fun markedOddOnes(groups: List<UnsureGroup>): Map<UnsureGroup, Version> {
                val odd = groups.mapNotNull { group -> group.oddOneOut()?.let { group to it } }
                fun season(group: UnsureGroup) = seriesKeyPattern.matchEntire(group.key)?.let { it.groupValues[1] to it.groupValues[2] }
                return odd.filter { (group, version) ->
                    odd.none { (other, otherVersion) ->
                        other !== group && season(other) == season(group) && season(group) != null &&
                                kotlin.math.abs(otherVersion.info.durationSeconds!! - version.info.durationSeconds!!) <= SHIFT_TOLERANCE_SECONDS
                    }
                }.toMap()
            }
        }

        /** The version which is the furthest off the official runtime, null if that is unknown or no version is clearly further off than the others. */
        fun oddOneOut(): Version? {
            val official = officialSeconds ?: return null
            val deviations = versions.mapNotNull { v -> v.info.durationSeconds?.let { v to kotlin.math.abs(it - official) } }.sortedByDescending { it.second }
            if (deviations.size < 2 || deviations[0].second - deviations[1].second <= SHIFT_TOLERANCE_SECONDS) return null
            return deviations[0].first
        }
    }

    /** How long ffprobe took for the files of a run. */
    class ProbeStats(val files: Int, val failed: Int, val threads: Int, val wallMillis: Long, val durationsMillis: List<Long>) {
        private val sorted = durationsMillis.sorted()
        val averageMillis: Long get() = if (sorted.isEmpty()) 0 else sorted.sum() / sorted.size
        val medianMillis: Long get() = sorted.getOrElse(sorted.size / 2) { 0 }
        val p95Millis: Long get() = sorted.getOrElse((sorted.size * 95 / 100).coerceAtMost(sorted.size - 1)) { 0 }
        val maxMillis: Long get() = sorted.lastOrNull() ?: 0
        val filesPerSecond: Double get() = if (wallMillis == 0L) 0.0 else files * 1000.0 / wallMillis

        override fun toString(): String = String.format(
            Locale.ROOT,
            "ffprobe: %d files in %.1f s with %d threads (%.1f files/s), per file avg %d ms, median %d ms, 95%% under %d ms, max %d ms, %d could not be read",
            files, wallMillis / 1000.0, threads, filesPerSecond, averageMillis, medianMillis, p95Millis, maxMillis, failed
        )
    }

    class Result(val groups: List<DuplicateGroup>, val unsureGroups: List<UnsureGroup>, val probeStats: ProbeStats)

    /**
     * Looks for duplicates below [path] and deletes the worse versions, unless [isTestRun]. What happens is written to
     * [logFile] if there is one.
     */
    fun processFilesFromDirectory(path: String, logFile: File? = null, isTestRun: Boolean = true): Result {
        val result = findDuplicates(path)
        val writer = logFile?.let { BufferedWriter(FileWriter(it, true)) }
        try {
            writer?.write("${result.probeStats}\n")
            result.unsureGroups.forEach { unsure ->
                writer?.write("UNSURE ${unsure.key}: ${unsure.reason}\n")
                unsure.files.forEach { file ->
                    val version = unsure.versions.firstOrNull { it.file == file }
                    writer?.write("  '${file.path}'${version?.let { " (${it.description()})" } ?: ""}\n")
                }
            }
            result.groups.forEach { group ->
                writer?.write("Duplicates of ${group.key}:\n")
                group.kept.forEach { writer?.write("KEEP '${it.file.path}' (${it.description()})\n") }
                group.remove.forEach { loser -> deleteVersion(group, loser, isTestRun, writer) }
            }
            writer?.write(
                "${result.groups.size} duplicates found, ${result.groups.sumOf { it.remove.size }} worse versions" +
                        (if (isTestRun) " (test run, nothing was deleted)" else " deleted") +
                        ", ${result.unsureGroups.size} groups not decided\n"
            )
        } finally {
            writer?.flush()
            writer?.close()
        }
        return result
    }

    /** The [text] of what happened to each file, and how much space it [freed]. */
    class DeletionReport(val text: String, val freed: FreedSpace)

    /**
     * Deletes the worse versions of [groups] found before by [findDuplicates] and returns what happened. A group of
     * which a file is gone or has another size by now is skipped, it isn't what was decided anymore.
     */
    fun deleteWorseVersions(groups: List<DuplicateGroup>): DeletionReport {
        val report = StringWriter()
        var freed = FreedSpace.NONE
        BufferedWriter(report).use { writer ->
            groups.forEach { group ->
                val changed = (group.kept + group.remove).firstOrNull { !it.file.isFile || it.file.length() != it.size }
                if (changed != null) {
                    writer.write("SKIPPED ${group.key}: '${changed.file.path}' changed since the analysis\n")
                } else {
                    group.kept.forEach { writer.write("KEEP '${it.file.path}' (${it.description()})\n") }
                    group.remove.forEach { loser -> freed += deleteVersion(group, loser, isTestRun = false, writer) }
                }
            }
        }
        return DeletionReport(report.toString(), freed)
    }

    /** The files which are there more than once below [path], with the version to keep, and the groups which can't be decided. */
    fun findDuplicates(path: String): Result = findDuplicates(File(path).walkTopDown().filter { it.isFile }.toList())

    /** Like [findDuplicates] of a folder, for [files] which are listed already. */
    fun findDuplicates(files: List<File>): Result {
        val keyed = files.mapNotNull { file -> duplicateKey(file)?.let { key -> key to file } }
        val tvdbIdsOfTmdb = tvdbIdsOfTmdbSeries(keyed.map { it.first })
        val sameByName = keyed.groupBy({ withTvdbId(it.first, tvdbIdsOfTmdb) }, { it.second })
            .filter { it.value.size > 1 }
        // a movie which is there whole and in parts has different keys for them, it is compared as a whole afterwards
        val wholeAndInParts = wholeAndInParts(keyed)
        val toProbe = (sameByName.values.flatten() + wholeAndInParts.flatMap { it.files }).distinct()
        logger.info("{} groups of files which exist more than once, {} movies whole and in parts, reading {} files", sameByName.size, wholeAndInParts.size, toProbe.size)
        val (results, stats) = probeAll(toProbe)
        val infos = results.mapNotNull { (file, result) -> (result as? ProbeResult.Read)?.let { file to it.info } }.toMap()
        logger.info("{}", stats)
        logger.info("deciding {} groups of files which exist more than once", sameByName.size)
        val decideStart = System.nanoTime()
        var decided = 0
        var lookups = 0
        var lookupMillis = 0L

        val groups = mutableListOf<DuplicateGroup>()
        val unsure = mutableListOf<UnsureGroup>()
        sameByName.toSortedMap().forEach { (key, files) ->
            if (++decided % 250 == 0) {
                logger.info("decided {} of {} groups after {} s, {} runtime lookups so far", decided, sameByName.size, (System.nanoTime() - decideStart) / 1_000_000_000, lookups)
            }
            val officialNames = if (showNames != null && haveDifferentTitles(files)) officialNamesOf(key) else emptyList()
            val titles = differentTitlesOf(files, officialNames)
            if (titles.size > 1 && !(haveAlternativeTitles(titles) && haveSameLength(files, infos))) {
                val versions = files.mapNotNull { file -> infos[file]?.let { Version(file, it) } }
                unsure.add(
                    UnsureGroup(
                        key, files, "different titles (${titles.joinToString(" / ") { "'$it'" }})", versions,
                        solutions = UnsureSolution.forTitles(key, files, versions, officialNames),
                    )
                )
                return@forEach
            }
            // a file which ffprobe rejects is broken, it goes if there is a readable version. One it could not read (a
            // timeout, an I/O error) might be fine, its group is not decided.
            val broken = files.filter { results[it] is ProbeResult.Broken }.takeIf { files.any { file -> infos[file] != null } } ?: emptyList()
            val candidates = files - broken.toSet()
            val versions = candidates.mapNotNull { file -> infos[file]?.let { Version(file, it) } }
            val unreadable = candidates.filter { infos[it] == null }
            val official = if (runtimeLookup != null && versions.size > 1 && versions.all { it.info.durationSeconds != null } && differentLength(versions)) {
                val begin = System.nanoTime()
                officialRuntimeSeconds(key).also {
                    lookups++
                    lookupMillis += (System.nanoTime() - begin) / 1_000_000
                    if (lookups % 25 == 0) logger.info("{} runtime lookups, {} ms on average, last: {}", lookups, lookupMillis / lookups, key)
                }
            } else null
            val matching = official?.let { runtime -> versions.filter { it.info.durationSeconds!! in runtime * (1 - RUNTIME_SHORTER)..runtime * (1 + RUNTIME_LONGER) } }.orEmpty()
            val tooLong = official?.let { runtime -> versions.filter { it.info.durationSeconds!! > runtime * (1 + RUNTIME_LONGER) } }.orEmpty()
            val byRuntime = matching.isNotEmpty()
            val longest = versions.mapNotNull { it.info.durationSeconds }.maxOrNull()
            // then the longest one doesn't hold several episodes, whatever the shorter ones are
            val isOneEpisode = official != null && longest != null && longest <= official * (1 + RUNTIME_LONGER)
            val incomplete = when {
                byRuntime -> versions - matching.toSet() - tooLong.toSet()
                longest == null -> emptyList()
                else -> versions.filter { version -> isIncomplete(key, version.info.durationSeconds ?: longest, longest, isOneEpisode) }
            }
            val complete = if (byRuntime) matching else versions - incomplete.toSet()
            val otherReason = when {
                unreadable.isNotEmpty() -> "ffprobe could not read ${unreadable.joinToString { "'${it.name}' (${results[it]?.let(::probeProblem) ?: "?"})" }}"
                versions.any { it.info.durationSeconds == null } -> "the length of a version is not known"
                versions.any { bitrateNeededByCodec(it.info.codec) == null } ->
                    "the codec is not known (${versions.joinToString { it.info.codec ?: "?" }})"
                else -> null
            }
            val lengthReason = when {
                otherReason != null -> null
                byRuntime && tooLong.isNotEmpty() ->
                    "longer than the official runtime of ${formatDuration(official!!)} (several episodes?) (${versions.joinToString(" / ") { formatDuration(it.info.durationSeconds!!) }})"
                !byRuntime && differentLength(complete) && !(isEpisodeKey(key) && tooLong.isEmpty() && haveSimilarLength(complete)) -> "the versions are not equally long (${versions.joinToString(" / ") { formatDuration(it.info.durationSeconds!!) }})"
                else -> null
            }
            if (otherReason != null) {
                unsure.add(UnsureGroup(key, files, otherReason, versions))
            } else if (lengthReason != null) {
                // the versions which are equally long are the same content, the worse of them go, the others stay
                val decided = equallyLongVersions(versions).map { ranked(key, it) }
                decided.forEach { ranked ->
                    groups.add(DuplicateGroup(key, ranked.first(), ranked.drop(1), ranked.drop(1).associate { it.file to "as long as the version which is kept, the other versions are not decided" }, warning = missingLanguages(key, ranked)))
                }
                val removed = decided.flatMap { it.drop(1) }.map { it.file }.toSet()
                val left = versions.filterNot { it.file in removed }
                val sameLength = if (isEpisodeKey(key)) MIN_COMPLETE_EPISODE_LENGTH else 1 / (1 + MAX_LENGTH_DIFFERENCE)
                unsure.add(UnsureGroup(key, files - removed, lengthReason, left, solutions = UnsureSolution.forLengths(key, left, tooLong, byRuntime, sameLength)))
            } else {
                val ranked = ranked(key, complete)
                val dubbed = if (ranked.first().dubbedIn != null) emptyList() else ranked.filter { it.dubbedIn != null }
                val brokenVersions = broken.map { Version(it, VideoInfo(null, null, null, null, null)) }
                val reasons = largerButNotNeeded(ranked) + broken.associateWith { "broken file, not readable (${results[it]?.let(::probeProblem)})" } +
                        incomplete.associate { it.file to if (byRuntime) "shorter than the official runtime of ${formatDuration(official!!)}" else "incomplete, shorter than ${((if (isEpisodeKey(key)) MIN_COMPLETE_EPISODE_LENGTH else MIN_COMPLETE_LENGTH) * 100).toInt()}% of the longest version" } +
                        dubbed.associate { it.file to "dubbed (${it.dubbedIn}), the original version is there" }
                groups.add(DuplicateGroup(key, ranked.first(), ranked.drop(1) + incomplete + brokenVersions, reasons, warning = missingLanguages(key, ranked)))
            }
        }
        val (consistent, shifted) = groups.partition { group -> shiftedNumbering(group, sameByName, infos) == null }
        shifted.forEach { group ->
            unsure.add(UnsureGroup(group.key, (listOf(group.keep) + group.remove).map { it.file }, shiftedNumbering(group, sameByName, infos)!!, listOf(group.keep) + group.remove, officialRuntimeSeconds(group.key), listOf(UnsureSolution(UnsureSolution.DELETE_WORSE, group))))
        }
        groups.clear()
        groups.addAll(consistent)
        decideWholeAndInParts(wholeAndInParts, groups, unsure, infos)
        logger.info(
            "decided {} groups, {} not decided, in {} s ({} runtime lookups, {} s)", groups.size, unsure.size,
            (System.nanoTime() - decideStart) / 1_000_000_000, lookups, lookupMillis / 1000
        )
        return Result(groups, unsure, stats)
    }

    /**
     * A movie which is there whole and in parts ("- pt1", "- pt2"): the parts together are another version of it. Only
     * decided if the whole movie and each part have a decided version, the parts are complete (pt1 to ptN) and together
     * as long as the whole movie ([MAX_LENGTH_DIFFERENCE]). The parts count with their lowest resolution and their
     * quality bitrate weighted by their lengths; if they are not better, the whole movie stays (one file).
     */
    private fun decideWholeAndInParts(movies: List<WholeAndInParts<File>>, groups: MutableList<DuplicateGroup>, unsure: MutableList<UnsureGroup>, infos: Map<File, VideoInfo>) {
        for (movie in movies) {
            val files = movie.files
            val versions = files.mapNotNull { file -> infos[file]?.let { Version(file, it) } }
            val undecided = movie.keysByPart.values.filter { key -> unsure.any { it.key == key } }
            // the version of the whole movie and of each part which stays, the better one of those there more than once
            val kept = movie.filesByPart.mapValues { (part, partFiles) ->
                groups.firstOrNull { it.key == movie.keysByPart.getValue(part) }?.keep
                    ?: partFiles.singleOrNull()?.let { file -> infos[file]?.let { Version(file, it) } }
            }
            val partNumbers = kept.keys.filter { it > 0 }.sorted()
            val whole = kept[0]
            val parts = partNumbers.mapNotNull { kept[it] }
            fun length(version: Version) = version.info.durationSeconds?.takeIf { it > 0 }
            val reason = when {
                undecided.isNotEmpty() -> "the movie is there whole and in parts, ${undecided.joinToString { "'$it'" }} is not decided"
                whole == null || parts.size != partNumbers.size ->
                    "ffprobe could not read ${kept.filterValues { it == null }.keys.flatMap { movie.filesByPart.getValue(it) }.joinToString { "'${it.name}'" }}"
                partNumbers != (1..partNumbers.size).toList() -> "the movie is there whole and in parts, but not all parts are there (${partNumbers.joinToString { "pt$it" }})"
                (parts + whole).any { length(it) == null } -> "the length of a version is not known"
                (parts + whole).any { bitrateNeededByCodec(it.info.codec) == null } ->
                    "the codec is not known (${(listOf(whole) + parts).joinToString { it.info.codec ?: "?" }})"
                kotlin.math.abs(parts.sumOf { length(it)!! } - length(whole)!!) > length(whole)!! * MAX_LENGTH_DIFFERENCE ->
                    "the whole movie (${formatDuration(length(whole)!!)}) and its parts (${parts.joinToString(" + ") { formatDuration(length(it)!!) }}) are not equally long"
                else -> null
            }
            if (reason != null) {
                unsure.add(UnsureGroup(movie.key, files, reason, versions))
                continue
            }
            whole!!
            val partsLength = parts.sumOf { length(it)!! }
            val partsResolution = parts.minOf { it.resolutionClass }
            val partsScore = parts.sumOf { it.score(codecWeightPercent, betterCodecMarginPercent) * length(it)!! } / partsLength
            val partsAreDubbed = parts.any { it.dubbedIn != null }
            val partsAreBetter = if (partsAreDubbed != (whole.dubbedIn != null)) !partsAreDubbed
            else partsResolution > whole.resolutionClass ||
                    (partsResolution == whole.resolutionClass && partsScore > whole.score(codecWeightPercent, betterCodecMarginPercent))
            groups.add(
                if (partsAreBetter) DuplicateGroup(
                    movie.key, parts.first(), listOf(whole),
                    mapOf(whole.file to "the movie is also there in ${parts.size} parts${if (whole.dubbedIn != null && !partsAreDubbed) " in the original language" else " of better quality"}, they stay"),
                    alsoKeep = parts.drop(1), moveSubtitles = false,
                ) else DuplicateGroup(
                    movie.key, whole, parts, parts.associate { it.file to "a part of the movie, which is also there whole" }, moveSubtitles = false,
                )
            )
        }
    }

    private val bestFirst: Comparator<Version> = compareBy<Version> { it.dubbedIn != null }
        .thenByDescending { it.resolutionClass }
        .thenByDescending { it.score(codecWeightPercent, betterCodecMarginPercent) }
        .thenByDescending { it.size }
        // identical versions: the one under the plain name stays, a copy the rename run marked as "name.dupN.ext" goes
        .thenBy { duplicateMarkOf(it.file) }
        .thenBy { it.file.path }

    /** The [versions] with the one to keep first: the best one, or the smallest which is good enough ([spaceSaving]). */
    private fun ranked(key: String, versions: List<Version>): List<Version> {
        val byQuality = versions.sortedWith(bestFirst)
        val rule = spaceSavingFor(key) ?: return byQuality
        // a dubbed version never wins against an original one
        val goodEnough = byQuality.filter { it.dubbedIn == null }.ifEmpty { byQuality }.filter { rule.isGoodEnough(it.info) }
        val size = { version: Version -> version.size.toDouble() }
        val smallestFirst = if (rule.isAnyQuality) SmallestFirst.rankByCodec(goodEnough, size) { it.info.codec } else SmallestFirst.rank(goodEnough, size, bestFirst)
        val keep = smallestFirst.firstOrNull() ?: return byQuality
        return listOf(keep) + (byQuality - keep)
    }

    private fun spaceSavingFor(key: String): SpaceSaving? = spaceSaving?.takeIf { it.appliesTo(key) }

    /** The versions which would have been kept for their quality, with why they aren't. */
    private fun largerButNotNeeded(ranked: List<Version>): Map<File, String> =
        ranked.drop(1).filter { bestFirst.compare(it, ranked.first()) < 0 }
            .associate {
                it.file to if (it.size < ranked.first().size) "of better quality, but its codec is less efficient" else "of better quality, but the smaller version is good enough"
            }

    /**
     * With [spaceSaving] a version often comes from another release: the languages of its sound the others have and the
     * kept one doesn't, or doesn't tell. Null if it has all of them, or by the rule of the best quality.
     */
    private fun missingLanguages(key: String, ranked: List<Version>): String? {
        if (spaceSavingFor(key) == null) return null
        fun languages(version: Version) = version.info.audioLanguages.orEmpty().filterNotNull().map { FileAttributes.languageCode(it) ?: it.lowercase() }.toSet()
        val missing = ranked.drop(1).flatMap(::languages).toSet() - languages(ranked.first())
        return if (missing.isEmpty()) null else "the version which is kept doesn't tell a sound in: ${missing.sorted().joinToString(", ")}"
    }

    /** The runtime in seconds from TMDB/TVDB of the movie or episode of a duplicate [key], null if unknown or a part of a movie or episode. */
    /** The official names of the show of the episode [key], only asked for episodes with different titles. */
    private fun tvdbIdsOfTmdbSeries(keys: List<String>): Map<String, String> {
        val tmdbIds = keys.mapNotNull { seriesKeyPattern.matchEntire(it)?.groupValues?.get(1) }.filter { it.startsWith("tmdb-") }.distinct()
        if (seriesIdUnifier == null || tmdbIds.isEmpty()) return emptyMap()
        return try {
            seriesIdUnifier.tvdbIdsOf(tmdbIds).also { logger.info("{} of {} TMDB series of the library are the same as a TVDB series", it.size, tmdbIds.size) }
        } catch (e: Exception) {
            logger.warn("could not map TMDB to TVDB ids: {}", e.message)
            emptyMap()
        }
    }

    /** The key of an episode of a TMDB series with the id of the same series at TVDB, so it is the same as the episode in the TVDB folder. */
    private fun withTvdbId(key: String, tvdbIdsOfTmdb: Map<String, String>): String {
        val id = seriesKeyPattern.matchEntire(key)?.groupValues?.get(1) ?: return key
        val tvdbId = tvdbIdsOfTmdb[id] ?: return key
        return key.replaceFirst(id, tvdbId)
    }

    private fun officialNamesOf(key: String): List<String> {
        val id = seriesKeyPattern.find(key)?.groupValues?.get(1) ?: return emptyList()
        return try {
            showNames?.of(id).orEmpty()
        } catch (e: Exception) {
            logger.warn("no names of {}: {}", id, e.message)
            emptyList()
        }
    }

    private fun officialRuntimeSeconds(key: String): Double? {
        val movie = movieKeyPattern.matchEntire(key)
        val minutes = if (movie != null) {
            if (movie.groupValues[2] != "0") return null
            runtimeLookup?.minutes(movie.groupValues[1], null, null)
        } else {
            val series = seriesKeyPattern.matchEntire(key) ?: return null
            runtimeLookup?.minutes(series.groupValues[1], series.groupValues[2].toInt(), series.groupValues[3].toInt())
        }
        return minutes?.times(60)
    }

    /**
     * Tells which version of the [group] has the length of a version of exactly one other episode of the same season
     * and not the one of the other versions of its own episode, null if the numbering is not suspicious. Incomplete
     * files (under half of the longest version) don't count, and neither does a length which many episodes have
     * (the episodes of a cartoon are all about equally long).
     */
    private fun shiftedNumbering(group: DuplicateGroup, sameByName: Map<String, List<File>>, infos: Map<File, VideoInfo>): String? {
        val own = seriesKeyPattern.matchEntire(group.key) ?: return null
        val versions = completeVersions(listOf(group.keep) + group.remove.filter { it.info.durationSeconds != null })
        val lengths = versions.mapNotNull { it.info.durationSeconds }
        if (lengths.size < 2 || lengths.max() <= lengths.min() * (1 + SHIFT_MIN_DIFFERENCE)) return null
        val otherEpisodes = sameByName.mapNotNull { (otherKey, files) ->
            val other = seriesKeyPattern.matchEntire(otherKey)
            if (other == null || otherKey == group.key || other.groupValues[1] != own.groupValues[1] || other.groupValues[2] != own.groupValues[2]) null
            else files.filter { infos[it]?.durationSeconds != null }.let { readable ->
                val longest = readable.maxOfOrNull { infos.getValue(it).durationSeconds!! } ?: 0.0
                readable.filter { infos.getValue(it).durationSeconds!! >= longest * MIN_COMPLETE_EPISODE_LENGTH }
            }
        }
        for (version in versions) {
            val length = version.info.durationSeconds!!
            // a file of the same release ("Bogabo.S01E02.720p.mkv" and "Bogabo.S01E04.720p.mkv") can't be shifted against
            // this one, the same length is a coincidence
            val tags = releaseTagsOf(version.file)
            fun isMatch(file: File) = releaseTagsOf(file) != tags && kotlin.math.abs(infos.getValue(file).durationSeconds!! - length) <= SHIFT_TOLERANCE_SECONDS
            val matching = otherEpisodes.filter { files -> files.any { isMatch(it) } }
            if (matching.size == 1) {
                val match = matching.single().first { isMatch(it) }
                if (hasSameOffset(version, match, versions, matching.single(), infos)) continue
                return "the episode numbering is probably shifted: '${version.file.name}' (${formatDuration(length)}) has the length of '${match.name}'"
            }
        }
        return null
    }

    /**
     * Whether the release of [version] is longer (or shorter) than the release of [match] by about the same in the episode
     * of each of them, [versions] and [matchEpisode] are their files. Swapped episodes differ in opposite directions.
     */
    private fun hasSameOffset(version: Version, match: File, versions: List<Version>, matchEpisode: List<File>, infos: Map<File, VideoInfo>): Boolean {
        val tags = releaseTagsOf(version.file)
        val matchTags = releaseTagsOf(match)
        val here = versions.singleOrNull { releaseTagsOf(it.file) == matchTags } ?: return false
        val there = matchEpisode.singleOrNull { releaseTagsOf(it) == tags } ?: return false
        val offsetHere = version.info.durationSeconds!! - here.info.durationSeconds!!
        val offsetThere = infos.getValue(there).durationSeconds!! - infos.getValue(match).durationSeconds!!
        return kotlin.math.abs(offsetHere - offsetThere) <= minOf(SAME_OFFSET_TOLERANCE_SECONDS, kotlin.math.abs(offsetHere) * SAME_OFFSET_TOLERANCE)
    }

    // what follows the episode number in the name of a renamed file, the resolution, codec and extension of its release
    private fun releaseTagsOf(file: File): String =
        episodePattern.find(file.name)?.let { file.name.substring(it.range.last + 1) }?.lowercase() ?: file.name.lowercase()

    private fun completeVersions(versions: List<Version>): List<Version> {
        val longest = versions.mapNotNull { it.info.durationSeconds }.maxOrNull() ?: return emptyList()
        return versions.filter { (it.info.durationSeconds ?: 0.0) >= longest * MIN_COMPLETE_EPISODE_LENGTH }
    }

    /**
     * The versions which are equally long among each other ([PARTIAL_SAME_LENGTH], at least [SAME_LENGTH_TOLERANCE_SECONDS]),
     * groups of at least two. Stricter than [MAX_LENGTH_DIFFERENCE], the other versions of the episode differ already.
     */
    private fun equallyLongVersions(versions: List<Version>): List<List<Version>> {
        val clusters = mutableListOf<MutableList<Version>>()
        versions.sortedBy { it.info.durationSeconds!! }.forEach { version ->
            val cluster = clusters.lastOrNull()
            val shortest = cluster?.first()?.info?.durationSeconds
            if (shortest != null && version.info.durationSeconds!! - shortest <= maxOf(SAME_LENGTH_TOLERANCE_SECONDS, shortest * PARTIAL_SAME_LENGTH)) {
                cluster.add(version)
            } else {
                clusters.add(mutableListOf(version))
            }
        }
        return clusters.filter { it.size > 1 }
    }

    private fun haveSameLength(files: List<File>, infos: Map<File, VideoInfo>): Boolean {
        val lengths = files.map { infos[it]?.durationSeconds ?: return false }
        return lengths.max() - lengths.min() <= SAME_LENGTH_TOLERANCE_SECONDS
    }

    /**
     * Whether a version of [length] is cut off next to the [longest] one. An episode is shorter than
     * [MIN_COMPLETE_EPISODE_LENGTH] of it, but not if that is a single episode next to a file with several of them
     * (between 1 / [MERGED_FILE_RATIO_MAX] and 1 / [MERGED_FILE_RATIO_MIN] of it): nothing is deleted then, unless the
     * longest [isOneEpisode] by the official runtime. A movie only
     * under [MIN_COMPLETE_LENGTH], another cut is not a cut off file.
     */
    private fun isIncomplete(key: String, length: Double, longest: Double, isOneEpisode: Boolean): Boolean =
        if (!isEpisodeKey(key)) length < longest * MIN_COMPLETE_LENGTH
        else length < longest * MIN_COMPLETE_EPISODE_LENGTH && (isOneEpisode || length !in longest / MERGED_FILE_RATIO_MAX..longest / MERGED_FILE_RATIO_MIN)

    /** Versions of an episode which differ less than [SIMILAR_LENGTH] are one episode with another recap, intro or ad breaks. */
    private fun haveSimilarLength(versions: List<Version>): Boolean {
        val lengths = versions.map { it.info.durationSeconds!! }
        return lengths.max() <= lengths.min() * (1 + SIMILAR_LENGTH)
    }

    private fun differentLength(versions: List<Version>): Boolean {
        val lengths = versions.map { it.info.durationSeconds!! }
        return lengths.max() > lengths.min() * (1 + MAX_LENGTH_DIFFERENCE)
    }

    /**
     * Reads all files with [probeThreads] threads at once, with the time ffprobe took. A file which can't be read is
     * read once more after the others, a hiccup of the mount must not make a good file look broken.
     */
    private fun probeAll(files: List<File>): Pair<Map<File, ProbeResult>, ProbeStats> {
        val (results, stats) = probeOnce(files)
        val again = files.filter { results[it] !is ProbeResult.Read }
        if (again.isEmpty()) return results to stats
        logger.info("reading {} files which could not be read once more", again.size)
        val (retried, retryStats) = probeOnce(again)
        val merged = results + retried.mapValues { (file, result) ->
            // broken only if ffprobe rejects it both times
            if (result is ProbeResult.Broken && results[file] is ProbeResult.Failed) results.getValue(file) else result
        }
        return merged to ProbeStats(
            files.size, merged.values.count { it !is ProbeResult.Read }, stats.threads, stats.wallMillis + retryStats.wallMillis,
            stats.durationsMillis + retryStats.durationsMillis
        )
    }

    private fun probeOnce(files: List<File>): Pair<Map<File, ProbeResult>, ProbeStats> {
        val results = ConcurrentHashMap<File, ProbeResult>()
        val durations = Collections.synchronizedList(mutableListOf<Long>())
        val done = AtomicInteger()
        val start = System.nanoTime()
        val lastProgress = AtomicLong(start)
        val executor = Executors.newFixedThreadPool(probeThreads.coerceAtLeast(1))
        try {
            executor.invokeAll(files.map { file ->
                Callable {
                    val begin = System.nanoTime()
                    results[file] = videoProbe.probe(file)
                    val millis = (System.nanoTime() - begin) / 1_000_000
                    if (millis > SLOW_PROBE_MILLIS) logger.warn("reading {} took {} ms", file, millis)
                    durations.add(millis)
                    val count = done.incrementAndGet()
                    val now = System.nanoTime()
                    val last = lastProgress.get()
                    if (now - last >= PROGRESS_INTERVAL_NANOS && lastProgress.compareAndSet(last, now)) {
                        val seconds = (now - start) / 1_000_000_000.0
                        val rate = count / seconds
                        logger.info(
                            "probed {} of {} files ({}%) after {} s, {} files/s, about {} s to go",
                            count, files.size, count * 100 / files.size, seconds.toLong(),
                            String.format(Locale.ROOT, "%.1f", rate), ((files.size - count) / rate).toLong()
                        )
                    }
                }
            })
        } finally {
            executor.shutdown()
        }
        val wallMillis = (System.nanoTime() - start) / 1_000_000
        return results to ProbeStats(files.size, results.values.count { it !is ProbeResult.Read }, probeThreads.coerceAtLeast(1), wallMillis, durations.toList())
    }

    private fun probeProblem(result: ProbeResult): String = when (result) {
        is ProbeResult.Read -> "read"
        is ProbeResult.Broken -> result.reason
        is ProbeResult.Failed -> result.reason
    }

    /** Deletes the [loser] with the subtitles which don't move to the version which stays, returns the space of all files it deleted. */
    private fun deleteVersion(group: DuplicateGroup, loser: Version, isTestRun: Boolean, writer: BufferedWriter?): FreedSpace {
        val keep = group.keep
        val reason = group.reasons[loser.file]
        val keepBaseName = keep.file.nameWithoutExtension
        val loserBaseName = loser.file.nameWithoutExtension
        // versions with the same name and another extension (X.mkv, X.avi) share their subtitles, they stay
        val sidecars = if (loserBaseName == keepBaseName && loser.file.parentFile == keep.file.parentFile) emptyList() else sidecarsOf(loser.file)
        // the dubbed version is often a broadcast, which runs faster: its subtitles only fit a version which is equally long
        val lengths = listOf(loser, keep).mapNotNull { it.info.durationSeconds }
        val fitsBoth = (loser.dubbedIn == null) == (keep.dubbedIn == null) || lengths.size < 2 || lengths.max() - lengths.min() <= SAME_LENGTH_TOLERANCE_SECONDS
        // looked up before anything is deleted: without its video a subtitle may look like one of the version which stays
        val keptVariants = sidecarsOf(keep.file).filter { it.extension.lowercase() in subtitleExtensions }
            .mapNotNull { SubtitleDuplicates.variantOf(it.name.removePrefix(keepBaseName)) }.toSet()
        // the file which is still there keeps its subtitles
        if (!isTestRun && !loser.file.delete()) {
            logger.warn("could not delete {}", loser.file)
            writer?.write("FAILED to delete '${loser.file.path}' (${loser.description()})${reason?.let { " - $it" } ?: ""}\n")
            return FreedSpace.NONE
        }
        var freed = if (isTestRun) FreedSpace.NONE else FreedSpace(1, loser.size)
        writer?.write("DELETE '${loser.file.path}' (${loser.description()})${reason?.let { " - $it" } ?: ""}${if (isTestRun) " [test run]" else ""}\n")
        sidecars.forEach { sidecar ->
            val rest = sidecar.name.removePrefix(loserBaseName)
            val target = File(keep.file.parentFile, keepBaseName + rest)
            val isSubtitle = sidecar.extension.lowercase() in subtitleExtensions
            // "en" and "eng" are the same language, the version which stays needs only one of them
            val isThereAlready = target.exists() || SubtitleDuplicates.variantOf(rest)?.let { it in keptVariants } == true
            if (isSubtitle && group.moveSubtitles && fitsBoth && !isThereAlready) {
                writer?.write("MOVE '${sidecar.path}' -> '${target.path}'${if (isTestRun) " [test run]" else ""}\n")
                if (!isTestRun && !sidecar.renameTo(target)) {
                    logger.warn("could not move {} to {}", sidecar, target)
                }
            } else {
                val size = sidecar.length()
                if (!isTestRun && !sidecar.delete()) {
                    logger.warn("could not delete {}", sidecar)
                    writer?.write("FAILED to delete '${sidecar.path}'\n")
                } else {
                    writer?.write("DELETE '${sidecar.path}'${if (isTestRun) " [test run]" else ""}\n")
                    if (!isTestRun) freed += FreedSpace(1, size)
                }
            }
        }
        if (!isTestRun) deleteEmptyFolders(loser.file.parentFile, keep.file.parentFile)
        return freed
    }

    /**
     * The files which belong to a video: same name and another extension or a language in front of it
     * ("Movie.1080p.x264.en.srt" for "Movie.1080p.x264.mkv"). A file belongs to the video with the longest name, so
     * the subtitles of "Movie.1080p.x264.mkv" aren't taken for those of "Movie.1080p.mkv".
     */
    private fun sidecarsOf(video: File): List<File> {
        val folder = video.parentFile ?: return emptyList()
        val files = folder.listFiles()?.filter { it.isFile } ?: return emptyList()
        val baseNames = files.filter { it.extension.lowercase() in videoExtensions }.map { it.nameWithoutExtension }
        val baseName = video.nameWithoutExtension
        return files.filter { file ->
            file != video && file.extension.lowercase() !in videoExtensions && file.name.startsWith("$baseName.") &&
                    baseNames.filter { file.name.startsWith("$it.") }.maxByOrNull { it.length } == baseName
        }
    }

    private fun deleteEmptyFolders(start: File?, stopAt: File?) {
        var folder = start
        while (folder != null && folder != stopAt && folder.isDirectory && folder.list()?.isEmpty() == true) {
            logger.info("RMDIR {}", folder)
            if (!folder.delete()) return
            folder = folder.parentFile
        }
    }

    companion object {
        internal fun isEpisodeKey(key: String) = key.startsWith("series ")

        /**
         * How much bitrate a codec needs for the same picture quality, H.264 = 1.0. Rules of thumb from published
         * encoder comparisons (HEVC saves 40 to 50% against H.264, AV1 about 30% more than HEVC, MPEG-4 part 2 like xvid
         * and DivX needs nearly the double, MPEG-2 more than that), they depend on the encoder and the material.
         * By the `codec_name` of ffprobe.
         */
        val CODEC_BITRATE_NEEDS = mapOf(
            "av1" to 0.45,
            "hevc" to 0.55,
            "vp9" to 0.6,
            "h264" to 1.0,
            "vc1" to 1.15,
            "vp8" to 1.3,
            "wmv3" to 1.3,
            "theora" to 1.6,
            "mpeg4" to 1.9,
            "msmpeg4v3" to 2.2,
            "h263" to 2.2,
            "mpeg2video" to 2.3,
            "msmpeg4v2" to 2.5,
            "wmv2" to 2.5,
            "wmv1" to 2.8,
            "mpeg1video" to 3.5,
        )

        internal fun bitrateNeededByCodec(codec: String?): Double? = codec?.lowercase()?.let { CODEC_BITRATE_NEEDS[it] }

        /** 2 for the modern codecs (AV1, HEVC, VP9), 1 for the H.264 class, 0 for the older ones. */
        internal fun codecGenerationOf(codec: String?): Int = when (val needs = bitrateNeededByCodec(codec)) {
            null -> 1
            else -> if (needs <= 0.7) 2 else if (needs <= 1.3) 1 else 0
        }

        /** How often the progress of the reading is written to the log. */
        private const val PROGRESS_INTERVAL_NANOS = 10_000_000_000L

        /** Reading a file which takes longer than this is written to the log (a slow disk, a damaged file). */
        private const val SLOW_PROBE_MILLIS = 10_000

        /**
         * A version from 15% shorter to 30% longer than the official runtime is the whole movie or episode (the
         * databases are not exact, a version may have a recap or credits). Even longer: several episodes in one file.
         */
        internal const val RUNTIME_SHORTER = 0.15
        internal const val RUNTIME_LONGER = 0.30

        private val movieKeyPattern = "movie \\{?((?:tmdb|tvdb)-\\d+)}? pt(\\d+)".toRegex()

        /** A movie which is there whole (part 0) and in parts, with the [keysByPart] and [filesByPart] of [duplicateKey]. */
        class WholeAndInParts<T>(val key: String, val keysByPart: Map<Int, String>, val filesByPart: Map<Int, List<T>>) {
            val files: List<T> get() = filesByPart.values.flatten()
        }

        /**
         * The movies among the [keyed] files ([duplicateKey]) which are there whole and in parts ("- pt1", "- pt2"). Their
         * keys differ, so they are not the same by name, but the parts together are another version of the whole movie.
         */
        internal fun <T> wholeAndInParts(keyed: List<Pair<String, T>>): List<WholeAndInParts<T>> =
            keyed.mapNotNull { (key, file) -> movieKeyPattern.matchEntire(key)?.let { match -> Triple(match.groupValues[1], match.groupValues[2].toInt(), key to file) } }
                .groupBy { it.first }
                .filterValues { entries -> entries.any { it.second == 0 } && entries.any { it.second > 0 } }
                .toSortedMap()
                .map { (id, entries) ->
                    WholeAndInParts(
                        "movie {$id} whole and in parts",
                        entries.associate { it.second to it.third.first }.toSortedMap(),
                        entries.groupBy({ it.second }, { it.third.second }).toSortedMap(),
                    )
                }
        private val episodeOfKeyPattern = " S\\d+E\\d+\\S*$".toRegex()

        /** The folders of a show whose files are no episodes, whatever number they have in their name. */
        private val extraFolderNames = setOf(
            "featurettes", "extras", "deleted scenes", "behind the scenes", "interviews", "trailers", "scenes", "shorts", "bonus", "samples", "sample",
        )
        private val seriesKeyPattern = "series \\{?((?:tmdb|tvdb)-\\d+)}? S(\\d+)E(\\d+)".toRegex()

        /** A movie version shorter than this part of the longest one is an incomplete file (or another cut), it is deleted. */
        private const val MIN_COMPLETE_LENGTH = 0.5

        /**
         * An episode version shorter than this part of the longest one is an incomplete file, it is deleted, unless the
         * longest one is between [MERGED_FILE_RATIO_MIN] and [MERGED_FILE_RATIO_MAX] times as long: that may be several episodes.
         */
        private const val MIN_COMPLETE_EPISODE_LENGTH = 0.8
        private const val MERGED_FILE_RATIO_MIN = 1.8
        private const val MERGED_FILE_RATIO_MAX = 6.0

        /**
         * Versions of an episode which differ less than this (the other side of [MIN_COMPLETE_EPISODE_LENGTH]) are
         * decided like equally long ones if no official runtime says otherwise: the better quality stays. Not for movies,
         * a second file may be a CD part.
         */
        private const val SIMILAR_LENGTH = 0.25

        /** Versions of an episode which differ more than this in length and match another episode of the season by length are suspected to be numbered differently. */
        private const val SHIFT_MIN_DIFFERENCE = 0.03
        private const val SHIFT_TOLERANCE_SECONDS = 2.0

        /** Two releases differ by the same in two episodes if the differences are this close, in seconds and as a part of them. */
        private const val SAME_OFFSET_TOLERANCE_SECONDS = 20.0
        private const val SAME_OFFSET_TOLERANCE = 0.25
        private const val SAME_LENGTH_TOLERANCE_SECONDS = 2.0

        /** Versions which differ more in length are not the same content. */
        private const val MAX_LENGTH_DIFFERENCE = 0.05

        /** In a group which is not decided because of the lengths, versions which differ less are the same content (other logos or credits). */
        private const val PARTIAL_SAME_LENGTH = 0.01

        private val standardHeights = listOf(4320, 2160, 1440, 1080, 720, 576, 480, 360, 240)

        /**
         * The class of the picture (1080 for 1920x1080, but also for a cropped 1920x800): the picture is as high as a
         * 16:9 picture of this width, or as it really is if that is more.
         */
        internal fun resolutionClassOf(info: VideoInfo): Int {
            val height = maxOf(info.height ?: 0, ((info.width ?: 0) * 9 / 16))
            return standardHeights.firstOrNull { height >= it * 0.9 } ?: if (height > 0) height else 0
        }

        internal fun formatDuration(seconds: Double): String {
            val total = seconds.toLong()
            return String.format(Locale.ROOT, "%d:%02d:%02d", total / 3600, total / 60 % 60, total % 60)
        }

        private val duplicateMarkPattern = "(?i)\\.dup(\\d+)$".toRegex()

        /** The number of the "name.dupN.ext" mark the rename run gives a video whose name was taken, 0 for a file without one. */
        internal fun duplicateMarkOf(file: File): Int =
            duplicateMarkPattern.find(file.nameWithoutExtension)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        private val episodePattern = "(?i)(?<![a-z0-9])S(\\d{1,3})E(\\d{1,4})(-E\\d{1,4}|[a-z])?(?![0-9a-z])".toRegex()

        /**
         * What makes video files the same movie or episode, null for everything which is not compared: no video, no
         * remote media id, extras, files outside of the movies and shows of the library.
         */
        internal fun duplicateKey(file: File): String? {
            return if (file.extension.lowercase() in videoExtensions) mediaKey(file) else null
        }

        /** The movie or episode a file of the library belongs to, also for a subtitle, null if its name doesn't tell. */
        internal fun mediaKey(file: File): String? {
            val folders = generateSequence(file.parentFile) { it.parentFile }.map { it.name }.toList()
            return when {
                "Movies" in folders -> movieKey(file)
                "Series-Shows" in folders -> episodeKey(file)
                else -> null
            }
        }

        private fun movieKey(file: File): String? {
            val idMatch = remoteMediaIdPattern.findAll(file.name).lastOrNull() ?: return null
            // the title in front of the id may hold a word of an extra ("The Bogabo Interview (2014) {tmdb-…}")
            if (isMovieExtra(file, file.name.substring(0, idMatch.range.first))) return null
            // only what follows the id: the title in front of it may say "Part 2" itself
            val part = LibraryPaths.moviePartPattern.find(file.nameWithoutExtension.drop(idMatch.range.last + 1))?.groupValues?.get(1)?.toInt() ?: 0
            return "movie ${idMatch.value.lowercase()} pt$part"
        }

        /** The title in front of the episode number of the file name ("Bogabo TAS" of "Bogabo TAS.S01E02.1080p.mp4"), null if there is none. */
        internal fun episodeTitleOf(file: File): String? {
            val name = file.nameWithoutExtension
            return episodePattern.find(name)?.let { name.substring(0, it.range.first) }?.trim(' ', '.', '-', '_')?.takeIf { it.isNotEmpty() }
        }

        /** Whether the files of an episode have different titles in front of their numbers, then they may not be the same. */
        internal fun haveDifferentTitles(files: List<File>): Boolean = differentTitlesOf(files).size > 1

        /**
         * The titles of the files, one for all spellings of the same title. Two titles which are both names of the show
         * (the name of its folder or one of the [officialNames] of TMDB/TVDB, "House" and "House MD") are the same too.
         */
        internal fun differentTitlesOf(files: List<File>, officialNames: List<String> = emptyList()): List<String> {
            val show = files.firstNotNullOfOrNull { showTitleOf(it) }
            val main = show ?: officialNames.firstOrNull()
            val names = (listOfNotNull(show) + officialNames.filter { main == null || !isRelatedWork(it, main) }).distinct()
            return files.mapNotNull { file -> episodeTitleOf(file)?.let { LibraryPaths.withoutYearOfShow(it, showFolderNameOf(file).orEmpty()) } }.fold(emptyList()) { titles, title ->
                if (titles.any {
                        isSameSpelling(it, title) || isShowTitleWithWordsInFront(it, title, show) || isShowTitleWithWordsInFront(title, it, show) ||
                                isShowTitleCutShort(it, title, show) || isShowTitleCutShort(title, it, show) ||
                                (isNameOfShow(it, names) && isNameOfShow(title, names))
                    }) titles
                else titles + title
            }
        }

        private fun isSameSpelling(first: String, second: String): Boolean =
            isSameTitle(first, second) || isCutAtDash(first, second) || isCutAtDash(second, first)

        /**
         * Whether [title] is one of the [names] of the show, or names of it joined by a dash ("Bogabo - Nuk Apuziperot",
         * the title and the original one), which is then the same title whatever the lengths of the versions.
         */
        private fun isNameOfShow(title: String, names: List<String>): Boolean {
            fun isName(part: String) = names.any { isSameSpelling(part, it) }
            return isName(title) || title.split(alternativeTitleSeparator).let { parts -> parts.size > 1 && parts.all(::isName) }
        }

        /**
         * Whether [short] is [long] cut off at a dash inside its last word, as a renamer which ends the title at a dash
         * does ("Hawaii Five" of "Hawaii Five-0"). A dash between spaces is an alternative title, not this.
         */
        private fun isCutAtDash(short: String, long: String): Boolean =
            dashInLastWord.find(long)?.let { isSameTitle(long.substring(0, it.range.first), short) } == true

        private val dashInLastWord = "(?<=[\\p{L}\\p{N}])-(?=[\\p{L}\\p{N}]+$)".toRegex()

        /**
         * Whether the official name [name] is another work than the [show]: a sequel or a part of it which the database
         * lists as a name of the show too ("Overlord III" of "Overlord", "Greed Island" of "Greed Island Final"). It has
         * a number the show hasn't, or one of them is the other with a number or a word like "Final" or "OVA" behind it.
         */
        private fun isRelatedWork(name: String, show: String): Boolean {
            val nameWords = titleWords(name)
            val showWords = titleWords(show)
            if (!showWords.containsAll(nameWords.filter { it in numerals })) return true
            val (shorter, longer) = if (nameWords.size < showWords.size) nameWords to showWords else showWords to nameWords
            return longer.size > shorter.size && longer.take(shorter.size) == shorter &&
                    longer.drop(shorter.size).any { it in numerals || it.all(Char::isDigit) || it in sequelWords }
        }

        private val sequelWords = setOf("final", "part", "season", "chapter", "ova", "oav", "ona", "special", "specials", "movie", "film")

        /** The title of the show from the name of its folder ("The Office (US)" of "The Office (US) {tvdb-73244}"), null if there is none. */
        private fun showTitleOf(file: File): String? =
            showFolderNameOf(file)?.replace(parenthesizedYearPattern, " ")?.trim()?.takeIf { it.isNotEmpty() }

        /** The name of the folder of the show without its id, with the year if it has one ("Bogabo (2021)"). */
        private fun showFolderNameOf(file: File): String? =
            generateSequence(file.parentFile) { it.parentFile }.firstOrNull { remoteMediaIdPattern.containsMatchIn(it.name) }?.name
                ?.replace(remoteMediaIdPattern, " ")?.trim()

        private val parenthesizedYearPattern = "\\((?:19|20)\\d{2}\\)".toRegex()

        /**
         * Whether [title] is the title of the [show] and [other] is it with words in front, the creator or the franchise
         * ("Frank Herberts Dune", "Star Wars Andor"). Words behind it are not the same, they are a sequel or a season
         * ("Overlord III", "Hunter x Hunter - OAV").
         */
        private fun isShowTitleWithWordsInFront(title: String, other: String, show: String?): Boolean {
            if (show == null || !isSameTitle(title, show)) return false
            val showWords = titleWords(show)
            val otherWords = titleWords(other)
            return otherWords.size > showWords.size && otherWords.takeLast(showWords.size) == showWords
        }

        /**
         * Whether [title] is the show with its last words left out ("Bogabo Nuk" for "Bogabo Nuk Dobi") and [other] is
         * the show. Not if what is left out is a sequel or a season ("Final", "OVA", a number): that is another work.
         * Only a high number at the end ([MIN_NUMBER_OF_A_NAME]) is part of the name, "Bogabo" is "Bogabo 5" then.
         */
        private fun isShowTitleCutShort(title: String, other: String, show: String?): Boolean {
            if (show == null || !isSameTitle(other, show)) return false
            val showWords = titleWords(show)
            val words = titleWords(title)
            val numberOfName = numberAtEnd.find(show)?.value?.toIntOrNull()?.takeIf { it >= MIN_NUMBER_OF_A_NAME }
            if (numberOfName != null && words == showWords.dropLast(1)) return true
            return words.size >= 2 && words.size < showWords.size && showWords.take(words.size) == words &&
                    showWords.drop(words.size).none { it in numerals || it in sequelWords }
        }

        /**
         * A show whose title ends with this number or a higher one, in digits, is named that way. A lower one or a
         * roman one ("Bogabo 2", "Bogabo III") may be a sequel, whose folder can hold files of the first show.
         */
        private const val MIN_NUMBER_OF_A_NAME = 5
        private val numberAtEnd = "(?<=\\s)\\d+$".toRegex()

        // "ou" and "uu" of a Japanese title romanized with long vowels ("Tankoufu", "Uchuu") are the short ones in another spelling ("Tankofu", "Uchu")
        private fun withLongVowelsShortened(title: String): String = title.replace("ou", "o").replace("uu", "u").replace("oo", "o")

        /** Whether all titles are the shortest one, some with an alternative title after a dash. */
        private fun haveAlternativeTitles(titles: List<String>): Boolean {
            val shortest = titles.minBy { it.length }
            return titles.all { title ->
                isSameTitle(title, shortest) || alternativeTitleSeparator.findAll(title).any { isSameTitle(title.substring(0, it.range.first), shortest) }
            }
        }

        // a dash between spaces, dots or underscores, not the one of a word like "Spider-Gofe"
        private val alternativeTitleSeparator = "[ ._]+-[ ._]+".toRegex()

        /**
         * Case, punctuation, spacing and a leading "the" don't count, so "The.C.I.K.E" and "Cike" are the same. One of
         * the titles may start with a possessive the other leaves out ("Bogabo's Nuk Apuziperot", "Nuk Apuziperot").
         */
        private fun isSameTitle(first: String, second: String): Boolean {
            val firstWords = titleWords(first)
            val secondWords = titleWords(second)
            val firstTitle = firstWords.joinToString("")
            val secondTitle = secondWords.joinToString("")
            return firstTitle == secondTitle || withLongVowelsShortened(firstTitle) == withLongVowelsShortened(secondTitle) ||
                    withoutPossessive(firstWords) == secondTitle || withoutPossessive(secondWords) == firstTitle ||
                    isAbbreviation(firstWords, secondWords) || isAbbreviation(secondWords, firstWords)
        }

        // "Nuk BAD" for "Nuk Bogabo Apuziperot Dobi": one word stands for the initials of at least three words, the
        // others are the same. A number word may be a digit in it ("DS9" for "Deep Space Nine").
        private fun isAbbreviation(short: List<String>, long: List<String>): Boolean {
            val replaced = long.size - short.size + 1
            return replaced >= 3 && short.indices.any { index ->
                short[index].length == replaced &&
                        short.take(index) == long.take(index) &&
                        short.drop(index + 1) == long.drop(index + replaced) &&
                        long.subList(index, index + replaced).withIndex().all { (position, word) ->
                            val letter = short[index][position]
                            letter == word.first() || (letter.isDigit() && numberWords[letter.digitToInt()] == word)
                        }
            }
        }

        private val numberWords = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")

        // the country of a show behind its title ("The Office US", "The Office (US)"), it tells the show apart from
        // another one of the same title, the folder of the show does that already
        private val countryCodes = setOf("us", "uk", "au", "nz", "ca")

        private fun titleWords(title: String): List<String> =
            title.lowercase().replace(templatePlaceholder, " ").replace("&", " and ").replace("['’]".toRegex(), "").replace("[^\\p{L}\\p{N}]+".toRegex(), " ")
                .trim().removePrefix("the ").split(" ").let { words -> if (words.size > 1 && words.last() in countryCodes) words.dropLast(1) else words }
                .let(::withNumerals)

        /**
         * Roman numerals and ordinals as digits, so "Lupin III" and "Lupin the Third" (and "2nd" and "Second") are the
         * same. "I", "V" and "X" stay words, they are often just that ("Hunter x Hunter").
         */
        private fun withNumerals(words: List<String>): List<String> = words.foldIndexed(emptyList()) { index, result, word ->
            val numeral = numerals[word]
            when {
                numeral == null -> result + word
                // "the" in front of an ordinal belongs to it: "Lupin the Third"
                index > 0 && words[index - 1] == "the" && word in ordinalWords -> result.dropLast(1) + numeral
                else -> result + numeral
            }
        }

        private val ordinalWords = listOf("second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")

        // the digits themselves are numerals too, a numeral of a title is always a digit after [withNumerals]
        private val numerals: Map<String, String> = (2..10).associate { it.toString() to it.toString() } +
                listOf("ii", "iii", "iv", "vi", "vii", "viii", "ix").zip(listOf(2, 3, 4, 6, 7, 8, 9)).associate { (roman, number) -> roman to number.toString() } +
                ordinalWords.mapIndexed { index, word -> word to (index + 2).toString() } +
                listOf("2nd", "3rd", "4th", "5th", "6th", "7th", "8th", "9th", "10th").mapIndexed { index, word -> word to (index + 2).toString() }

        // a placeholder of a naming template which was never filled in ("}{serie}{ Bogabo"), its braces go with the punctuation
        private val templatePlaceholder = "\\{[^{}]*}".toRegex()

        // the apostrophe is not part of the names in the library, so a first word ending in "s" counts. At least two
        // words have to remain, a single one says too little.
        private fun withoutPossessive(words: List<String>): String? =
            words.takeIf { it.size > 2 && it.first().endsWith("s") }?.drop(1)?.joinToString("")

        private fun episodeKey(file: File): String? {
            // the id is in the name of the folder of the show
            val id = remoteMediaIdPattern.findAll(file.parentFile?.absolutePath ?: return null).lastOrNull()?.value?.lowercase() ?: return null
            val foldersInShow = generateSequence(file.parentFile) { it.parentFile }.takeWhile { !remoteMediaIdPattern.containsMatchIn(it.name) }
            if (foldersInShow.any { it.name.lowercase() in extraFolderNames }) return null
            val match = episodePattern.find(file.nameWithoutExtension) ?: return null
            val season = match.groupValues[1].toInt()
            val episode = match.groupValues[2].toInt()
            return "series $id S%02dE%02d%s".format(season, episode, match.groupValues[3].lowercase())
        }
    }
}
