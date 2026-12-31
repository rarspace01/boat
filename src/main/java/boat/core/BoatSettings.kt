package boat.core

import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import java.io.File

/**
 * The settings of boat, typed, from `boat.cfg` or the environment (see [PropertiesHelper] and the README). Classes get
 * it injected, so their constructor says that they use settings, and tests give them their own ([of]).
 *
 * Every value is read when it is asked for, not once: a changed `boat.cfg` (e.g. a new api key) is used within a few
 * seconds without a restart. Invalid numbers fall back to the default, a blank value counts as not set.
 */
@Component
class BoatSettings internal constructor(private val lookup: (String) -> String?) {

    @Autowired
    constructor() : this(PropertiesHelper::getProperty)

    /** The value, null if it isn't set or blank. */
    private fun value(name: String): String? = lookup(name)?.trim()?.takeIf { it.isNotEmpty() }

    private fun required(name: String): String =
        value(name) ?: throw IllegalStateException("'$name' is not set, set it in ${PropertiesHelper.PROPERTIY_FILE} or as environment variable")

    private fun flag(name: String): Boolean = value(name) == "true"

    private fun int(name: String, range: IntRange, default: Int): Int = value(name)?.toIntOrNull()?.takeIf { it in range } ?: default

    /** Whether the setting is set (not blank), for the start check. */
    fun isSet(name: String): Boolean = value(name) != null

    val mongoUri: String get() = required(MONGO_URI)

    /** The rclone path of the library (`remote:Library`) or an absolute local folder, null if not set. */
    val rcloneDir: String? get() = value(RCLONE_DIR)

    /** [rcloneDir] where boat can't work without it, it fails if it isn't set. */
    val requiredRcloneDir: String get() = required(RCLONE_DIR)

    /** [requiredRcloneDir] without a slash at the end, the library the renaming moves files into. */
    val libraryPath: String get() = requiredRcloneDir.trimEnd('/')

    val premiumizeApiKey: String? get() = value(PREMIUMIZE_APIKEY)
    val alldebridApiKey: String? get() = value(ALLDEBRID_APIKEY)
    val torboxApiKey: String? get() = value(TORBOX_APIKEY)
    val tmdbApiKey: String? get() = value(TMDB_APIKEY)
    val tvdbApiKey: String? get() = value(TVDB_APIKEY)

    /** The api key of OpenSubtitles.com, for the search of subtitles by the hash of a video. */
    val openSubtitlesApiKey: String? get() = value(OPENSUBTITLES_APIKEY)

    /** The user of opensubtitles.com whose daily download limit the downloads of subtitles use. */
    val openSubtitlesUser: String? get() = value(OPENSUBTITLES_USER)
    val openSubtitlesPassword: String? get() = value(OPENSUBTITLES_PASSWORD)

    /**
     * The subtitle providers asked besides OpenSubtitles ("bsplayer,subtis,subvault,subdl"), all if not set, none for
     * "none".
     */
    val subtitleProviders: String? get() = value(SUBTITLE_PROVIDERS)

    /** The api key of SubDL (free with an account), its provider is only asked with it. */
    val subDlApiKey: String? get() = value(SUBDL_APIKEY)

    /** The languages subtitles are looked for in, as written ("en,de"), English if not set. */
    val subtitleLanguages: List<String>
        get() = value(SUBTITLE_LANGUAGES)?.split(',', ' ')?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() }
            ?: listOf(DEFAULT_SUBTITLE_LANGUAGE)

    /**
     * How well (percent, beyond chance) a subtitle found by id has to lie on the speech of its video after syncing to be
     * kept, see the subtitles page.
     */
    val subtitleSyncMinFitPercent: Int get() = int(SUBTITLE_SYNC_MIN_FIT_PERCENT, 0..100, DEFAULT_SUBTITLE_SYNC_MIN_FIT_PERCENT)

    /** How many videos boat extracts the sound of at once for the transcription clients, each reads its whole video. */
    val transcriptionMaxExtractions: Int get() = int(TRANSCRIPTION_MAX_EXTRACTIONS, 1..16, DEFAULT_TRANSCRIPTION_MAX_EXTRACTIONS)

    /** Whether the language a transcription client heard is written into the audio track of the video, only if `true`. */
    val transcriptionTagAudio: Boolean get() = value(TRANSCRIPTION_TAG_AUDIO) == "true"

    /** Whether the subtitles boat writes are put into their videos, only if `true`. */
    val subtitleEmbed: Boolean get() = value(SUBTITLE_EMBED) == "true"

    /** `SEARCH`, `DOWNLOAD` or `BOTH` (the default, also for an invalid value, which is logged). */
    val mode: Mode
        get() = value(MODE)?.let { text ->
            Mode.entries.firstOrNull { it.name == text } ?: Mode.BOTH.also { logger.warn("MODE [{}] is not valid, using BOTH", text) }
        } ?: Mode.BOTH

    /** The folder of the TMDB/TVDB cache file, null for the working directory. */
    val cacheDir: String? get() = value(CACHE_DIR)

    /** How long found TMDB/TVDB results are cached, 0 keeps them forever. */
    val mediaCacheTtlDays: Long get() = days(MEDIA_CACHE_TTL_DAYS, DEFAULT_MEDIA_CACHE_TTL_DAYS)

    /** Like [mediaCacheTtlDays] for searches without a result. */
    val mediaCacheNotFoundTtlDays: Long get() = days(MEDIA_CACHE_NOT_FOUND_TTL_DAYS, DEFAULT_MEDIA_CACHE_NOT_FOUND_TTL_DAYS)

    private fun days(name: String, default: Long): Long = value(name)?.toLongOrNull()?.takeIf { it >= 0 } ?: default

    /** How many results a search engine is asked for, paged where the engine has pages. */
    val searchMaxResultsPerEngine: Int get() = int(SEARCH_MAX_RESULTS_PER_ENGINE, 1..Int.MAX_VALUE, DEFAULT_SEARCH_MAX_RESULTS_PER_ENGINE)

    /** Where the users are written for a reverse proxy. */
    val htpasswdFile: File get() = File(value(HTPASSWD_FILE) ?: defaultHtpasswdPath())

    /** The script which loads the next release before a restart, set by `runBoat.sh` for the boat it starts. */
    val updateScript: String? get() = value(UPDATE_SCRIPT)

    /** Allow local addresses in urls from search sites and their redirects. */
    val allowPrivateUrls: Boolean get() = flag(ALLOW_PRIVATE_URLS)

    val rcloneNoCheckCertificate: Boolean get() = flag(RCLONE_NO_CHECK_CERTIFICATE)

    /** Duplicates: how many files ffprobe reads at once, 1 to 64. */
    val duplicateProbeThreads: Int get() = int(DUPLICATE_PROBE_THREADS, 1..64, DEFAULT_DUPLICATE_PROBE_THREADS)

    /** Duplicates: how much the efficiency of the codec counts against the bitrate, 100 fully, 0 not at all. */
    val duplicateCodecWeightPercent: Int get() = int(DUPLICATE_CODEC_WEIGHT_PERCENT, 0..100, DEFAULT_DUPLICATE_CODEC_WEIGHT_PERCENT)

    /** Duplicates: the head start (in %) of the better codec per generation, 0 for none. */
    val duplicateBetterCodecMarginPercent: Int
        get() = int(DUPLICATE_BETTER_CODEC_MARGIN_PERCENT, 0..300, DEFAULT_DUPLICATE_BETTER_CODEC_MARGIN_PERCENT)

    companion object {
        private val logger by LoggerDelegate()

        /** Only the given settings, e.g. for tests. */
        fun of(vararg settings: Pair<String, String>): BoatSettings = BoatSettings(mapOf(*settings)::get)

        const val MONGO_URI = "MONGO_URI"
        const val RCLONE_DIR = "RCLONEDIR"
        const val PREMIUMIZE_APIKEY = "PREMIUMIZE_APIKEY"
        const val ALLDEBRID_APIKEY = "ALLDEBRID_APIKEY"
        const val TORBOX_APIKEY = "TORBOX_APIKEY"
        const val TMDB_APIKEY = "TMDB_APIKEY"
        const val TVDB_APIKEY = "TVDB_APIKEY"
        const val OPENSUBTITLES_APIKEY = "OPENSUBTITLES_APIKEY"
        const val OPENSUBTITLES_USER = "OPENSUBTITLES_USER"
        const val OPENSUBTITLES_PASSWORD = "OPENSUBTITLES_PASSWORD"
        const val SUBTITLE_LANGUAGES = "SUBTITLE_LANGUAGES"
        const val SUBTITLE_PROVIDERS = "SUBTITLE_PROVIDERS"
        const val SUBDL_APIKEY = "SUBDL_APIKEY"
        const val SUBTITLE_SYNC_MIN_FIT_PERCENT = "SUBTITLE_SYNC_MIN_FIT_PERCENT"
        const val TRANSCRIPTION_MAX_EXTRACTIONS = "TRANSCRIPTION_MAX_EXTRACTIONS"
        const val TRANSCRIPTION_TAG_AUDIO = "TRANSCRIPTION_TAG_AUDIO"
        const val SUBTITLE_EMBED = "SUBTITLE_EMBED"
        const val MODE = "MODE"
        const val CACHE_DIR = "CACHE_DIR"
        const val MEDIA_CACHE_TTL_DAYS = "MEDIA_CACHE_TTL_DAYS"
        const val MEDIA_CACHE_NOT_FOUND_TTL_DAYS = "MEDIA_CACHE_NOT_FOUND_TTL_DAYS"
        const val SEARCH_MAX_RESULTS_PER_ENGINE = "SEARCH_MAX_RESULTS_PER_ENGINE"
        const val UPDATE_SCRIPT = "BOAT_UPDATE_SCRIPT"
        const val HTPASSWD_FILE = "HTPASSWD_FILE"
        const val ALLOW_PRIVATE_URLS = "ALLOW_PRIVATE_URLS"
        const val RCLONE_NO_CHECK_CERTIFICATE = "RCLONE_NO_CHECK_CERTIFICATE"
        const val DUPLICATE_PROBE_THREADS = "DUPLICATE_PROBE_THREADS"
        const val DUPLICATE_CODEC_WEIGHT_PERCENT = "DUPLICATE_CODEC_WEIGHT_PERCENT"
        const val DUPLICATE_BETTER_CODEC_MARGIN_PERCENT = "DUPLICATE_BETTER_CODEC_MARGIN_PERCENT"

        const val DEFAULT_SUBTITLE_LANGUAGE = "en"
        const val DEFAULT_SUBTITLE_SYNC_MIN_FIT_PERCENT = 50
        const val DEFAULT_TRANSCRIPTION_MAX_EXTRACTIONS = 3
        const val DEFAULT_MEDIA_CACHE_TTL_DAYS = 90L
        const val DEFAULT_MEDIA_CACHE_NOT_FOUND_TTL_DAYS = 7L
        const val DEFAULT_SEARCH_MAX_RESULTS_PER_ENGINE = 500

        /** More than about 8 threads don't read faster: on the rclone mount of the library the mount (one core) is the limit, not ffprobe. */
        const val DEFAULT_DUPLICATE_PROBE_THREADS = 8
        const val DEFAULT_DUPLICATE_CODEC_WEIGHT_PERCENT = 100
        const val DEFAULT_DUPLICATE_BETTER_CODEC_MARGIN_PERCENT = 20

        /** In the home of the user boat runs as, not in /tmp: other users of the machine can't link or create files there. */
        fun defaultHtpasswdPath(): String = System.getProperty("user.home") + "/tmp/htpasswd"
    }
}
