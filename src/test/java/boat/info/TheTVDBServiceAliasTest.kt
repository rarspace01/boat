package boat.info

import boat.utilities.HttpHelper
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class TheTVDBServiceAliasTest {

    private val service = TheTVDBService(mockk<HttpHelper>())

    private fun page(aliases: String) =
        """{"data":[{"id":"series-79106","name":"地獄少女","year":"2005","type":"series",""" +
                """"translations":{"eng":"Hell Girl","jpn":"地獄少女"},"aliases":$aliases}]}"""

    @Test
    fun `should keep the aliases a series was found under`() {
        val item = service.parseResponsePage(page("""["Jigoku Shoujo","Hell Girl: Two Mirrors"]"""))?.single()

        assertThat(item).isNotNull
        assertThat(item!!.title).isEqualTo("Hell Girl")
        assertThat(item.aliases).containsExactly("Jigoku Shoujo", "Hell Girl: Two Mirrors")
    }

    @Test
    fun `should read an alias object like the series page returns it`() {
        val item = service.parseResponsePage(page("""[{"name":"Jigoku Shoujo"},{"name":" "}]"""))?.single()

        assertThat(item!!.aliases).containsExactly("Jigoku Shoujo")
    }

    @Test
    fun `should not invent aliases`() {
        assertThat(service.parseResponsePage(page("[]"))?.single()?.aliases).isNull()
        assertThat(service.parseResponsePage(page("null"))?.single()?.aliases).isNull()
        assertThat(service.parseResponsePage(page("""["Jigoku Shoujo"]"""))?.single()?.aliases).isNotNull
    }
}
