package boat.subtitles

import boat.core.AtomicFile
import boat.core.LoggerDelegate
import com.google.gson.Gson
import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * What OpenSubtitles (and the other [SubtitleProvider]s) had for the videos of the library, by their path below the library root, so the lookup only asks
 * again for the new or changed files and after a while ([FOUND_AGAIN_AFTER], [NONE_AGAIN_AFTER]): subtitles are often
 * uploaded days after an episode. Kept in [file] (null only in memory), which is written every [saveEvery] lookups too.
 */
class SubtitleLookupCache(private val file: File?, private val saveEvery: Int = 100) {

    /**
     * [hash] null if the file can't be hashed, [languages] the ones searched for. [matches] has the hash matches and,
     * for the languages without one, the subtitles found by id ([SubtitleMatch.hashMatch] false). [idSearched] false in
     * a lookup of before the search by id: one without a hash match is looked up again. [providers] the other
     * [SubtitleProvider]s which answered (null in a lookup of before there were any).
     */
    data class Lookup(
        val size: Long,
        val modified: Long,
        val hash: String?,
        val languages: List<String>,
        val searchedAt: Long,
        val matches: List<SubtitleMatch>,
        val idSearched: Boolean = true,
        val providers: List<String>? = null,
    ) {
        /**
         * Whether it still tells what OpenSubtitles and the [enabled] providers have for the file in [wanted] at [now].
         * A provider which wasn't asked (it failed, or it came since) only matters for a language without a hash match.
         */
        fun isValid(size: Long, modified: Long, wanted: Collection<String>, now: Instant, enabled: Collection<String> = emptyList()): Boolean {
            if (size != this.size || modified != this.modified || !languages.containsAll(wanted)) return false
            val withoutHashMatch = wanted.any { language -> matches.none { it.hashMatch && it.language == language } }
            if (!idSearched && withoutHashMatch) return false
            if (withoutHashMatch && !providers.orEmpty().containsAll(enabled)) return false
            val again = if (matches.any { it.language in wanted }) FOUND_AGAIN_AFTER else NONE_AGAIN_AFTER
            return Instant.ofEpochMilli(searchedAt).plus(again).isAfter(now)
        }
    }

    private class Content(val version: Int, val lookups: Map<String, Lookup>)

    private val lock = Any()
    private var lookups: MutableMap<String, Lookup>? = null
    private var unsaved = 0

    private fun loaded(): MutableMap<String, Lookup> = lookups ?: load().also { lookups = it }

    private fun load(): MutableMap<String, Lookup> {
        val source = file?.takeIf { it.isFile } ?: return HashMap()
        return try {
            val content = source.bufferedReader().use { gson.fromJson(it, Content::class.java) }
            if (content?.version == VERSION) HashMap(content.lookups) else HashMap()
        } catch (e: Exception) {
            logger.warn("the subtitle lookup cache {} can't be read, starting empty: {}", source, e.message)
            HashMap()
        }
    }

    fun get(relativePath: String): Lookup? = synchronized(lock) { loaded()[relativePath] }

    fun put(relativePath: String, lookup: Lookup) {
        synchronized(lock) {
            loaded()[relativePath] = lookup
            if (++unsaved >= saveEvery) save()
        }
    }

    fun save() {
        synchronized(lock) {
            val target = file ?: return
            val current = lookups ?: return
            if (unsaved == 0) return
            try {
                AtomicFile.write(target) { gson.toJson(Content(VERSION, current), it) }
                unsaved = 0
            } catch (e: Exception) {
                logger.warn("the subtitle lookup cache can't be written to {}: {}", target, e.message)
            }
        }
    }

    companion object {
        private val logger by LoggerDelegate()
        private val gson = Gson()

        private const val VERSION = 1
        const val FILE_NAME = "subtitleLookupCache.json"

        val FOUND_AGAIN_AFTER: Duration = Duration.ofDays(30)
        val NONE_AGAIN_AFTER: Duration = Duration.ofDays(7)

        /** The cache file in `CACHE_DIR`, in the working directory if it isn't set (like the probe cache). */
        fun file(cacheDir: String?): File = cacheDir?.takeIf { it.isNotBlank() }?.let { File(it, FILE_NAME) } ?: File(FILE_NAME)
    }
}
