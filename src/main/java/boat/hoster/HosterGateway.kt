package boat.hoster

import boat.core.Caches
import boat.core.Expiring
import java.time.Duration
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import boat.search.CacheStateLookup
import boat.search.SearchHit
import boat.releases.MagnetUris
import boat.core.TorrentFile
import boat.core.LoggerDelegate
import boat.core.Parallel
import org.springframework.stereotype.Component

/**
 * The multifilehosters as boat sees them: their list (by [MultifileHoster.getPrio]), their torrents and their traffic
 * (both reused for a few seconds, each is an API call per hoster), which hoster a torrent goes to ([selectHoster]), and the files and
 * the deletion of a torrent at its hoster. The search asks it which hosters have its hits cached.
 */
@Component
class HosterGateway(
    /** See [HosterConfiguration], the one with the lowest [MultifileHoster.getPrio] first. */
    multifileHosters: List<MultifileHoster>,
) : CacheStateLookup {
    val multifileHosterList: List<MultifileHoster> = multifileHosters.filter { it !is DirectLinkHoster }.sortedBy { it.getPrio() }
    private val directLinkHosters: List<DirectLinkHoster> = multifileHosters.filterIsInstance<DirectLinkHoster>()

    /** Also those which only take direct links. They get no torrents, so they are left out of the traffic and the slots. */
    val multifileHosterListForDownloads: List<MultifileHoster> = multifileHosterList + directLinkHosters

    /** How long [hosterTransfers] reuses the list of the hosters, shorter in tests. */
    internal var transfersTtl: Duration = Caches.HOSTER_TRANSFERS

    private val cachedTransfers = Expiring<List<HosterTransfer>> { transfersTtl }

    private val cachedRemainingTraffic = Expiring<Map<String, Double>>(Caches.HOSTER_TRAFFIC)

    /**
     * The hits in the same order, as copies which name the hosters that have them [SearchHit.cached], with the
     * [SearchHit.fileNames] of the first of them which listed the files.
     */
    override fun getCachedStateOfTorrents(torrents: List<SearchHit>): List<SearchHit> {
        val cachedFilesByHoster = multifileHosterList.map { it.getName() to it.cachedTorrentFiles(torrents) }
        return torrents.map { hit ->
            val havingIt = cachedFilesByHoster.filter { (_, files) -> hit.torrentId in files }
            if (havingIt.isEmpty()) return@map hit
            val fileNames = hit.fileNames ?: havingIt.firstNotNullOfOrNull { (_, files) -> files[hit.torrentId] }
            hit.copy(cached = hit.cached + havingIt.map { (name, _) -> name }, fileNames = fileNames)
        }
    }

    override fun canTakeCached(torrent: SearchHit): Boolean {
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        return multifileHosterList.any { isCachedAt(torrent, it) && takesTheSizeOf(torrent, it) && hasTrafficFor(torrent, it, trafficByHoster) }
    }

    /**
     * Whether [hoster] takes a torrent of the size of [torrent] ([MultifileHoster.getMaximumTorrentSizeInBytes]); one of
     * unknown size (0) is taken. Asked after the traffic: TorBox learns its plan, and with it its limit, from that.
     */
    private fun takesTheSizeOf(torrent: SearchHit, hoster: MultifileHoster): Boolean {
        val limit = hoster.getMaximumTorrentSizeInBytes()
        return limit <= 0 || torrent.sizeInBytes <= limit
    }

    private fun isCachedAt(torrent: SearchHit, hoster: MultifileHoster): Boolean = torrent.cached.contains(hoster.getName())

    private fun hasTrafficFor(torrent: SearchHit, hoster: MultifileHoster, trafficByHoster: Map<String, Double>): Boolean =
        (trafficByHoster[hoster.getName()] ?: 0.0) > torrent.sizeInBytes / 1024.0 / 1024.0

    /**
     * The hoster a torrent goes to, the same for one the user picks, one of the queue and a restart. Of the hosters
     * which take its size and have more traffic left than it needs (if none has, those which take its size):
     * 1. those where it can start now ([canStartAt]), if there is one; otherwise the transfer waits for a slot,
     * 2. of these, the best one ([bestOf]).
     * A cached torrent without seeders can only come from a hoster which has it cached and the traffic for it. Null if
     * no hoster can take it. A link a [DirectLinkHoster] takes always goes there. [transfers] are boat's transfers,
     * those of a hoster count for its slots.
     */
    fun selectHoster(torrent: SearchHit, transfers: List<Transfer>): MultifileHoster? {
        directLinkHosters.firstOrNull { it.takes(torrent.magnetUri) }?.let { return it }
        val trafficByHoster = getRemainingTrafficInMBByHoster()
        val takingTheSize = multifileHosterList.filter { takesTheSizeOf(torrent, it) }
        val withTraffic = takingTheSize.filter { hasTrafficFor(torrent, it, trafficByHoster) }
        val candidates = if (torrent.cached.isNotEmpty() && torrent.seeder <= 0) {
            withTraffic.filter { isCachedAt(torrent, it) }
        } else {
            withTraffic.ifEmpty { takingTheSize }
        }
        val freeSlots = freeSlotsFor(transfers)
        return bestOf(candidates.filter { canStartAt(it, torrent, freeSlots) }.ifEmpty { candidates }, torrent, trafficByHoster)
    }

    /**
     * The hoster a torrent goes to after the [tried] ones got nowhere with it, the best one ([bestOf]) of the others.
     * Null if none of them has the traffic for it and can start it now: waiting there would be no better.
     */
    fun selectNextHoster(torrent: SearchHit, transfers: List<Transfer>, tried: Collection<String>): MultifileHoster? =
        selectNextHoster(torrent, transfers, tried, getRemainingTrafficInMBByHoster())

    /**
     * The hoster a finished torrent goes to because [source], which has its files, has no traffic for it: the best one
     * ([bestOf]) of the others which can start it now, with [onlyCached] only one which has it cached. What boat's
     * [transfers] at a hoster still need of its traffic is taken off, otherwise all waiting ones would go to the same
     * hoster and wait there. Null if there is none, or for a link: only a magnet can go to any hoster.
     */
    fun selectHosterWithTraffic(torrent: SearchHit, transfers: List<Transfer>, source: String, onlyCached: Boolean = false): MultifileHoster? {
        if (MagnetUris.infoHash(torrent.magnetUri) == null) return null
        val unusedTraffic = getRemainingTrafficInMBByHoster().mapValues { (hoster, trafficInMB) ->
            trafficInMB - transfers.filter { it.source == hoster && !it.transferStatus.isError() }.sumOf { it.sizeInBytes } / 1024.0 / 1024.0
        }
        val excluded = multifileHosterList.filter { it.getName() == source || onlyCached && !isCachedAt(torrent, it) }.map { it.getName() }
        return selectNextHoster(torrent, transfers, excluded, unusedTraffic)
    }

    /** Whether the hoster of the [transfer] has enough traffic for it. One without a known limit has (e.g. the Mediathek). */
    fun hasTrafficFor(transfer: Transfer): Boolean =
        getRemainingTrafficInMBByHoster()[transfer.source]?.let { it > transfer.sizeInBytes / 1024.0 / 1024.0 } ?: true

    private fun selectNextHoster(
        torrent: SearchHit, transfers: List<Transfer>, excluded: Collection<String>, trafficByHoster: Map<String, Double>,
    ): MultifileHoster? {
        val candidates = multifileHosterList.filter {
            it.getName() !in excluded && takesTheSizeOf(torrent, it) && hasTrafficFor(torrent, it, trafficByHoster)
        }
        if (candidates.isEmpty()) return null
        val freeSlots = freeSlotsFor(transfers)
        return bestOf(candidates.filter { canStartAt(it, torrent, freeSlots) }, torrent, trafficByHoster)
    }

    /**
     * Whether [hoster] starts the torrent right away: it has a free active slot, or needs none as it has the torrent
     * cached ([MultifileHoster.startsCachedWithoutSlot]). One it hasn't cached doesn't get the slots it keeps for those
     * ([MultifileHoster.getSlotsKeptForCached]). Unknown slots count as free.
     */
    private fun canStartAt(hoster: MultifileHoster, torrent: SearchHit, freeSlots: Map<String, Int>): Boolean {
        val free = freeSlots[hoster.getName()] ?: return true
        return if (isCachedAt(torrent, hoster)) hoster.startsCachedWithoutSlot() || free > 0 else free > hoster.getSlotsKeptForCached()
    }

    /**
     * Of the [candidates], the first there is:
     * 1. the one with the most traffic left of those which have it cached,
     * 2. the one with the lowest [MultifileHoster.getPrio] of those with more than [MIN_GB_FOR_UNCACHED] of traffic left,
     *    so slow torrents don't take the few active slots of TorBox,
     * 3. the one with the most traffic left.
     * With equal traffic the lowest [MultifileHoster.getPrio] is taken.
     */
    private fun bestOf(candidates: List<MultifileHoster>, torrent: SearchHit, trafficByHoster: Map<String, Double>): MultifileHoster? {
        val traffic = { hoster: MultifileHoster -> trafficByHoster[hoster.getName()] ?: 0.0 }
        // multifileHosterList is sorted by the prio, so the first one is the one with the lowest
        return candidates.filter { isCachedAt(torrent, it) }.maxByOrNull(traffic)
                ?: candidates.firstOrNull { traffic(it) > MIN_GB_FOR_UNCACHED * 1024 }
                ?: candidates.maxByOrNull(traffic)
    }

    /**
     * The torrent of the [transfer] with the hosters which have it cached now, its seeders are unknown. The cache check
     * is a request to the hosters, if it fails the torrent counts as not cached.
     */
    fun withCacheState(transfer: Transfer): SearchHit {
        val hit = SearchHit(source = transfer.source, name = transfer.hosterName, magnetUri = transfer.uri, sizeInMB = transfer.sizeInBytes / 1024.0 / 1024.0)
        return runCatching { getCachedStateOfTorrents(listOf(hit)).single() }
                .onFailure { log.warn("could not check the cache state of {}: {}", transfer.name, it.message) }
                .getOrDefault(hit)
    }

    /**
     * The active slots each hoster has left for a new transfer: [freeSlotsAt] less boat's transfers which wait to be sent
     * to it. Empty if the hosters can't be asked for their torrents, then every hoster counts as having one.
     */
    private fun freeSlotsFor(transfers: List<Transfer>): Map<String, Int> {
        val listed = runCatching { hosterTransfers }
                .onFailure { log.warn("the active slots of the hosters are unknown: {}", it.message) }
                .getOrNull() ?: return emptyMap()
        return multifileHosterList.associate { hoster ->
            val waiting = transfers.count {
                it.source == hoster.getName() && it.transferStatus == TransferStatus.ADDED && !needsNoSlot(it, hoster)
            }
            hoster.getName() to freeSlotsAt(hoster, transfers, listed.filter { it.source == hoster.getName() }) - waiting
        }
    }

    /** Whether the [transfer] can be sent to its [hoster] without a free active slot. */
    fun needsNoSlot(transfer: Transfer, hoster: MultifileHoster): Boolean = transfer.cachedAtHoster && hoster.startsCachedWithoutSlot()

    /**
     * The active slots all hosters have left for a new transfer ([freeSlotsFor]): torrents which are finished or failed
     * at a hoster don't take one, boat's transfers which wait to be sent to it do. Null if the hosters can't be asked
     * for their torrents.
     */
    fun freeActiveSlots(transfers: List<Transfer>): Int? =
        freeSlotsFor(transfers).takeIf { it.isNotEmpty() }?.values?.sumOf { it.coerceAtLeast(0) }

    /**
     * How many more transfers [hoster] takes now: its active limit minus what it still works on. That is the larger of
     * what it lists as active ([listed], also torrents boat didn't add) and the transfers boat sent it which aren't ready
     * yet (a torrent the hoster only queued may not be listed yet), without those which need no slot ([needsNoSlot]).
     */
    fun freeSlotsAt(hoster: MultifileHoster, transfers: List<Transfer>, listed: List<HosterTransfer>): Int {
        val listedActive = listed.count { it.isActive }
        val sentActive = transfers.count {
            it.source == hoster.getName() && it.transferStatus in HosterTransfer.ACTIVE_STATUSES && !needsNoSlot(it, hoster)
        }
        return (hoster.getMaximumActiveTransfers() - maxOf(listedActive, sentActive)).coerceAtLeast(0)
    }

    /**
     * The torrents at the multifilehosters. The status, the queue, the uploads and the cleanup all ask for them, each is
     * an API call per hoster: the list is reused for [Caches.HOSTER_TRANSFERS] and asked for again after boat added
     * or deleted a torrent.
     */
    val hosterTransfers: List<HosterTransfer>
        get() = cachedTransfers.get {
            Parallel.all(multifileHosterListForDownloads.map { multifileHoster -> { multifileHoster.getTransfers() } }).flatten()
        }

    /** The torrents at the hosters changed, the next [hosterTransfers] asks them again. */
    fun forgetTransfers() {
        cachedTransfers.forget()
    }

    /**
     * Asking the multifilehosters costs HTTP calls and this is needed very often, so the sum is reused for
     * [Caches.HOSTER_TRAFFIC].
     */
    fun getRemainingTrafficInMB(): Double = getRemainingTrafficInMBByHoster().values.sum()

    /** The traffic left at each multifilehoster by its name, reused for [Caches.HOSTER_TRAFFIC]. */
    fun getRemainingTrafficInMBByHoster(): Map<String, Double> = cachedRemainingTraffic.get {
        Parallel.all(multifileHosterList.map { multifileHoster -> { multifileHoster.getName() to multifileHoster.getRemainingTrafficInMB() } }).toMap()
    }

    /** Some traffic was used, the next [getRemainingTrafficInMBByHoster] asks the hosters again. */
    fun forgetRemainingTraffic() {
        cachedRemainingTraffic.forget()
    }

    fun getFiles(transfer: HosterTransfer): List<TorrentFile> {
        val hoster = multifileHosterListForDownloads.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == transfer.source }
        return if (hoster != null) {
            hoster.getFiles(transfer)
        } else {
            log.error("no MFH Files present to be downloaded")
            ArrayList()
        }
    }

    fun delete(transfer: HosterTransfer) {
        val hoster = multifileHosterListForDownloads.firstOrNull { multifileHoster: MultifileHoster -> multifileHoster.getName() == transfer.source }
        if (hoster != null) {
            log.info("Deleting torrent: {}", transfer)
            hoster.delete(transfer)
            forgetTransfers()
        } else {
            log.error("Deletion of Torrent not possible: {}", transfer.toString())
        }
    }

    /** What the hoster of the [transfer] lists for it, by its remote id or its info hash. */
    fun findHosterTransfer(transfer: Transfer): HosterTransfer? {
        val hoster = multifileHosterListForDownloads.firstOrNull { it.getName() == transfer.source } ?: return null
        val infoHash = MagnetUris.infoHash(transfer.uri)
        return hoster.getTransfers().firstOrNull { listed ->
            (!transfer.remoteId.isNullOrEmpty() && listed.remoteId == transfer.remoteId) ||
                    (infoHash != null && listed.infoHash == infoHash)
        }
    }

    companion object {
        private val log by LoggerDelegate()

        /** A hoster with less traffic left gets uncached torrents only if no other has more, the rest is for cached ones. */
        const val MIN_GB_FOR_UNCACHED = 100
    }
}
