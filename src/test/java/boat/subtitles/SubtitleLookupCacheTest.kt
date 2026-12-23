package boat.subtitles

import boat.core.InMemoryCacheStore
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant

internal class SubtitleLookupCacheTest {

    private val now = Instant.parse("2026-12-20T12:00:00Z")
    private val match = SubtitleMatch("en", null, false, false, 1, true, 7, null)

    private fun lookup(matches: List<SubtitleMatch>, searchedAgo: Duration, languages: List<String> = listOf("en", "de")) =
        SubtitleLookupCache.Lookup(100, 200, "8e245d9679d31e12", languages, now.minus(searchedAgo).toEpochMilli(), matches)

    @Test
    fun `should ask again for a changed file, other languages and after a while`() {
        val found = lookup(listOf(match), Duration.ofDays(20))
        assertThat(found.isValid(100, 200, listOf("en"), now)).isTrue()
        assertThat(found.isValid(100, 201, listOf("en"), now)).isFalse()
        assertThat(found.isValid(101, 200, listOf("en"), now)).isFalse()
        assertThat(found.isValid(100, 200, listOf("fr"), now)).isFalse()
        assertThat(lookup(listOf(match), Duration.ofDays(31)).isValid(100, 200, listOf("en"), now)).isFalse()
        // nothing found yet: subtitles are often uploaded days later
        assertThat(lookup(emptyList(), Duration.ofDays(6)).isValid(100, 200, listOf("en"), now)).isTrue()
        assertThat(lookup(emptyList(), Duration.ofDays(8)).isValid(100, 200, listOf("en"), now)).isFalse()
        assertThat(lookup(listOf(match), Duration.ofDays(8)).isValid(100, 200, listOf("de"), now)).isFalse()
    }

    @Test
    fun `should keep the lookups after a restart`() {
        val store = InMemoryCacheStore<SubtitleLookupCache.Lookup>()
        val lookup = lookup(listOf(match), Duration.ZERO)
        SubtitleLookupCache(store).apply { put("Series-Shows/D/Dobi/Dobi.S01E01.mkv", lookup) }.save()

        assertThat(SubtitleLookupCache(store).get("Series-Shows/D/Dobi/Dobi.S01E01.mkv")).isEqualTo(lookup)
    }

    @Test
    fun `should look a video without a hash match up again when it was looked up before the search by id`(@TempDir base: File) {
        val file = File(base, SubtitleLookupCache.FILE_NAME).apply {
            // as written before the search by id, without idSearched
            writeText("""{"version":1,"lookups":{
                "a.mkv":{"size":100,"modified":200,"hash":"h","languages":["en","de"],"searchedAt":${now.toEpochMilli()},"matches":[]},
                "b.mkv":{"size":100,"modified":200,"hash":"h","languages":["en","de"],"searchedAt":${now.toEpochMilli()},
                  "matches":[{"language":"en","hearingImpaired":false,"foreignPartsOnly":false,"downloadCount":1,"hashMatch":true,"fileId":7}]}}}""")
        }
        val cache = SubtitleLookupCache(InMemoryCacheStore(), file)

        assertThat(cache.get("a.mkv")!!.isValid(100, 200, listOf("en"), now)).isFalse()
        assertThat(cache.get("b.mkv")!!.isValid(100, 200, listOf("en"), now)).isTrue()
        assertThat(cache.get("b.mkv")!!.isValid(100, 200, listOf("en", "de"), now)).isFalse()
        assertThat(lookup(emptyList(), Duration.ZERO).isValid(100, 200, listOf("en"), now)).isTrue()
    }

    @Test
    fun `should start empty from a broken file`(@TempDir base: File) {
        val file = File(base, SubtitleLookupCache.FILE_NAME).apply { writeText("{broken") }

        assertThat(SubtitleLookupCache(InMemoryCacheStore(), file).get("a.mkv")).isNull()
        assertThat(file).exists()
    }

    @Test
    fun `should look a video without a hash match up again for a provider which wasn't asked`() {
        val enabled = listOf("bsplayer", "subvault")
        val none = lookup(emptyList(), Duration.ZERO)
        assertThat(none.isValid(100, 200, listOf("en"), now, enabled)).isFalse()
        assertThat(none.copy(providers = listOf("bsplayer")).isValid(100, 200, listOf("en"), now, enabled)).isFalse()
        assertThat(none.copy(providers = enabled).isValid(100, 200, listOf("en"), now, enabled)).isTrue()
        // a hash match needs nobody else
        assertThat(lookup(listOf(match), Duration.ZERO).isValid(100, 200, listOf("en"), now, enabled)).isTrue()

        val store = InMemoryCacheStore<SubtitleLookupCache.Lookup>()
        val fromProvider = match.copy(fileId = null, provider = "bsplayer", url = "http://s1.api.bsplayer-subtitles.com/x")
        val kept = lookup(listOf(fromProvider), Duration.ZERO).copy(providers = enabled)
        SubtitleLookupCache(store).apply { put("a.mkv", kept) }.save()
        assertThat(SubtitleLookupCache(store).get("a.mkv")).isEqualTo(kept)
        assertThat(SubtitleLookupCache(store).get("a.mkv")!!.matches.single().downloadable).isTrue()
    }
}

