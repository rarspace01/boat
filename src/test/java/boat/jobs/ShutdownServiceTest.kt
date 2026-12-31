package boat.jobs

import boat.transfer.Transfer
import boat.transfer.TransferStatus
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import boat.transfer.TransferService

internal class ShutdownServiceTest {

    private val transferService: TransferService = mockk()
    private val exited = CountDownLatch(1)
    private val exitCode = AtomicInteger(-1)

    private fun service(maxWait: Duration = Duration.ofSeconds(5)) =
        ShutdownService(transferService, { exitCode.set(it); exited.countDown() }, Duration.ofMillis(20), maxWait)

    private fun uploading() = Transfer(transferStatus = TransferStatus.UPLOADING_TO_DRIVE)

    @Test
    fun shouldShutDownRightAwayWithoutAnUpload() {
        every { transferService.getAll() } returns listOf(Transfer(transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED))
        val service = service()

        assertThat(service.shutdownWhenNoUploadIsRunning("test")).isEqualTo("shutting down/restarting")

        assertThat(service.isShuttingDown).isTrue
        assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue
        assertThat(exitCode.get()).isEqualTo(0)
    }

    @Test
    fun shouldWaitForTheRunningUpload() {
        var uploads = listOf(uploading())
        every { transferService.getAll() } answers { uploads }
        val service = service()

        assertThat(service.shutdownWhenNoUploadIsRunning("test")).contains("after the running upload")
        assertThat(exited.await(300, TimeUnit.MILLISECONDS)).isFalse
        // a second request changes nothing
        assertThat(service.shutdownWhenNoUploadIsRunning("test")).contains("already waiting")

        uploads = emptyList()
        assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue
    }

    @Test
    fun shouldShutDownAnywayAfterTheLongestWait() {
        every { transferService.getAll() } returns listOf(uploading())

        service(maxWait = Duration.ofMillis(200)).shutdownWhenNoUploadIsRunning("test")

        assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue
    }

    @Test
    fun shouldShutDownNowDespiteTheRunningUpload() {
        every { transferService.getAll() } returns listOf(uploading())
        val service = service()

        // also while a shutdown waits for the upload
        service.shutdownWhenNoUploadIsRunning("test")
        assertThat(service.shutdownNow("test")).isEqualTo("restarting now")

        assertThat(service.isShuttingDown).isTrue
        assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue
    }

    @Test
    fun shouldWaitForTheVideoBeingWritten() {
        every { transferService.getAll() } returns emptyList()
        val guard = boat.core.ShutdownGuard()
        guard.beginJob()

        assertThat(ShutdownService(transferService, { exited.countDown() }, Duration.ofMillis(20), Duration.ofSeconds(5), guard)
            .shutdownWhenNoUploadIsRunning("test")).contains("after the running video")
        assertThat(guard.beginJob()).isFalse
        assertThat(exited.await(300, TimeUnit.MILLISECONDS)).isFalse

        guard.endJob()
        assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue
    }

    @Test
    fun shouldLoadTheNextReleaseBeforeTheEndAndEndAlsoIfThatFails() {
        every { transferService.getAll() } returns emptyList()
        var exitedBefore: Boolean? = null

        ShutdownService(transferService, { exited.countDown() }, Duration.ofMillis(20), Duration.ofSeconds(5), downloadUpdate = {
            exitedBefore = exited.count == 0L
            error("no internet")
        }).shutdownWhenNoUploadIsRunning("test")

        assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue
        assertThat(exitedBefore).isFalse
    }
}
