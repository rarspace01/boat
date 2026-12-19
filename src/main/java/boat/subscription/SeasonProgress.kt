package boat.subscription

import boat.media.TheTVDBService
import boat.releases.SeasonRelease
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import java.time.LocalDate

/**
 * How far a season is: the episodes TVDB lists of it, those which aired, those the library has and those a transfer
 * downloads right now. The episodes are numbers within the season.
 */
data class SeasonProgress(
    val listed: List<Int>,
    val aired: List<Int>,
    val inLibrary: List<Int>,
    val downloading: List<Int>,
    /** TVDB lists an episode of a later season, the season won't get more episodes. */
    val laterSeasonListed: Boolean,
    val lastAired: LocalDate?,
) {
    /** The aired episodes which are neither in the library nor downloading, in their order. */
    val missing: List<Int> get() = aired.filter { it !in inLibrary && it !in downloading }

    /**
     * True if every listed episode aired and is in the library, and no more will come: a later season is listed, or the
     * last episode aired [DAYS_UNTIL_SEASON_ENDED] days ago. TVDB often lists the next episode only shortly before it airs.
     */
    fun isComplete(today: LocalDate): Boolean =
        listed.isNotEmpty() && aired.size == listed.size && listed.all { it in inLibrary } &&
                (laterSeasonListed || lastAired?.isBefore(today.minusDays(DAYS_UNTIL_SEASON_ENDED)) == true)

    /**
     * True if the season ended (as in [isComplete]) [DAYS_UNTIL_GIVING_UP] days ago, but some episodes are still
     * missing: no torrent of them came up all that time, they aren't searched for ever.
     */
    fun isGivenUp(today: LocalDate): Boolean =
        listed.isNotEmpty() && aired.size == listed.size && lastAired?.isBefore(today.minusDays(DAYS_UNTIL_GIVING_UP)) == true

    companion object {
        const val DAYS_UNTIL_SEASON_ENDED = 30L
        const val DAYS_UNTIL_GIVING_UP = 90L

        /** A transfer in one of these downloads nothing any more. */
        private val INACTIVE = setOf(TransferStatus.ERROR, TransferStatus.UPLOAD_TO_DRIVE_FAILED, TransferStatus.DELETED)

        /**
         * The progress of [season] by the episode [table] of its series, the names of its files in the library
         * ([libraryFiles]) and the [transfers] of the series. A transfer of a season pack of [season] downloads all of
         * its episodes, one of an episode (or a double episode) only that one.
         */
        fun of(
            table: List<TheTVDBService.EpisodeNumbers>, season: Int, libraryFiles: List<String>, transfers: List<Transfer>, today: LocalDate,
        ): SeasonProgress {
            val ofTheSeason = table.filter { it.season == season }
            val listed = ofTheSeason.map { it.episode }.distinct().sorted()
            val airedEpisodes = ofTheSeason.filter { episode -> episode.aired?.let { !it.isAfter(today) } == true }
            val aired = airedEpisodes.map { it.episode }.distinct().sorted()
            val names = libraryFiles.map { it.substringAfterLast('/') }
            val inLibrary = listed.filter { episode -> names.any { SeasonRelease.holdsEpisode(it, season, episode) } }
            val active = transfers.filter { it.transferStatus !in INACTIVE && (it.season == null || it.season == season) }
            val downloading = if (active.any { SeasonRelease.isSeason(it.hosterName, season) }) listed
            else listed.filter { episode -> active.any { SeasonRelease.holdsEpisode(it.hosterName, season, episode) } }
            return SeasonProgress(
                listed = listed,
                aired = aired,
                inLibrary = inLibrary,
                downloading = downloading,
                laterSeasonListed = table.any { it.season > season },
                lastAired = airedEpisodes.mapNotNull { it.aired }.maxOrNull(),
            )
        }
    }
}
