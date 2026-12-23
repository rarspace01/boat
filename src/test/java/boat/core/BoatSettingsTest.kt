package boat.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.io.File

internal class BoatSettingsTest {

    private fun with(name: String, value: String?) = BoatSettings { if (it == name) value else null }

    @Test
    fun shouldCountABlankValueAsNotSet() {
        val settings = BoatSettings.of(BoatSettings.PREMIUMIZE_APIKEY to " ", BoatSettings.TMDB_APIKEY to " key ")

        assertThat(settings.premiumizeApiKey).isNull()
        assertThat(settings.isSet(BoatSettings.PREMIUMIZE_APIKEY)).isFalse
        assertThat(settings.tmdbApiKey).isEqualTo("key")
    }

    @Test
    fun shouldReadAValueEveryTimeItIsAskedFor() {
        var key: String? = null
        val settings = BoatSettings { if (it == BoatSettings.TVDB_APIKEY) key else null }

        assertThat(settings.tvdbApiKey).isNull()
        key = "new"
        assertThat(settings.tvdbApiKey).isEqualTo("new")
    }

    @Test
    fun shouldFailForAMissingRequiredSetting() {
        assertThatThrownBy { BoatSettings.of().mongoUri }.hasMessageContaining("'MONGO_URI' is not set")
        assertThatThrownBy { BoatSettings.of().requiredRcloneDir }.hasMessageContaining("'RCLONEDIR' is not set")
        assertThat(BoatSettings.of().rcloneDir).isNull()
    }

    @Test
    fun shouldGiveTheLibraryWithoutASlashAtTheEnd() {
        assertThat(with(BoatSettings.RCLONE_DIR, "remote:Library/").libraryPath).isEqualTo("remote:Library")
        assertThat(with(BoatSettings.RCLONE_DIR, "remote:Library/").requiredRcloneDir).isEqualTo("remote:Library/")
    }

    @Test
    fun shouldUseBothModesUnlessAValidOneIsSet() {
        assertThat(BoatSettings.of().mode).isEqualTo(Mode.BOTH)
        assertThat(with(BoatSettings.MODE, "SEARCH").mode).isEqualTo(Mode.SEARCH)
        assertThat(with(BoatSettings.MODE, "DOWNLOAD").mode).isEqualTo(Mode.DOWNLOAD)
        assertThat(with(BoatSettings.MODE, "SOMETIMES").mode).isEqualTo(Mode.BOTH)
    }

    @Test
    fun shouldOnlyTurnOnFlagsWithTrue() {
        assertThat(BoatSettings.of().allowPrivateUrls).isFalse
        assertThat(with(BoatSettings.ALLOW_PRIVATE_URLS, "yes").allowPrivateUrls).isFalse
        assertThat(with(BoatSettings.ALLOW_PRIVATE_URLS, "true").allowPrivateUrls).isTrue
        assertThat(with(BoatSettings.RCLONE_NO_CHECK_CERTIFICATE, "true").rcloneNoCheckCertificate).isTrue
    }

    @Test
    fun shouldTagTheAudioUnlessItIsTurnedOff() {
        assertThat(BoatSettings.of().transcriptionTagAudio).isTrue
        assertThat(with(BoatSettings.TRANSCRIPTION_TAG_AUDIO, "false").transcriptionTagAudio).isFalse
        assertThat(BoatSettings.of().subtitleEmbed).isTrue
        assertThat(with(BoatSettings.SUBTITLE_EMBED, "false").subtitleEmbed).isFalse
    }

    @Test
    fun shouldCacheMediaLookupsForTheSetDays() {
        assertThat(BoatSettings.of().mediaCacheTtlDays).isEqualTo(90)
        assertThat(BoatSettings.of().mediaCacheNotFoundTtlDays).isEqualTo(7)
        assertThat(with(BoatSettings.MEDIA_CACHE_TTL_DAYS, "0").mediaCacheTtlDays).isEqualTo(0)
        assertThat(with(BoatSettings.MEDIA_CACHE_TTL_DAYS, "-1").mediaCacheTtlDays).isEqualTo(90)
        assertThat(with(BoatSettings.MEDIA_CACHE_NOT_FOUND_TTL_DAYS, " 3 ").mediaCacheNotFoundTtlDays).isEqualTo(3)
    }

    @Test
    fun shouldAskTheEnginesFor500ResultsByDefault() {
        assertThat(BoatSettings.of().searchMaxResultsPerEngine).isEqualTo(500)
        assertThat(with(BoatSettings.SEARCH_MAX_RESULTS_PER_ENGINE, "50").searchMaxResultsPerEngine).isEqualTo(50)
        assertThat(with(BoatSettings.SEARCH_MAX_RESULTS_PER_ENGINE, "0").searchMaxResultsPerEngine).isEqualTo(500)
        assertThat(with(BoatSettings.SEARCH_MAX_RESULTS_PER_ENGINE, "all").searchMaxResultsPerEngine).isEqualTo(500)
    }

    @Test
    fun shouldWriteTheUsersIntoTheHomeByDefault() {
        assertThat(BoatSettings.of().htpasswdFile).isEqualTo(File(System.getProperty("user.home") + "/tmp/htpasswd"))
        assertThat(with(BoatSettings.HTPASSWD_FILE, "/srv/htpasswd").htpasswdFile).isEqualTo(File("/srv/htpasswd"))
    }

    @Test
    fun `the number of probe threads comes from the setting and is 8 by default`() {
        fun threads(value: String?) = with(BoatSettings.DUPLICATE_PROBE_THREADS, value).duplicateProbeThreads
        assertThat(threads(null)).isEqualTo(8)
        assertThat(threads(" 12 ")).isEqualTo(12)
        assertThat(threads("1")).isEqualTo(1)
        assertThat(threads("0")).isEqualTo(8)
        assertThat(threads("100")).isEqualTo(8)
        assertThat(threads("many")).isEqualTo(8)
    }

    @Test
    fun `the codec weight comes from the setting and is 100 by default`() {
        fun weight(value: String?) = with(BoatSettings.DUPLICATE_CODEC_WEIGHT_PERCENT, value).duplicateCodecWeightPercent
        assertThat(weight(null)).isEqualTo(100)
        assertThat(weight(" 50 ")).isEqualTo(50)
        assertThat(weight("0")).isEqualTo(0)
        assertThat(weight("-5")).isEqualTo(100)
        assertThat(weight("150")).isEqualTo(100)
        assertThat(weight("codec")).isEqualTo(100)
    }

    @Test
    fun `the codec margin comes from the setting and is 20 by default`() {
        fun margin(value: String?) = with(BoatSettings.DUPLICATE_BETTER_CODEC_MARGIN_PERCENT, value).duplicateBetterCodecMarginPercent
        assertThat(margin(null)).isEqualTo(20)
        assertThat(margin(" 35 ")).isEqualTo(35)
        assertThat(margin("0")).isEqualTo(0)
        assertThat(margin("-5")).isEqualTo(20)
        assertThat(margin("many")).isEqualTo(20)
    }

    @Test
    fun `boat extracts the sound of three videos at once unless set to 1 to 16`() {
        fun limit(value: String?) = with(BoatSettings.TRANSCRIPTION_MAX_EXTRACTIONS, value).transcriptionMaxExtractions
        assertThat(limit(null)).isEqualTo(3)
        assertThat(limit("6")).isEqualTo(6)
        assertThat(limit("0")).isEqualTo(3)
        assertThat(limit("17")).isEqualTo(3)
    }
}
