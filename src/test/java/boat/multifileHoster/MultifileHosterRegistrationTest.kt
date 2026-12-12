package boat.multifileHoster

import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MultifileHosterRegistrationTest {

    private fun registersAlldebrid(apiKey: String?) =
        HosterConfiguration.AlldebridKeyIsSet { if (it == "ALLDEBRID_APIKEY") apiKey else null }.matches(mockk(), mockk())

    @Test
    fun shouldUseAlldebridOnlyWithAnApiKey() {
        assertThat(registersAlldebrid(null)).isFalse
        assertThat(registersAlldebrid(" ")).isFalse
        assertThat(registersAlldebrid("key")).isTrue
    }
}
