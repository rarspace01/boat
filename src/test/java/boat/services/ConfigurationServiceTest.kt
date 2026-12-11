package boat.services

import boat.model.Mode
import boat.utilities.PropertiesHelper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class ConfigurationServiceTest {

    @TempDir
    lateinit var dir: File

    /** A [ConfigurationService] which reads a settings file with [settings]. */
    private fun serviceWith(settings: String): ConfigurationService {
        val file = File(dir, "boat-${settings.hashCode()}.cfg").apply { writeText(settings) }
        val before = System.getProperty(PropertiesHelper.CONFIG_FILE_PROPERTY)
        System.setProperty(PropertiesHelper.CONFIG_FILE_PROPERTY, file.absolutePath)
        try {
            return ConfigurationService()
        } finally {
            if (before == null) System.clearProperty(PropertiesHelper.CONFIG_FILE_PROPERTY)
            else System.setProperty(PropertiesHelper.CONFIG_FILE_PROPERTY, before)
        }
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
