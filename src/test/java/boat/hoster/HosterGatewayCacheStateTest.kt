package boat.hoster

import boat.search.SearchHit
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class HosterGatewayCacheStateTest {

    private fun hit(index: Int) = SearchHit("E", name = "Release.$index", magnetUri = "magnet:?xt=urn:btih:" + String.format("%040x", index))

    private fun hoster(name: String, prio: Int, cachedIds: (List<SearchHit>) -> Set<String>): MultifileHoster =
        hosterWithFiles(name, prio) { hits -> cachedIds(hits).associateWith { null } }

    private fun hosterWithFiles(name: String, prio: Int, cachedFiles: (List<SearchHit>) -> Map<String, List<String>?>): MultifileHoster = mockk {
        every { getName() } returns name
        every { getPrio() } returns prio
        every { cachedTorrentFiles(any()) } answers { cachedFiles(firstArg()) }
    }

    @Test
    fun shouldNameEveryHosterWhichHasAHitCachedAndKeepTheOrder() {
        val hits = (1..3).map { hit(it) }
        val gateway = HosterGateway(listOf(
            hoster("Second", 2) { setOf(it[1].torrentId, it[2].torrentId) },
            hoster("First", 1) { setOf(it[1].torrentId) },
        ))

        val result = gateway.getCachedStateOfTorrents(hits)

        assertThat(result.map { it.name }).containsExactly("Release.1", "Release.2", "Release.3")
        // by the prio of the hosters
        assertThat(result.map { it.cached }).containsExactly(emptyList(), listOf("First", "Second"), listOf("Second"))
    }

    @Test
    fun shouldLeaveTheHitsAsTheyWere() {
        val hits = listOf(hit(1), hit(2).copy(cached = listOf("Earlier")))
        val gateway = HosterGateway(listOf(hoster("Hoster", 1) { ids -> ids.map { it.torrentId }.toSet() }))

        val result = gateway.getCachedStateOfTorrents(hits)

        assertThat(result.map { it.cached }).containsExactly(listOf("Hoster"), listOf("Earlier", "Hoster"))
        assertThat(hits.map { it.cached }).containsExactly(emptyList(), listOf("Earlier"))
    }

    @Test
    fun shouldReturnTheSameHitIfNoHosterHasItCached() {
        val hits = listOf(hit(1))
        val gateway = HosterGateway(listOf(hoster("Hoster", 1) { emptySet() }))

        assertThat(gateway.getCachedStateOfTorrents(hits).single()).isSameAs(hits.single())
    }

    @Test
    fun shouldTakeTheFilesFromTheFirstHosterWhichListsThem() {
        val hits = listOf(hit(1), hit(2))
        val gateway = HosterGateway(listOf(
            hoster("First", 1) { setOf(it[0].torrentId) },
            hosterWithFiles("Second", 2) { mapOf(it[0].torrentId to listOf("a.exe")) },
        ))

        val result = gateway.getCachedStateOfTorrents(hits)

        assertThat(result.map { it.fileNames }).containsExactly(listOf("a.exe"), null)
        assertThat(result[0].hasNoVideo).isTrue()
        assertThat(result[0].cached).containsExactly("First", "Second")
    }
}
