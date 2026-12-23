package boat.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.concurrent.thread

internal class ShutdownGuardTest {

    private val guard = ShutdownGuard()

    @Test
    fun `should let the running job finish with its steps but start no new one`() {
        assertThat(guard.beginJob()).isTrue()
        guard.close()

        assertThat(guard.beginJob()).isFalse()
        assertThat(guard.isBusy).isTrue()
        assertThat(guard.beginStep()).isTrue()
        guard.endStep()
        guard.endJob()
        assertThat(guard.isBusy).isFalse()
    }

    @Test
    fun `should wait for a running step at the end and start no new one`() {
        guard.beginStep()
        assertThat(guard.terminate(Duration.ofMillis(20))).isFalse()
        assertThat(guard.beginStep()).isFalse()

        val step = thread { Thread.sleep(50); guard.endStep() }
        assertThat(guard.terminate(Duration.ofSeconds(10))).isTrue()
        step.join()
        assertThat(guard.isBusy).isFalse()
    }
}
