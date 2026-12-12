package boat.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class FormattingTest {
    @Test
    fun shouldParseByteSizesInDecimalAndBinaryUnits() {
        assertThat(Formatting.parseByteSize("3.5", "MB")).isEqualTo(3_500_000L)
        assertThat(Formatting.parseByteSize("1.5", "MiB")).isEqualTo(1_572_864L)
        assertThat(Formatting.parseByteSize("2", "gib")).isEqualTo(2L * 1024 * 1024 * 1024)
        assertThat(Formatting.parseByteSize("12", "B")).isEqualTo(12L)
    }

    @Test
    fun shouldNotParseUnknownNumbersOrUnits() {
        assertThat(Formatting.parseByteSize("x", "MB")).isNull()
        assertThat(Formatting.parseByteSize("1", "parsecs")).isNull()
    }
}
