package boat.search

import boat.core.Workers
import boat.core.HttpHelper
import org.apache.commons.codec.binary.Hex
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import boat.core.Formatting
import boat.core.HttpUser

@Service
class TorrentInfoService(httpHelper: HttpHelper, private val workers: Workers = Workers.SHARED) :
    HttpUser(httpHelper) {

    private val torrentService = TorrentService(httpHelper)

    // loaded when needed (the service must start even if the tracker list is not reachable), the list is cached
    private val trackerUrl: String
        get() = torrentService.trackerUrls.first()


    companion object {
        private val log = LoggerFactory.getLogger(this::class.java)
        private const val REFRESH_TIMEOUT_SECONDS = 30L
        private const val REQUEST_TIMEOUT_MILLIS = 10 * 1000
        /** Request-URI Too Long and Payload Too Large: the tracker refuses that many hashes at once. */
        private val URL_TOO_LONG_STATUSES = setOf(413, 414)

        /**
         * Trackers refuse the request somewhere above 100 hashes (url longer than about 6000 characters), this stays
         * well below that.
         */
        const val BATCH_SIZE = 40
        private val HASH_PATTERN = Regex("^[a-fA-F0-9]{40}$")
    }

    class TrackerStats(val seeders: Int, val leechers: Int)

    /**
     * Asks the tracker for the seeders and leechers of the torrents, also of the cached ones: a hoster which doesn't
     * have one cached (AllDebrid) needs seeders to download it. Many hashes go into one scrape request, which is
     * much faster than a request per torrent. The batches are asked in parallel on [Workers.trackerRequests], shared by
     * all searches, so a search with many results doesn't send a request per batch at once.
     *
     * Returns the hits in the same order, those the tracker knows as copies with its stats, the others as they were.
     */
    fun refreshTorrentStats(torrentList: List<SearchHit>): List<SearchHit> {
        val startOfRefresh = System.currentTimeMillis()
        val hashes = torrentList.map { it.trackerHash() }.filterNotNull().distinct()
        val statsByHash = ConcurrentHashMap<String, TrackerStats>()
        try {
            val tracker = trackerUrl
            val tasks = hashes.chunked(BATCH_SIZE).map { batch ->
                Callable { statsByHash.putAll(scrape(tracker, batch)) }
            }
            // tasks which didn't finish in time are cancelled
            workers.trackerRequests.invokeAll(tasks, REFRESH_TIMEOUT_SECONDS, TimeUnit.SECONDS).forEach { future ->
                if (future.isCancelled) return@forEach
                try {
                    future.get()
                } catch (e: ExecutionException) {
                    log.error("Refresh of a batch of torrents failed", e.cause)
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            log.error("refreshTorrentStats() interrupted")
        }
        log.info("Refresh of {} torrents took {}ms", hashes.size, System.currentTimeMillis() - startOfRefresh)
        return torrentList.map { torrent ->
            val stats = torrent.trackerHash()?.let { statsByHash[it] } ?: return@map torrent
            torrent.copy(seeder = stats.seeders, leecher = stats.leechers, statsVerified = true)
        }
    }

    /** The hash the tracker knows the torrent by (lowercase hex), null if it has none (e.g. a direct download url). */
    private fun SearchHit.trackerHash(): String? = torrentId.takeIf { it.matches(HASH_PATTERN) }?.lowercase()

    /**
     * The stats of the [hashes] (lowercase hex) the tracker knows. The answer lists the hashes sorted and only the
     * known ones, so the stats are matched by hash. A tracker refuses requests with too many hashes (url too long),
     * then the hashes are asked for in two halves, down to single requests. If the tracker can't be reached at all
     * nothing is retried.
     */
    internal fun scrape(trackerUrl: String, hashes: List<String>): Map<String, TrackerStats> {
        val queryUrl = trackerUrl.replace("announce", "scrape") + "?info_hash=" +
                hashes.joinToString("&info_hash=") { hash -> Formatting.urlEncode(Hex.decodeHex(hash)) }
        val response = try {
            httpHelper.getBinary(queryUrl, REQUEST_TIMEOUT_MILLIS)
        } catch (e: IOException) {
            log.warn("tracker {} not reachable: {}", trackerUrl, e.message)
            return emptyMap()
        }
        // only a url which is too long is worth smaller batches, any other error (404, 5xx, no scrape) would be the same for them
        if (response.status in URL_TOO_LONG_STATUSES && hashes.size > 1) {
            val halves = hashes.chunked((hashes.size + 1) / 2)
            return halves.fold(emptyMap()) { stats, half -> stats + scrape(trackerUrl, half) }
        }
        val answer = if (response.status in 200..299) Bencode.decode(response.body) as? Map<*, *> else null
        return parseScrapeAnswer(answer)
    }

    private fun parseScrapeAnswer(answer: Map<*, *>?): Map<String, TrackerStats> {
        val files = answer?.get("files") as? Map<*, *> ?: return emptyMap()
        val stats = mutableMapOf<String, TrackerStats>()
        files.forEach { (key, value) ->
            val entry = value as? Map<*, *> ?: return@forEach
            val seeders = (entry["complete"] as? Long)?.toInt() ?: return@forEach
            val leechers = (entry["incomplete"] as? Long)?.toInt() ?: return@forEach
            val hash = (key as? String)?.takeIf { it.length == 20 }?.map { "%02x".format(it.code) }?.joinToString("") ?: return@forEach
            stats[hash] = TrackerStats(seeders, leechers)
        }
        return stats
    }
}
