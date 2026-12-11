package boat.info

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.cache.Cache

internal class CloudServiceRefreshListingsTest {

    private val cloudFileService: CloudFileService = mockk()
    private val filesCache: Cache = mockk(relaxed = true)
    private val cloudService = CloudService(cloudFileService)

    @Test
    fun shouldReplaceTheListingsWithoutRemovingThemFirst() {
        every { cloudFileService.getFilesInPathUncached("remote:Movies/A/") } returns listOf("remote:Movies/A/a.mkv")
        every { cloudFileService.getFilesInPathUncached("remote:Movies/B/") } returns listOf("remote:Movies/B/b.mkv")

        val listed = cloudService.refreshListings(listOf("remote:Movies/A/", "remote:Movies/B/", "remote:Movies/A/"), filesCache)

        assertThat(listed).isEqualTo(2)
        verify { filesCache.put("remote:Movies/A/", listOf("remote:Movies/A/a.mkv")) }
        verify { filesCache.put("remote:Movies/B/", listOf("remote:Movies/B/b.mkv")) }
        verify(exactly = 0) { filesCache.evict(any()) }
        verify(exactly = 0) { filesCache.evictIfPresent(any()) }
        verify(exactly = 1) { cloudFileService.getFilesInPathUncached("remote:Movies/A/") }
    }

    @Test
    fun shouldKeepTheLastListingOfAFolderWhichCantBeListed() {
        every { cloudFileService.getFilesInPathUncached("remote:Movies/A/") } returns null

        val listed = cloudService.refreshListings(listOf("remote:Movies/A/"), filesCache)

        assertThat(listed).isZero
        verify(exactly = 0) { filesCache.put(any(), any()) }
    }

    @Test
    fun shouldListSeveralFoldersAtATime() {
        val running = java.util.concurrent.atomic.AtomicInteger()
        val mostAtOnce = java.util.concurrent.atomic.AtomicInteger()
        every { cloudFileService.getFilesInPathUncached(any()) } answers {
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            Thread.sleep(200)
            running.decrementAndGet()
            emptyList()
        }

        cloudService.refreshListings((1..8).map { "remote:Movies/$it/" }, filesCache)

        assertThat(mostAtOnce.get()).isEqualTo(CloudService.LISTING_PARALLELISM)
    }
}
