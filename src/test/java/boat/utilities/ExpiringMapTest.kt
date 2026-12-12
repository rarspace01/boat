package boat.utilities

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

internal class ExpiringMapTest {

    private var now = 0L
    private var loads = 0

    private fun load(value: String?): () -> String? = { loads++; value }

    @Test
    fun shouldKeepAValueForItsTtl() {
        val map = ExpiringMap<String, String>(Duration.ofDays(1)) { now }

        assertThat(map.get("a", load("1"))).isEqualTo("1")
        now += Duration.ofHours(23).toMillis()
        assertThat(map.get("a", load("2"))).isEqualTo("1")
        now += Duration.ofHours(1).toMillis()
        assertThat(map.get("a", load("2"))).isEqualTo("2")

        assertThat(loads).isEqualTo(2)
    }

    @Test
    fun shouldTryAFailedLoadAgain() {
        val map = ExpiringMap<String, String>(Duration.ofDays(1)) { now }

        assertThat(map.get("a", load(null))).isNull()
        assertThat(map.get("a", load("1"))).isEqualTo("1")

        assertThat(loads).isEqualTo(2)
    }

    @Test
    fun shouldDropExpiredEntriesWhenItGrows() {
        val map = ExpiringMap<Int, String>(Duration.ofMinutes(1), maxEntries = 2) { now }
        map.get(1, load("1"))
        map.get(2, load("2"))
        now += Duration.ofMinutes(2).toMillis()

        map.get(3, load("3"))

        assertThat(map.size).isEqualTo(1)
    }
}
