package boat.utilities

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class ExpiringTest {

    private var now = 0L
    private var loads = 0

    private fun advance(duration: Duration) {
        now += duration.toNanos()
    }

    @Test
    fun shouldKeepTheValueForItsTtl() {
        val value = Expiring<Int>(Duration.ofSeconds(10)) { now }

        assertThat(value.get { ++loads }).isEqualTo(1)
        advance(Duration.ofSeconds(9))
        assertThat(value.get { ++loads }).isEqualTo(1)
        advance(Duration.ofSeconds(1))
        assertThat(value.get { ++loads }).isEqualTo(2)
    }

    @Test
    fun shouldKeepNullLikeAnyOtherValue() {
        val value = Expiring<Long?>(Duration.ofMinutes(1)) { now }

        assertThat(value.get { loads++; null }).isNull()
        assertThat(value.get { loads++; 5L }).isNull()
        assertThat(loads).isEqualTo(1)
    }

    @Test
    fun shouldTakeTheTtlFromTheValue() {
        val ready = Expiring<Boolean>({ now }) { if (it) Duration.ofDays(1) else Duration.ofMinutes(1) }

        assertThat(ready.get { false }).isFalse()
        advance(Duration.ofMinutes(1))
        assertThat(ready.get { true }).isTrue()
        advance(Duration.ofHours(23))
        assertThat(ready.get { false }).isTrue()
    }

    @Test
    fun shouldLoadAgainAfterForget() {
        val value = Expiring<Int>(Duration.ofHours(1)) { now }
        value.get { ++loads }

        value.forget()

        assertThat(value.get { ++loads }).isEqualTo(2)
    }

    @Test
    fun shouldGiveTheLastValueWhileAnotherCallerLoads() {
        val value = Expiring<String>(Duration.ofSeconds(1)) { now }
        assertThat(value.getOrLast("none") { "first" }).isEqualTo("first")
        advance(Duration.ofSeconds(1))
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = thread {
            value.getOrLast("none") {
                loading.countDown()
                release.await(5, TimeUnit.SECONDS)
                "second"
            }
        }
        assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue()

        assertThat(value.getOrLast("none") { "not asked" }).isEqualTo("first")

        release.countDown()
        slow.join()
        assertThat(value.getOrLast("none") { "not asked" }).isEqualTo("second")
    }

    @Test
    fun shouldGiveTheDefaultWhileTheFirstLoadRuns() {
        val value = Expiring<Boolean>(Duration.ofSeconds(1)) { now }
        val loading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = thread { value.getOrLast(false) { loading.countDown(); release.await(5, TimeUnit.SECONDS); true } }
        assertThat(loading.await(5, TimeUnit.SECONDS)).isTrue()

        assertThat(value.getOrLast(false) { true }).isFalse()

        release.countDown()
        slow.join()
    }
}
