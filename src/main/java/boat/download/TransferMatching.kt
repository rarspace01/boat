package boat.download

import boat.transfer.Transfer
import boat.releases.MagnetUris
import org.apache.logging.log4j.util.Strings
import boat.hoster.HosterTransfer
import java.util.Locale

/**
 * Decides if a transfer of boat belongs to a torrent at the multifilehoster: by the info hash, the remote id or the uri,
 * never by the name. A torrent the user added at the hoster can have nearly the same name as one of boat's.
 */
object TransferMatching {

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
}
