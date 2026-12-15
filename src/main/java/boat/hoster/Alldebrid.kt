package boat.hoster

import boat.core.BoatSettings
import boat.transfer.TransferStatus
import boat.core.HttpUser
import boat.search.SearchHit
import boat.core.TorrentFile
import boat.core.Caches
import boat.core.Expiring
import boat.core.Formatting
import boat.releases.MagnetUris
import boat.releases.ReleaseNames
import boat.core.HttpHelper
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * AllDebrid, API v4 and v4.1 (https://docs.alldebrid.com). The api key goes in the `Authorization` header, so it is
 * never part of an url (and a log), the parameters are sent as POST form. Errors come as HTTP 200 with
 * `"status": "error"`. Used by [HosterGateway] if `ALLDEBRID_APIKEY` is set.
 *
 * AllDebrid allows 12 requests a second and 600 a minute and answers more with 429 or 503, so the requests take turns
 * ([rateLimiter]) and one refused that way is tried again after a pause.
 */
class Alldebrid(
    httpHelper: HttpHelper,
    private val apiKey: () -> String? = { BoatSettings().alldebridApiKey },
    /** How often and how long to wait for a link that AllDebrid has to prepare first (`delayed`). */
    private val delayedLinkPollMillis: Long = 5_000,
    private val delayedLinkMaxPolls: Int = 24,
    /** How many hits of a search [cachedTorrentIds] checks at most, the best rated ones. */
    private val maxCacheProbes: Int = MAX_ACTIVE_MAGNETS,
    private val rateLimiter: RateLimiter = RateLimiter.of(
        "alldebrid",
        RateLimiterConfig.custom()
            .limitForPeriod(1)
            .limitRefreshPeriod(Duration.ofSeconds(1).dividedBy(REQUESTS_PER_SECOND))
            .timeoutDuration(MAX_WAIT_FOR_TURN)
            .build()
    ),
    private val pause: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
    /** Runs the deletes of the cache check, so the search doesn't wait for them. */
    private val inBackground: (() -> Unit) -> Unit = { work -> Thread.ofVirtual().name("alldebrid-cache-check").start(work) },
) : HttpUser(httpHelper), MultifileHoster {
    private val jsonMapper = JsonMapper.builder().build()

    /** The traffic left for [cachedTorrentIds], so a search doesn't ask for it each time. */
    private val trafficForCacheCheck = Expiring<Double>(Caches.HOSTER_TRAFFIC)

    /**
     * The magnets of the cache check which wait for their delete, their hash by their id. [getTransfers] leaves them
     * out, so the sync never takes one for a transfer, and [addToDownloadQueue] keeps the one it adds.
     */
    private val probesToDelete = ConcurrentHashMap<String, String>()

    /** An add and a delete of the cache check don't run at the same time, AllDebrid answers both with the same id. */
    private val probeLock = ReentrantLock()

    /** A magnet the cache check uploaded a moment ago gets the same id, so it is no longer deleted. */
    override fun addToDownloadQueue(uri: String): AddTransferResult = probeLock.withLock {
        MagnetUris.infoHash(uri)?.let { hash -> probesToDelete.values.removeIf { it == hash } }
        val response = call("v4/magnet/upload", "magnets[]" to uri)
        // the service treats a message with "error" in it as failed
        if (response.isEmpty()) return AddTransferResult("error: no answer from AllDebrid")
        val magnet = data(response)?.path("magnets")?.path(0)
        val remoteId = magnet?.path("id")?.takeIf { it.isNumber }?.asString()
        if (remoteId == null || magnet.path("error")?.isMissingNode == false) {
            log.error("adding the magnet failed: {}", response)
            return AddTransferResult(if (response.contains("error")) response else "error: $response")
        }
        return AddTransferResult(response, remoteId)
    }

    override fun getTransfers(): List<HosterTransfer> {
        val magnets = data(call("v4.1/magnet/status"))?.path("magnets") ?: return emptyList()
        return magnets.filterNot { probesToDelete.containsKey(it.path("id").asString()) }.mapNotNull { magnet ->
            try {
                parseMagnet(magnet)
            } catch (e: Exception) {
                // a single malformed magnet must not hide all others
                log.error("couldn't parse magnet: {}", magnet, e)
                null
            }
        }
    }

    internal fun parseMagnet(magnet: JsonNode): HosterTransfer {
        val name = requiredText(magnet, "filename")
        val size = magnet.path("size").asLong()
        val status = HosterStatus.of(magnet.path("statusCode").asInt(-1))
        // finished magnets don't tell what was downloaded
        val downloaded = if (status == TransferStatus.READY_TO_BE_DOWNLOADED) size else magnet.path("downloaded").asLong()
        val progress = if (size > 0) downloaded.toDouble() / size else 0.0
        val downloadSpeed = magnet.path("downloadSpeed").asLong()
        return HosterTransfer(
            source = getName(),
            name = name,
            size = Formatting.humanReadableByteCountBinary(size),
            // documented without, but the status has it
            magnetUri = magnet.path("hash").asString().takeIf { it.isNotBlank() }?.let { ReleaseNames.buildMagnetUriFromHash(it, name) } ?: "",
            remoteId = requiredText(magnet, "id"),
            remoteStatusText = magnet.path("status").asString(),
            remoteTransferStatus = status,
            remoteProgress = String.format("%f", progress),
            remoteProgressInPercent = progress,
            eta = if (downloadSpeed > 0 && size > downloaded) Duration.ofSeconds((size - downloaded) / downloadSpeed) else Duration.ZERO,
            speedBytesPerSecond = downloadSpeed,
        )
    }

    /**
     * The files of a ready magnet with direct download links. Empty if any of them can't be unlocked: a partial
     * listing would upload some files and then delete the rest from the hoster.
     */
    override fun getFiles(torrent: HosterTransfer): List<TorrentFile> {
        if (torrent.remoteId.isEmpty()) return emptyList()
        val files = data(call("v4/magnet/files", "id[]" to torrent.remoteId))?.path("magnets")?.path(0)?.path("files")
        if (files == null || !files.isArray) {
            log.error("could not read the files of [{}]", torrent.name)
            return emptyList()
        }
        val torrentFiles = mutableListOf<TorrentFile>()
        try {
            collectFiles(files, "", torrentFiles)
        } catch (e: Exception) {
            log.error("could not read the files of [{}]: {}", torrent.name, e.message)
            return emptyList()
        }
        return torrentFiles
    }

    /** The files tree: a folder has a name `n` and entries `e`, a file a name `n`, a size `s` and a link `l`. */
    private fun collectFiles(nodes: JsonNode, prefix: String, torrentFiles: MutableList<TorrentFile>) {
        for (node in nodes) {
            val name = requiredText(node, "n")
            if (node.has("e")) {
                collectFiles(node.path("e"), "$prefix$name/", torrentFiles)
            } else {
                val link = requiredText(node, "l")
                val directLink = unlock(link) ?: throw IllegalStateException("could not unlock [$prefix$name]")
                torrentFiles.add(TorrentFile(name = prefix + name, id = link, filesize = node.path("s").asLong(), url = directLink))
            }
        }
    }

    /** Turns the link of a file into a direct download link, waits for links AllDebrid has to prepare first. */
    internal fun unlock(link: String): String? {
        val unlocked = data(call("v4/link/unlock", "link" to link)) ?: return null
        unlocked.path("link").asString().takeIf { it.isNotBlank() }?.let { return it }
        val delayedId = unlocked.path("delayed").takeIf { it.isNumber }?.asString() ?: return null
        repeat(delayedLinkMaxPolls) {
            Thread.sleep(delayedLinkPollMillis)
            val delayed = data(call("v4/link/delayed", "id" to delayedId)) ?: return null
            when (delayed.path("status").asInt()) {
                DELAYED_LINK_READY -> return delayed.path("link").asString().takeIf { it.isNotBlank() }
                DELAYED_LINK_FAILED -> return null
            }
        }
        log.error("the link of [{}] wasn't ready after {} tries", link, delayedLinkMaxPolls)
        return null
    }

    /**
     * There is no cache check anymore (`/v4/magnet/instant` answers 404), but a magnet AllDebrid has already is `ready`
     * right after the upload. So the best rated [maxCacheProbes] hits are uploaded and deleted again right away.
     *
     * A magnet the account holds already is never uploaded nor deleted: it is cached if it is ready. Every not cached
     * upload downloads until it is deleted, and AllDebrid refuses more than [getMaximumActiveTransfers] of those, so
     * only as many are uploaded as there are free. Nothing is uploaded without the list of the account, nor without a
     * subscription or traffic left: a torrent that is cached there couldn't be downloaded anyway.
     */
    override fun cachedTorrentIds(torrents: List<SearchHit>): Set<String> {
        if (torrents.none { it.infoHash != null }) return emptySet()
        if (trafficForCacheCheck.get { getRemainingTrafficInMB() } <= 0.0) {
            log.debug("no subscription or traffic left at AllDebrid, its cache isn't checked")
            return emptySet()
        }
        val candidates = torrents.mapNotNull { hit -> hit.infoHash?.let { it to hit } }
            .distinctBy { (hash, _) -> hash }
            .sortedByDescending { (_, hit) -> hit.searchRating }
            .take(maxCacheProbes)
        if (candidates.isEmpty()) return emptySet()
        val held = data(call("v4.1/magnet/status"))?.path("magnets")?.takeIf { it.isArray }?.toList() ?: return emptySet()
        val heldStatusByHash = held.filter { it.path("hash").asString().isNotBlank() }
            .associate { it.path("hash").asString().lowercase() to it.path("statusCode").asInt(-1) }
        val heldIds = held.mapNotNull { it.path("id").takeIf { id -> id.isNumber }?.asString() }.toSet()
        val cached = candidates.filter { (hash, _) -> heldStatusByHash[hash] == STATUS_READY }.map { (_, hit) -> hit.torrentId }
        val freeSlots = getMaximumActiveTransfers() - heldStatusByHash.values.count { it in ACTIVE_STATUSES }
        val probes = candidates.filter { (hash, _) -> hash !in heldStatusByHash }.take(freeSlots.coerceAtLeast(0))
        if (probes.isEmpty()) return cached.toSet()
        return (cached + probe(probes, heldIds)).toSet()
    }

    /**
     * Uploads the [probes] at once, the torrent ids of those which are ready. Every upload except [heldIds] is deleted
     * [inBackground], unless it is added meanwhile. Until then the next check counts it as held, and a ready one as cached.
     */
    private fun probe(probes: List<Pair<String, SearchHit>>, heldIds: Set<String>): List<String> {
        val magnets = probes.map { (hash, _) -> "magnet:?xt=urn:btih:$hash" }
        val uploaded = data(call("v4/magnet/upload", *magnets.map { "magnets[]" to it }.toTypedArray()))
            ?.path("magnets")?.takeIf { it.isArray }?.toList() ?: return emptyList()
        val cached = mutableListOf<String>()
        val uploadedIds = mutableListOf<String>()
        uploaded.forEach { magnet ->
            val id = magnet.path("id").takeIf { it.isNumber }?.asString()
            val hash = magnet.path("hash").asString().lowercase().ifBlank { null }
                ?: MagnetUris.infoHash(magnet.path("magnet").asString())
            if (id != null && id !in heldIds) {
                uploadedIds += id
                probesToDelete[id] = hash.orEmpty()
            }
            val hit = probes.firstOrNull { (probeHash, _) -> probeHash == hash }?.second
            if (hit != null && magnet.path("ready").asBoolean() && magnet.path("error").isMissingNode) cached += hit.torrentId
        }
        // one by one in turns, the search shows its results meanwhile
        if (uploadedIds.isNotEmpty()) inBackground { uploadedIds.forEach { deleteProbe(it) } }
        log.info("AllDebrid has {} of {} checked torrents cached", cached.size, probes.size)
        return cached
    }

    /** Unless it was added meanwhile. Forgotten if the delete fails: it is then left like any magnet boat didn't add. */
    private fun deleteProbe(id: String) = probeLock.withLock {
        if (probesToDelete.remove(id) == null) return@withLock
        if (data(call("v4/magnet/delete", "id" to id)) == null) log.error("the cache check left magnet {} at AllDebrid", id)
    }

    override fun delete(transfer: HosterTransfer) {
        if (data(call("v4/magnet/delete", "id" to transfer.remoteId)) == null) {
            log.error("Deleting failed: {}", transfer.remoteId)
        }
    }

    override fun getPrio(): Int {
        return 2
    }

    /**
     * Premium accounts have no traffic limit for magnets (only some file hosters have daily quotas), a trial has its
     * remaining quota in MB (0 if it isn't sent), everything else none. A trial is premium too (`isPremium` and
     * `isTrial` are both true), so the trial is checked first.
     */
    override fun getRemainingTrafficInMB(): Double {
        val user = data(call("v4/user"))?.path("user") ?: return 0.0
        return when {
            user.path("isTrial").asBoolean() -> user.path("remainingTrialQuota").asDouble()
            user.path("isPremium").asBoolean() -> UNLIMITED_TRAFFIC_MB
            else -> 0.0
        }
    }

    /** AllDebrid refuses more (MAGNET_TOO_MANY_ACTIVE). */
    override fun getMaximumActiveTransfers(): Int {
        return MAX_ACTIVE_MAGNETS
    }

    override fun getName(): String {
        return this.javaClass.simpleName
    }

    override fun toString(): String {
        return getName()
    }

    /** The answer, empty without one. A request refused as one too many (429, 503) is tried [MAX_RETRIES] times more. */
    private fun call(endpoint: String, vararg parameters: Pair<String, String>): String {
        val body = parameters.joinToString("&") { (name, value) -> Formatting.urlEncode(name) + "=" + Formatting.urlEncode(value) }
        val headers = mapOf("Authorization" to "Bearer ${apiKey()}", "Content-Type" to "application/x-www-form-urlencoded")
        var retries = 0
        while (true) {
            if (!rateLimiter.acquirePermission()) {
                log.warn("gave up waiting for the turn of an AllDebrid request to {}", endpoint)
                return ""
            }
            val response = httpHelper.postPageResponse(API_URL + endpoint, body, headers)
            if (response.status !in TOO_MANY_REQUESTS_STATUSES || retries >= MAX_RETRIES) return response.page
            // 1, 2, 4 seconds unless AllDebrid says how long
            val wait = Duration.ofSeconds((response.retryAfterSeconds ?: (1L shl retries)).coerceIn(1, MAX_RETRY_WAIT_SECONDS))
            log.warn("AllDebrid refused a request to {} with {}, trying again in {}s", endpoint, response.status, wait.toSeconds())
            pause(wait)
            retries++
        }
    }

    /** The `data` of a successful answer, null (and logged) for an error or an answer that can't be read. */
    private fun data(response: String): JsonNode? {
        if (response.isEmpty()) return null
        val root = try {
            jsonMapper.readTree(response)
        } catch (e: Exception) {
            log.error("couldn't read the answer of AllDebrid: {}", response.take(200))
            return null
        }
        if (root.path("status").asString() != "success") {
            log.error("AllDebrid answered with an error: {}", root.path("error"))
            return null
        }
        return root.path("data")
    }

    private fun requiredText(node: JsonNode, field: String): String {
        val value = node.path(field)
        require(!value.isMissingNode && !value.isNull) { "missing field [$field] in $node" }
        return value.asString()
    }

    companion object {
        private val log = LoggerFactory.getLogger(Alldebrid::class.java)
        private const val API_URL = "https://api.alldebrid.com/"
        private const val DELAYED_LINK_READY = 2
        private const val DELAYED_LINK_FAILED = 3
        private const val STATUS_READY = 4
        private const val MAX_ACTIVE_MAGNETS = 30
        /** Queued, downloading, compressing and uploading: what counts against the active magnets. */
        private val ACTIVE_STATUSES = 0..3

        /** Below the documented 12 a second and 600 a minute, one every 125 ms (480 a minute). */
        private const val REQUESTS_PER_SECOND = 8L
        private val MAX_WAIT_FOR_TURN: Duration = Duration.ofSeconds(30)
        private val TOO_MANY_REQUESTS_STATUSES = setOf(429, 503)
        private const val MAX_RETRIES = 3
        private const val MAX_RETRY_WAIT_SECONDS = 30L

        /** 10 TB, more than any download; premium has no traffic limit for magnets. */
        const val UNLIMITED_TRAFFIC_MB = 10.0 * 1024 * 1024
    }
}
