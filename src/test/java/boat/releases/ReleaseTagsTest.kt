package boat.releases

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class ReleaseTagsTest {
    @Test
    fun shouldReadTheReleaseTagsOnceWithoutEmptyOnes() {
        assertThat(ReleaseTags.all).isNotEmpty.noneMatch { it.isBlank() || it != it.trim() || it != it.lowercase() }
        assertThat(ReleaseTags.all).isSameAs(ReleaseTags.all)
    }
}
