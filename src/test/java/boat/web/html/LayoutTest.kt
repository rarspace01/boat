package boat.web.html

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/** The layout of all pages: the header with the sections, the admin section for admins only. */
internal class LayoutTest {

    private fun header(page: String) = page.substringAfter("<header>").substringBefore("</header>")

    @Test
    fun shouldShowTheAdminSectionToAdminsOnly() {
        assertThat(header(layoutPage("Search", Section.SEARCH, isAdmin = true) {})).isEqualTo(
            "<nav aria-label=\"boat\"><a href=\"./search\" aria-current=\"page\">Search</a><a href=\"./searchList\">List</a>" +
                "<a href=\"./progress\">Progress</a><a href=\"./status\">Status</a><a href=\"./admin\">Admin</a></nav>"
        )
        assertThat(header(layoutPage("Search", Section.SEARCH) {})).doesNotContain("admin")
    }

    @Test
    fun shouldLinkTheSectionsFromAPageBelowTheAdminPage() {
        val page = layoutPage("Status", Section.ADMIN, isAdmin = true, base = "../") {}

        assertThat(header(page)).contains("<a href=\"../search\">Search</a>", "<a href=\"../admin\" aria-current=\"page\">Admin</a>")
        assertThat(page).contains("<title>Status · boat</title>")
    }

    @Test
    fun shouldWriteTheSamePageWhileItIsBuilt() {
        val written = buildString { layoutPage("Progress", Section.PROGRESS, "done", isAdmin = true) {} }

        assertThat(written.trim()).isEqualTo(layoutPage("Progress", Section.PROGRESS, "done", isAdmin = true) {}.trim())
        assertThat(written).contains("<div class=\"banner\" role=\"status\">done</div>")
    }
}
