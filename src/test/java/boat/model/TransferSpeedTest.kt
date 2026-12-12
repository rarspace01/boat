package boat.model

import boat.web.toHtml
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

internal class TransferSpeedTest {

    @Test
    fun shouldShowTheSpeedAfterTheDuration() {
        val transfer = Transfer(name = "Daca", eta = Duration.ofSeconds(125), speedBytesPerSecond = 50L * 1024 * 1024)

        assertThat(transfer.toHtml()).contains("D: 0hrs 2min 5sec, 50.00 MiB/s")
    }

    @Test
    fun shouldShowNoSpeedIfUnknown() {
        assertThat(Transfer(name = "Daca", eta = Duration.ofSeconds(125)).toHtml()).doesNotContain("/s<")
    }
}
