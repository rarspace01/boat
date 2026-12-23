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
        /** The languages asked for at another time than [searchedAt], with when and who answered then. */
        val earlier: Map<String, Answer>? = null,
    ) {
        private fun answer(language: String): Answer = earlier?.get(language) ?: Answer(searchedAt, providers)

        /** This lookup with what [old], one of the same file, tells of the languages which weren't asked for again. */
        fun with(old: Lookup): Lookup {
            if (old.size != size || old.modified != modified) return this
            val kept = old.languages.filter { language ->
                language !in languages && (old.idSearched || old.matches.any { it.hashMatch && it.language == language })
            }
            if (kept.isEmpty()) return this
            return copy(languages = languages + kept, matches = matches + old.matches.filter { it.language in kept }, earlier = kept.associateWith(old::answer))
        }

        /**
         * Whether it still tells what OpenSubtitles and the [enabled] providers have for the file in [wanted] at [now].
         * A provider which wasn't asked (it failed, or it came since) only matters for a language without a hash match.
         */
        fun isValid(size: Long, modified: Long, wanted: Collection<String>, now: Instant, enabled: Collection<String> = emptyList()): Boolean {
            if (size != this.size || modified != this.modified || !languages.containsAll(wanted)) return false
            val withoutHashMatch = wanted.filter { language -> matches.none { it.hashMatch && it.language == language } }
            if (!idSearched && withoutHashMatch.isNotEmpty()) return false
            if (withoutHashMatch.any { !answer(it).providers.orEmpty().containsAll(enabled) }) return false
            val again = if (matches.any { it.language in wanted }) FOUND_AGAIN_AFTER else NONE_AGAIN_AFTER
            return wanted.all { Instant.ofEpochMilli(answer(it).searchedAt).plus(again).isAfter(now) }
        }
    }

    data class Answer(val searchedAt: Long, val providers: List<String>?)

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

    /**
     * boat changed the video at [from] of [sizeBefore] itself, it is at [to] now with the new [size], [modified] and
     * [hash]: what was found for it still counts.
     */
    fun follow(from: String, sizeBefore: Long, to: String, size: Long, modified: Long, hash: String?): Unit = synchronized(lock) {
        val lookup = loaded()[from]?.takeIf { it.size == sizeBefore } ?: return
        if (from != to) loaded().remove(from)
        put(to, lookup.copy(size = size, modified = modified, hash = hash))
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
