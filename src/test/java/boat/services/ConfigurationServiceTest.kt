package boat.services

import boat.model.Mode
import boat.config.BoatSettings
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class ConfigurationServiceTest {

    /** A [ConfigurationService] with the settings of a boat.cfg like [settings]. */
    private fun serviceWith(settings: String): ConfigurationService {
        val values = settings.lines().filter { "=" in it }.associate { it.substringBefore("=").trim() to it.substringAfter("=").trim() }
        return ConfigurationService(BoatSettings(values::get))
    }

    @Test
    fun shouldSearchAndDownloadByDefault() {
        val service = serviceWith("OTHER = x\n")

        assertThat(service.getServiceMode()).isEqualTo(Mode.BOTH)
        assertThat(service.isSearchMode()).isTrue
        assertThat(service.isDownloadMode()).isTrue
    }

    @Test
    fun shouldOnlySearchInSearchMode() {
        val service = serviceWith("MODE = SEARCH\n")

        assertThat(service.getServiceMode()).isEqualTo(Mode.SEARCH)
        assertThat(service.isSearchMode()).isTrue
        assertThat(service.isDownloadMode()).isFalse
    }

    @Test
    fun shouldOnlyDownloadInDownloadMode() {
        val service = serviceWith("MODE = DOWNLOAD\n")

        assertThat(service.getServiceMode()).isEqualTo(Mode.DOWNLOAD)
        assertThat(service.isSearchMode()).isFalse
        assertThat(service.isDownloadMode()).isTrue
    }

    @Test
    fun shouldFallBackToBothForAnUnknownMode() {
        val service = serviceWith("MODE = SOMETIMES\n")

        assertThat(service.getServiceMode()).isEqualTo(Mode.BOTH)
    }
}
