package boat.download

import boat.transfer.Transfer
import boat.releases.MagnetUris
import boat.releases.ReleaseNames
import boat.search.TorrentRating
import boat.core.LoggerDelegate
import org.apache.logging.log4j.util.Strings
import boat.hoster.HosterTransfer
import java.util.Locale

/**
 * Decides if a transfer of boat belongs to a torrent at the multifilehoster.
 */
object TransferMatching {

    private val log by LoggerDelegate()

    /**
     * A transfer only belongs to a torrent at its own hoster: another hoster can have the same torrent (e.g. an older
     * transfer), downloading that one would use the traffic of the wrong hoster.
     */
    fun isAtTheHosterOf(transfer: Transfer, torrent: HosterTransfer): Boolean = transfer.source == torrent.source

    /**
     * Whether the uri of the [transfer] is the [torrent]: a magnet by its info hash, which the hoster has to list (by its
     * remote id is [Transfer.remoteId]'s job: an id of digits can be part of any hash), another uri (a direct link) if it
     * contains the id of the torrent.
     */
    fun uriIsTheTorrent(transfer: Transfer, torrent: HosterTransfer): Boolean {
        if (transfer.uri.isEmpty()) return false
        val hash = MagnetUris.infoHash(transfer.uri)
        return if (hash != null) hash == torrent.infoHash
        else transfer.uri.lowercase(Locale.ROOT).contains(torrent.torrentId.lowercase(Locale.ROOT))
    }

    fun transferMatchedTorrentBySource(transfer: Transfer, torrent: HosterTransfer): Boolean {
        return Strings.isNotEmpty(transfer.uri) && transfer.uri == torrent.magnetUri
    }

    /**
     * The last resort for a torrent whose hash can't tell: the uri of the transfer isn't a magnet (a direct link) or
     * the hoster lists none. Two different hashes are two torrents, however alike their names, e.g. another release
     * of the same title the user added at the hoster, or a magnet of the AllDebrid cache check.
     */
    fun transferMatchedTorrentByName(transfer: Transfer, torrent: HosterTransfer, maxDiff: Int = 0): Boolean {
        if (hashesDiffer(transfer, torrent)) return false
        val transferName = ReleaseNames.getNormalizedTorrentStringWithSpaces(transfer.hosterName).lowercase()
        val torrentName = ReleaseNames.getNormalizedTorrentStringWithSpaces(torrent.name).lowercase()
        // an empty name would match any other empty one
        if (transferName.isBlank() || torrentName.isBlank()) return false
        val matchedByName = transfer.hosterName.isNotEmpty() && transferName.lowercase() == torrentName.lowercase()
        return if (matchedByName) {
            log.warn("transfer only matched by name: {} <-> {}", transfer, torrent)
            true
        } else {
            val transferWordList = transferName.split(" ")
            val torrentWordList = torrentName.split(" ")
            val transferInTorrentCount = transferWordList.count { torrentWordList.contains(it) }
            val torrentInTransferCount = torrentWordList.count { transferWordList.contains(it) }
            val transferDiffCount = transferWordList.size - transferInTorrentCount
            val torrentDiffCount = torrentWordList.size - torrentInTransferCount
            (
                    (transferInTorrentCount.toDouble() / transferWordList.count().toDouble() > 0.75) && transferDiffCount <= maxDiff &&
                            (torrentInTransferCount.toDouble() / torrentWordList.count().toDouble() > 0.75) && torrentDiffCount <= maxDiff
                    ) && !namesOtherRelease(transfer.hosterName, torrent.name)
        }
    }

    private fun hashesDiffer(transfer: Transfer, torrent: HosterTransfer): Boolean {
        val transferHash = MagnetUris.infoHash(transfer.uri) ?: return false
        val torrentHash = torrent.infoHash ?: return false
        return transferHash != torrentHash
    }

    // "s01e02", "s01", "e05", "season 2", "staffel 2" as words of their own
    private val seasonEpisodePattern =
        Regex("(?i)(?<![a-z0-9])(?:s(\\d{1,2})(?:[ .]?e(\\d{1,4}))?|e(\\d{2,4})|(?:season|staffel)[ ._-]?(\\d{1,2}))(?![a-z0-9])")

    /** The seasons and episodes [name] names, e.g. "s1e2", "s3", "e5", the numbers without leading zeros. */
    internal fun seasonsAndEpisodes(name: String): Set<String> =
        seasonEpisodePattern.findAll(name).map { match ->
            val (season, episode, onlyEpisode, namedSeason) = match.destructured
            when {
                season.isNotEmpty() -> "s${season.toInt()}" + (episode.takeIf { it.isNotEmpty() }?.let { "e${it.toInt()}" } ?: "")
                onlyEpisode.isNotEmpty() -> "e${onlyEpisode.toInt()}"
                else -> "s${namedSeason.toInt()}"
            }
        }.toSet()

    /**
     * Whether two names which are nearly the same are releases of another season, episode or year: "Dobi.S01.1080p"
     * and "Dobi.S02.1080p" differ in one word only, the fuzzy match must not take one for the other. A name the hoster
     * cut short may lack the season or the year, only both having one and differing counts.
     */
    internal fun namesOtherRelease(name: String, otherName: String): Boolean {
        val seasons = seasonsAndEpisodes(name)
        val otherSeasons = seasonsAndEpisodes(otherName)
        if (seasons.isNotEmpty() && otherSeasons.isNotEmpty() && seasons != otherSeasons) return true
        val years = TorrentRating.releaseYears(name).toSet()
        val otherYears = TorrentRating.releaseYears(otherName).toSet()
        return years.isNotEmpty() && otherYears.isNotEmpty() && years != otherYears
    }
}
