package boat.web.admin

import boat.hoster.HosterGateway
import boat.hoster.HosterLimitProbe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

internal class HosterLimitControllerTest {

    private val probe: HosterLimitProbe = mockk(relaxed = true)
    private val hosters: HosterGateway = mockk(relaxed = true)
    private val controller = HosterLimitController(probe, hosters)

    @Test
    fun `should show the limit the hoster refused at`() {
        every { probe.state } returns HosterLimitProbe.State.Done(
            HosterLimitProbe.Result("Premiumize", 12, 3, 22, 40, "account_limit_reached", emptyList(), Instant.now())
        )

        assertThat(controller.hosterLimitPage()).contains("Premiumize takes 25 active transfers", "account_limit_reached", "All dummies were deleted")
    }

    @Test
    fun `should name the dummies left at the hoster`() {
        every { probe.state } returns HosterLimitProbe.State.Done(
            HosterLimitProbe.Result("Premiumize", 0, 0, 40, 40, null, listOf("abc"), Instant.now())
        )

        assertThat(controller.hosterLimitPage()).contains("takes at least 40 active transfers", "remove them at the hoster: abc")
    }

    @Test
    fun `should start the probe`() {
        controller.probeHosterLimit("Premiumize", 30, null)

        verify { probe.start("Premiumize", 30) }
    }
}
