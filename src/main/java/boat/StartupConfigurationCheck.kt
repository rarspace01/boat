package boat

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.core.PropertiesHelper
import jakarta.annotation.PostConstruct
import org.springframework.stereotype.Component

/**
 * Stops the start with a clear message if a setting is missing that would otherwise end in paths like `null/Movies`
 * later on, and warns about missing api keys (the features using them just don't work).
 */
@Component
class StartupConfigurationCheck(private val settings: BoatSettings) {

    @PostConstruct
    fun check() {
        val result = validate(settings)
        result.warnings.forEach { logger.warn(it) }
        check(result.errors.isEmpty()) { result.errors.joinToString("; ") }
    }

    class Result(val errors: List<String>, val warnings: List<String>)

    internal fun validate(settings: BoatSettings): Result {
        fun isMissing(name: String) = !settings.isSet(name)
        val errors = REQUIRED.filter { isMissing(it) }
            .map { "'$it' is not set, set it in ${PropertiesHelper.PROPERTIY_FILE} or as environment variable" }
        val warnings = mutableListOf<String>()
        API_KEYS.filter { isMissing(it) }.forEach { warnings += "'$it' is not set, the features using it won't work" }
        if (HOSTER_API_KEYS.all { isMissing(it) }) {
            warnings += "none of ${HOSTER_API_KEYS.joinToString()} is set, there is no multifilehoster to download with"
        }
        return Result(errors, warnings)
    }

    companion object {
        private val logger by LoggerDelegate()
        private val REQUIRED = listOf(BoatSettings.MONGO_URI, BoatSettings.RCLONE_DIR)
        private val HOSTER_API_KEYS = listOf(BoatSettings.PREMIUMIZE_APIKEY, BoatSettings.ALLDEBRID_APIKEY, BoatSettings.TORBOX_APIKEY)
        private val API_KEYS = listOf(BoatSettings.TMDB_APIKEY, BoatSettings.TVDB_APIKEY)
    }
}
