package boat.transfer

import boat.web.TransferHtml
import boat.web.TransferHtml.transferEntry
import boat.web.html.html
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

internal class TransferSpeedTest {

    private val downloading = TransferStatus.DOWNLOADING_TO_MULTIHOSTER

    @Test
    fun shouldShowTheSpeedAfterTheTimeLeft() {
        val transfer = Transfer(hosterName = "Daca", transferStatus = downloading, eta = Duration.ofSeconds(125), speedBytesPerSecond = 50L * 1024 * 1024)

        assertThat(html { transferEntry(transfer) }).contains("about 2 min · 50.00 MiB/s")
    }

    @Test
    fun shouldShowNoSpeedIfUnknown() {
        assertThat(html { transferEntry(Transfer(hosterName = "Daca", transferStatus = downloading, eta = Duration.ofSeconds(125))) }).doesNotContain("/s<")
    }

    @Test
    fun shouldShowTheSizeAfterTheProgress() {
        val transfer = Transfer(hosterName = "Daca", transferStatus = downloading, progressInPercentage = 0.5, sizeInBytes = 3L * 1024 * 1024 * 1024 / 2)

        assertThat(html { transferEntry(transfer) }).contains("50% · 1.50 GiB")
    }

    @Test
    fun shouldShowNoSizeIfUnknown() {
        assertThat(html { transferEntry(Transfer(hosterName = "Daca")) }).doesNotContain("B<").doesNotContain("0%")
    }

    @Test
    fun shouldShowTheProgressAndTheTimeLeftOnlyWhileItDownloads() {
        val ready = Transfer(hosterName = "Daca", transferStatus = TransferStatus.READY_TO_BE_DOWNLOADED, progressInPercentage = 1.0, eta = Duration.ofMinutes(3))

        assertThat(TransferHtml.detailsText(ready)).isEmpty()
        assertThat(html { transferEntry(ready) }).doesNotContain("<progress")
    }

    @Test
    fun shouldTellTheTimeLeftInWords() {
        assertThat(TransferHtml.timeLeftText(Duration.ZERO)).isNull()
        assertThat(TransferHtml.timeLeftText(Duration.ofSeconds(20))).isEqualTo("less than a minute")
        assertThat(TransferHtml.timeLeftText(Duration.ofMinutes(125))).isEqualTo("about 2 h 05 min")
        assertThat(TransferHtml.timeLeftText(Duration.ofDays(3))).isEqualTo("about 3 days")
    }
}
