package boat.library

import boat.config.BoatSettings
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class CloudServiceTargetFolderTest {

    private val cloudFileService: CloudFileService = mockk(relaxed = true)
    private var now = 0L
    private var rcloneDir: String? = "remote:Library"
    private val cloudService = CloudService(cloudFileService, { now }, BoatSettings { if (it == BoatSettings.RCLONE_DIR) rcloneDir else null })

    @Test
    fun shouldKeepAReadyFolderForADayAndCheckAFailureAgainAfterAMinute() {
        every { cloudFileService.isDirectoryReachable("remote:Library") } returns false

        assertThat(cloudService.isTargetFolderReady).isFalse
        now += TimeUnit.SECONDS.toNanos(59)
        assertThat(cloudService.isTargetFolderReady).isFalse
        verify(exactly = 1) { cloudFileService.isDirectoryReachable(any()) }

        every { cloudFileService.isDirectoryReachable("remote:Library") } returns true
        now += TimeUnit.SECONDS.toNanos(1)
        assertThat(cloudService.isTargetFolderReady).isTrue
        now += TimeUnit.HOURS.toNanos(23)
        assertThat(cloudService.isTargetFolderReady).isTrue
        verify(exactly = 2) { cloudFileService.isDirectoryReachable(any()) }

        every { cloudFileService.isDirectoryReachable("remote:Library") } returns false
        now += TimeUnit.HOURS.toNanos(1)
        assertThat(cloudService.isTargetFolderReady).isFalse
        verify(exactly = 3) { cloudFileService.isDirectoryReachable(any()) }
    }

    @Test
    fun shouldNotBeReadyWithoutATargetFolder() {
        rcloneDir = null

        assertThat(cloudService.isTargetFolderReady).isFalse
        verify(exactly = 0) { cloudFileService.isDirectoryReachable(any()) }
    }

    @Test
    fun shouldCheckOnTheStart() {
        every { cloudFileService.isDirectoryReachable("remote:Library") } returns true

        cloudService.verifyTargetFolderOnStart()
        assertThat(cloudService.isTargetFolderReady).isTrue

        verify(exactly = 1) { cloudFileService.isDirectoryReachable(any()) }
    }

    @Test
    fun shouldNotWaitForACheckWhichIsStillRunning() {
        val listing = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { cloudFileService.isDirectoryReachable(any()) } answers {
            listing.countDown()
            release.await()
            true
        }

        val first = Thread { cloudService.isTargetFolderReady }.apply { start() }
        listing.await()
        assertThat(cloudService.isTargetFolderReady).isFalse
        release.countDown()
        first.join()

        assertThat(cloudService.isTargetFolderReady).isTrue
        verify(exactly = 1) { cloudFileService.isDirectoryReachable(any()) }
    }

    @Test
    fun shouldKeepTheFreeSpaceForTenMinutes() {
        every { cloudFileService.getFreeSpaceInBytes("remote:Library") } returns 600L

        assertThat(cloudService.freeSpaceInBytes).isEqualTo(600L)
        every { cloudFileService.getFreeSpaceInBytes("remote:Library") } returns 500L
        now += TimeUnit.MINUTES.toNanos(9)
        assertThat(cloudService.freeSpaceInBytes).isEqualTo(600L)
        now += TimeUnit.MINUTES.toNanos(1)
        assertThat(cloudService.freeSpaceInBytes).isEqualTo(500L)
        verify(exactly = 2) { cloudFileService.getFreeSpaceInBytes(any()) }
    }

    @Test
    fun shouldNotKnowTheFreeSpaceWithoutATargetFolder() {
        rcloneDir = null

        assertThat(cloudService.freeSpaceInBytes).isNull()
        verify(exactly = 0) { cloudFileService.getFreeSpaceInBytes(any()) }
    }
}
