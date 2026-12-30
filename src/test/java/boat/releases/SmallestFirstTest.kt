package boat.releases

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SmallestFirstTest {
    private fun rank(vararg versions: Pair<String, Double>) = SmallestFirst.rankByCodec(versions.toList(), { it.second }, { it.first })

    @Test
    fun `should prefer the better codec only for about the same size`() {
        assertThat(rank("av1" to 20.0, "hevc" to 2.0)).containsExactly("hevc" to 2.0, "av1" to 20.0)
        assertThat(rank("h264" to 2.0, "hevc" to 2.1, "av1" to 2.2)).containsExactly("av1" to 2.2, "hevc" to 2.1, "h264" to 2.0)
        assertThat(rank("hevc" to 2.0, "av1" to 2.21)).containsExactly("hevc" to 2.0, "av1" to 2.21)
        assertThat(rank("av1" to 2.1, "av1" to 2.0)).containsExactly("av1" to 2.0, "av1" to 2.1)
        assertThat(rank()).isEmpty()
    }

    @Test
    fun `should group what is equal and keep its order`() {
        assertThat(SmallestFirst.grouped(listOf("bb", "a", "cc", "d"), compareBy { it.length })).containsExactly(listOf("a", "d"), listOf("bb", "cc"))
    }
}
