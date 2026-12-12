package boat.services

import boat.config.BoatSettings
import boat.model.Mode
import org.springframework.stereotype.Service

/** The mode of the installation, read once at the start: a changed `MODE` needs a restart. */
@Service
class ConfigurationService(settings: BoatSettings) {

    private val serviceMode: Mode = settings.mode

    fun isSearchMode(): Boolean = serviceMode == Mode.BOTH || serviceMode == Mode.SEARCH

    fun isDownloadMode(): Boolean = serviceMode == Mode.BOTH || serviceMode == Mode.DOWNLOAD

    fun getServiceMode(): Mode = serviceMode
}
