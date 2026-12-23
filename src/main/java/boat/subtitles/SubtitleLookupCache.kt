package boat.subtitles

import boat.core.CacheStore
import boat.core.LegacyCacheFile
import boat.core.MongoCacheStore
import boat.core.StoredCache
import org.springframework.data.mongodb.core.MongoTemplate
import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * What OpenSubtitles (and the other [SubtitleProvider]s) had for the videos of the library, by their path below the library root, so the lookup only asks
 * again for the new or changed files and after a while ([FOUND_AGAIN_AFTER], [NONE_AGAIN_AFTER]): subtitles are often
 * uploaded days after an episode. Kept in the [store] (MongoDB, null only in memory), which is written every [saveEvery] lookups
 * too. The [legacyFile] it was kept in before is taken over once, see [StoredCache].
 */
class SubtitleLookupCache(store: CacheStore<Lookup>?, legacyFile: File? = null, saveEvery: Int = 100) {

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

        /** Those of the [enabled] providers which didn't answer for [language], they failed or came since. */
        fun unanswered(language: String, enabled: Collection<String>): List<String> = enabled - answer(language).providers.orEmpty().toSet()

        /**
         * This lookup after the [answered] providers, which were missing, were asked for [languages] as well: [found] is
         * all there is of these now. They still count from when they were searched for first.
         */
        fun completed(languages: Collection<String>, found: List<SubtitleMatch>, answered: Collection<String>): Lookup {
            val answers = this.languages.associateWith { language ->
                answer(language).let { if (language in languages) it.copy(providers = (it.providers.orEmpty() + answered).distinct().sorted()) else it }
            }
            val all = matches.filter { it.language !in languages } + found
            val same = answers.values.distinct().singleOrNull() ?: return copy(matches = all, earlier = answers)
            return copy(matches = all, searchedAt = same.searchedAt, providers = same.providers, earlier = null)
        }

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
            if (withoutHashMatch.any { unanswered(it, enabled).isNotEmpty() }) return false
            val again = if (matches.any { it.language in wanted }) FOUND_AGAIN_AFTER else NONE_AGAIN_AFTER
            return wanted.all { Instant.ofEpochMilli(answer(it).searchedAt).plus(again).isAfter(now) }
        }
    }

    data class Answer(val searchedAt: Long, val providers: List<String>?)

    private val lookups = StoredCache(
        "subtitle lookup cache", store, saveEvery, legacyFile?.let { LegacyCacheFile.versioned(it, "lookups", VERSION, Lookup::class.java) },
    )

    fun get(relativePath: String): Lookup? = lookups[relativePath]

    fun put(relativePath: String, lookup: Lookup) = lookups.put(relativePath, lookup)

    /**
     * boat changed the video at [from] of [sizeBefore] itself, it is at [to] now with the new [size], [modified] and
     * [hash]: what was found for it still counts.
     */
    fun follow(from: String, sizeBefore: Long, to: String, size: Long, modified: Long, hash: String?) {
        val lookup = get(from)?.takeIf { it.size == sizeBefore } ?: return
        if (from != to) lookups.remove(from)
        put(to, lookup.copy(size = size, modified = modified, hash = hash))
    }

    /** Forgets the videos below the [categories] folders which are not in [existing] and which [isGone] tells are gone. */
    fun retainOnly(categories: List<String>, existing: Set<String>, isGone: (String) -> Boolean) =
        lookups.removeIf { path -> path !in existing && categories.any { path.startsWith("$it/") } && isGone(path) }

    fun save() = lookups.save()

    companion object {
        private const val VERSION = 1
        const val COLLECTION = "subtitle_lookups"
        const val FILE_NAME = "subtitleLookupCache.json"

        val FOUND_AGAIN_AFTER: Duration = Duration.ofDays(30)
        val NONE_AGAIN_AFTER: Duration = Duration.ofDays(7)

        fun store(template: MongoTemplate): CacheStore<Lookup> = MongoCacheStore(template, COLLECTION, VERSION, Lookup::class.java)

        /** The file it was kept in before, in `CACHE_DIR` or the working directory. */
        fun file(cacheDir: String?): File = cacheDir?.takeIf { it.isNotBlank() }?.let { File(it, FILE_NAME) } ?: File(FILE_NAME)
    }
}
