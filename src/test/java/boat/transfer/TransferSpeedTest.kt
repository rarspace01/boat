package boat.transfer

import boat.web.html.html
import boat.web.transferEntry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

internal class TransferSpeedTest {

    @Test
    fun shouldShowTheSpeedAfterTheDuration() {
        val transfer = Transfer(hosterName = "Daca", eta = Duration.ofSeconds(125), speedBytesPerSecond = 50L * 1024 * 1024)

        assertThat(html { transferEntry(transfer) }).contains("D: 0hrs 2min 5sec, 50.00 MiB/s")
    }

    @Test
    fun shouldShowNoSpeedIfUnknown() {
        assertThat(html { transferEntry(Transfer(hosterName = "Daca", eta = Duration.ofSeconds(125))) }).doesNotContain("/s<")
    }

    @Test
    fun shouldShowTheSizeAfterTheProgress() {
        val transfer = Transfer(hosterName = "Daca", progressInPercentage = 0.5, sizeInBytes = 3L * 1024 * 1024 * 1024 / 2)

        assertThat(html { transferEntry(transfer) }).contains("50.00%, 1.50 GiB")
    }

    @Test
    fun shouldShowNoSizeIfUnknown() {
        assertThat(html { transferEntry(Transfer(hosterName = "Daca")) }).doesNotContain("B<").doesNotContain("0.00%, ")
    }
}
