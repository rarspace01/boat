package boat.web.html

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class PagesTest {

    @Test
    fun shouldKeepTextInsideItsComment() {
        listOf("-->", "a--b", "a--!>b", "<!-- z", "x->", "<script>").forEach { text ->
            val comment = html { sourceComment(" $text ") }

            assertThat(comment).startsWith("<!--").endsWith("-->")
            // nothing can end it before its end
            assertThat(comment.removePrefix("<!--").removeSuffix("-->")).doesNotContain(">", "<")
        }
    }

    @Test
    fun shouldStillCloseThePageWhenItsContentEndsEarly() {
        val page = page("") {
            +"before"
            return@page
        }

        assertThat(page).startsWith("<!DOCTYPE html>").contains("before").endsWith("</body></html>\n")
    }
}
