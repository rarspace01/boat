package boat.hoster

import boat.core.BoatSettings
import boat.core.Formatting
import boat.core.HttpHelper
import boat.core.HttpUser
import boat.core.TorrentFile
import boat.releases.ReleaseNames
import boat.search.SearchHit
import boat.transfer.TransferStatus
import io.github.resilience4j.ratelimiter.RateLimiter
import io.github.resilience4j.ratelimiter.RateLimiterConfig
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * TorBox, API v1 (https://api-docs.torbox.app). The api key goes in the `Authorization` header; only the download
 * links (`requestdl`) take it as `token` parameter, which [HttpHelper.redactSecrets] hides in logs. Every answer has
 * `success`, `error` (a code like `BAD_TOKEN`), `detail` and `data`. Used by [HosterGateway] if `TORBOX_APIKEY` is set.
 *
 * TorBox allows 300 requests a minute (and 60 uncached torrents an hour) and answers more with 429, so the requests take
 * turns ([rateLimiter]) and one refused that way is tried again after a pause. The downloads of a day are limited too, see
 * [getRemainingTrafficInMB].
 */
class Torbox(
    httpHelper: HttpHelper,
    private val apiKey: () -> String? = { BoatSettings().torboxApiKey },
    private val rateLimiter: RateLimiter = RateLimiter.of(
        "torbox",
        RateLimiterConfig.custom()
            .limitForPeriod(1)
            .limitRefreshPeriod(Duration.ofSeconds(1).dividedBy(REQUESTS_PER_SECOND))
            .timeoutDuration(MAX_WAIT_FOR_TURN)
            .build()
    ),
    private val pause: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
    private val boundary: () -> String = { "boat-" + UUID.randomUUID() },
    private val now: () -> Instant = Instant::now,
) : HttpUser(httpHelper), MultifileHoster {
    private val jsonMapper = JsonMapper.builder().build()

    /**
     * Adds a magnet. TorBox's torrent endpoint takes no direct download urls. A torrent TorBox only queues (its active
     * limit) is answered with a `queued_id` and no `torrent_id`. TorBox lists it under `queued/getqueued`, not in
     * `torrents/mylist`, until a slot is free; boat then finds it by its hash.
     */
    override fun addToDownloadQueue(uri: String): AddTransferResult {
        if (!uri.startsWith("magnet:", ignoreCase = true)) return AddTransferResult("error: TorBox only takes magnet uris")
        val boundary = boundary()
        val body = "--$boundary\r\nContent-Disposition: form-data; name=\"magnet\"\r\n\r\n$uri\r\n--$boundary--\r\n"
        val response = call("torrents/createtorrent", body, "multipart/form-data; boundary=$boundary")
        // the service treats a message with "error" in it as failed, and every answer of TorBox has an "error" field
        val root = read(response) ?: return AddTransferResult("error: no answer from TorBox")
        if (!root.path("success").asBoolean()) {
            log.error("adding the magnet failed: {}", response)
            return AddTransferResult("error: ${errorOf(root)}")
        }
        val data = root.path("data")
        val remoteId = data.path("torrent_id").takeIf { it.isNumber }?.asString()
        val queued = remoteId == null && data.path("queued_id").isNumber
        return AddTransferResult((if (queued) "queued: " else "added: ") + root.path("detail").asString(), remoteId)
    }

    override fun getTransfers(): List<HosterTransfer> {
        val torrents = data(call("torrents/mylist?bypass_cache=true&files=false")) ?: return emptyList()
        if (!torrents.isArray) return emptyList()
        return torrents.mapNotNull { torrent ->
            try {
                parseTorrent(torrent)
            } catch (e: Exception) {
                // a single malformed torrent must not hide all others
                log.error("couldn't parse torrent: {}", torrent, e)
                null
            }
        }
    }

    internal fun parseTorrent(torrent: JsonNode): HosterTransfer {
        val name = requiredText(torrent, "name")
        val size = torrent.path("size").asLong()
        val status = HosterStatus.ofTorbox(
            torrent.path("download_state").asString(), torrent.path("download_finished").asBoolean(), torrent.path("download_present").asBoolean()
        )
        // documented "from 0 to 1"; the speed is in bytes a second, the eta in seconds
        val progress = if (status == TransferStatus.READY_TO_BE_DOWNLOADED) 1.0 else torrent.path("progress").asDouble().coerceIn(0.0, 1.0)
        val downloadSpeed = torrent.path("download_speed").asLong()
        val eta = torrent.path("eta").asLong()
        return HosterTransfer(
            source = getName(),
            name = name,
            size = Formatting.humanReadableByteCountBinary(size),
            magnetUri = torrent.path("hash").asString().takeIf { it.isNotBlank() }?.let { ReleaseNames.buildMagnetUriFromHash(it, name) } ?: "",
            remoteId = requiredText(torrent, "id"),
            remoteStatusText = torrent.path("download_state").asString(),
            remoteTransferStatus = status,
            remoteProgress = String.format("%f", progress),
            remoteProgressInPercent = progress,
            eta = if (eta in 1..<MAX_ETA_SECONDS) Duration.ofSeconds(eta) else Duration.ZERO,
            speedBytesPerSecond = downloadSpeed,
        )
    }

    /**
     * The files of a ready torrent with direct download links. Empty if any of them has no link: a partial listing
     * would upload some files and then delete the rest from the hoster.
     */
    override fun getFiles(torrent: HosterTransfer): List<TorrentFile> {
        if (torrent.remoteId.isEmpty()) return emptyList()
        val data = data(call("torrents/mylist?bypass_cache=true&id=${Formatting.urlEncode(torrent.remoteId)}"))
        // asked for by id it answers the torrent itself, not a list
        val files = (if (data?.isArray == true) data.path(0) else data)?.path("files")
        if (files == null || !files.isArray || files.isEmpty) {
            log.error("could not read the files of [{}]", torrent.name)
            return emptyList()
        }
        val torrentFiles = mutableListOf<TorrentFile>()
        for (file in files) {
            val name = requiredText(file, "name")
            val fileId = requiredText(file, "id")
            val url = downloadLink(torrent.remoteId, fileId)
            if (url == null) {
                log.error("could not get the link of [{}] of [{}]", name, torrent.name)
                return emptyList()
            }
            torrentFiles.add(TorrentFile(name = name, id = fileId, filesize = file.path("size").asLong(), url = url))
        }
        return torrentFiles
    }

    private fun downloadLink(torrentId: String, fileId: String): String? {
        val parameters = "token=${Formatting.urlEncode(apiKey() ?: "")}&torrent_id=${Formatting.urlEncode(torrentId)}" +
            "&file_id=${Formatting.urlEncode(fileId)}&redirect=false"
        return data(call("torrents/requestdl?$parameters"))?.asString()?.takeIf { it.startsWith("http") }
    }

    override fun cachedTorrentIds(torrents: List<SearchHit>): Set<String> = cachedTorrentFiles(torrents).keys

    /**
     * Asks TorBox which of the hits it has cached, with their files, by their info hashes, [MAX_HASHES_PER_CHECK] at a
     * time (the hashes go in the url). Hits without an info hash can't be asked for.
     */
    override fun cachedTorrentFiles(torrents: List<SearchHit>): Map<String, List<String>?> {
        val hitsByHash = torrents.mapNotNull { hit -> hit.infoHash?.lowercase()?.let { it to hit.torrentId } }.toMap()
        return hitsByHash.keys.chunked(MAX_HASHES_PER_CHECK).flatMap { hashes ->
            cachedFilesByHash(hashes).mapNotNull { (hash, files) -> hitsByHash[hash]?.let { it to files } }
        }.toMap()
    }

    /** The cached ones of the [hashes] with the names of their files, null if TorBox listed none. */
    private fun cachedFilesByHash(hashes: List<String>): Map<String, List<String>?> {
        val data = data(call("torrents/checkcached?format=list&list_files=true&hash=" + hashes.joinToString(","))) ?: return emptyMap()
        // a list in format "list", an object keyed by hash otherwise; nothing cached may come as null
        val entries = if (data.isArray) data.toList() else data.properties().map { it.value }
        return entries.mapNotNull { entry ->
            val hash = entry.path("hash").asString().lowercase().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            hash to fileNamesOf(entry)
        }.toMap()
    }

    private fun fileNamesOf(entry: JsonNode): List<String>? {
        val files = entry.path("files").takeIf { it.isArray && !it.isEmpty } ?: return null
        return files.mapNotNull { file ->
            (file.path("name").asString().takeIf { it.isNotBlank() } ?: file.path("short_name").asString().takeIf { it.isNotBlank() })
        }.ifEmpty { null }
    }

    override fun delete(transfer: HosterTransfer) {
        val torrentId = transfer.remoteId.toLongOrNull()
        if (torrentId == null) {
            log.error("Deleting failed, no torrent id: {}", transfer)
            return
        }
        val body = jsonMapper.writeValueAsString(mapOf("torrent_id" to torrentId, "operation" to "delete"))
        if (read(call("torrents/controltorrent", body, "application/json"))?.path("success")?.asBoolean() != true) {
            log.error("Deleting failed: {}", transfer.remoteId)
        }
    }

    /** After [Premiumize], before [Alldebrid], see [HosterGateway.selectHoster]. */
    override fun getPrio(): Int {
        return 2
    }

    /**
     * What is left of the daily bandwidth of a paid plan: [dailyLimitInBytes] less the downloads of the last 24 hours
     * ([usedBandwidthInBytes]), the whole limit if TorBox doesn't tell them. None for [PAUSE_AFTER_DAILY_LIMIT] after
     * TorBox refused a download link for the limit, whatever its statistics say. The free plan gets none: it is limited
     * to small torrents with cooldowns between them, so boat doesn't count on it.
     */
    override fun getRemainingTrafficInMB(): Double {
        val user = data(call("user/me")) ?: return 0.0
        val plan = user.path("plan").asInt(FREE_PLAN)
        maximumActiveTransfers = (ACTIVE_TORRENTS_BY_PLAN[plan] ?: DEFAULT_ACTIVE_TORRENTS) + user.path("additional_concurrent_slots").asInt(0)
        maximumTorrentSizeInBytes = MAX_TORRENT_BYTES_BY_PLAN[plan] ?: DEFAULT_MAX_TORRENT_BYTES
        if (plan == FREE_PLAN || now().isBefore(dailyLimitReachedUntil)) return 0.0
        return (dailyLimitInBytes - (usedBandwidthInBytes() ?: 0L)).coerceAtLeast(0L) / BYTES_PER_MB
    }

    /**
     * The bytes downloaded in the last 24 hours, null (and logged) if TorBox doesn't tell. When its day starts isn't
     * documented, so this is the most the day can have. The hour which began before the 24 hours counts as a whole.
     */
    private fun usedBandwidthInBytes(): Long? {
        val hours = data(call("user/stats?general=false&bandwidth=true&bandwidth_grouping=hour"))?.path("bandwidth")
        if (hours == null || !hours.isArray) {
            log.warn("TorBox doesn't tell the used bandwidth, the whole daily limit counts as left")
            return null
        }
        val oldestHour = now().minus(24, ChronoUnit.HOURS).truncatedTo(ChronoUnit.HOURS)
        return try {
            hours.filter { !hourOf(it).isBefore(oldestHour) }.sumOf { it.path("bytes_downloaded").asLong(0) }
        } catch (e: Exception) {
            log.warn("couldn't read the bandwidth statistics of TorBox, the whole daily limit counts as left: {}", e.message)
            null
        }
    }

    private fun hourOf(entry: JsonNode): Instant = OffsetDateTime.parse(requiredText(entry, "date")).toInstant()

    /** The daily bandwidth, TorBox only names it when it refuses a download for it ([rememberDailyLimit]). */
    @Volatile
    private var dailyLimitInBytes = DEFAULT_DAILY_LIMIT_BYTES

    @Volatile
    private var dailyLimitReachedUntil = Instant.MIN

    /** Whether TorBox refused a request with [errorPage] because the daily bandwidth is used up; if so it is remembered. */
    private fun rememberDailyLimit(errorPage: String): Boolean {
        if (!errorPage.contains(DAILY_LIMIT_ERROR)) return false
        val data = read(errorPage)?.path("data")
        data?.path("daily_bandwidth_limit")?.asLong(0)?.takeIf { it > 0 }?.let { dailyLimitInBytes = it }
        dailyLimitReachedUntil = now().plus(PAUSE_AFTER_DAILY_LIMIT)
        log.warn(
            "the daily bandwidth of TorBox is used up ({} of {}), it gets no downloads for {} minutes",
            Formatting.humanReadableByteCountBinary(data?.path("daily_bandwidth_usage")?.asLong(0) ?: 0),
            Formatting.humanReadableByteCountBinary(dailyLimitInBytes), PAUSE_AFTER_DAILY_LIMIT.toMinutes(),
        )
        return true
    }

    /** The plan's active slots and bought extra ones, as of the last [getRemainingTrafficInMB]. */
    @Volatile
    private var maximumActiveTransfers = DEFAULT_ACTIVE_TORRENTS

    /**
     * How many torrents TorBox downloads at once for the plan (more are queued or refused with `ACTIVE_LIMIT`).
     * Cached torrents don't take a slot, except on the free plan.
     */
    override fun getMaximumActiveTransfers(): Int {
        return maximumActiveTransfers
    }

    /** Cached torrents don't count as active (TorBox changelog, January and October 2024), except on the free plan. */
    override fun startsCachedWithoutSlot(): Boolean = true

    /** It has few slots; one stays free in case a cached torrent needs one after all. */
    override fun getSlotsKeptForCached(): Int = 1

    /** The plan's size limit, as of the last [getRemainingTrafficInMB]. */
    @Volatile
    private var maximumTorrentSizeInBytes = DEFAULT_MAX_TORRENT_BYTES

    /** TorBox refuses a larger torrent with `DOWNLOAD_TOO_LARGE`. */
    override fun getMaximumTorrentSizeInBytes(): Long {
        return maximumTorrentSizeInBytes
    }

    override fun getName(): String {
        return this.javaClass.simpleName
    }

    override fun toString(): String {
        return getName()
    }

    /**
     * The answer, empty without one: a GET without [body], a POST with it. A request refused as one too many (429) is
     * tried [MAX_RETRIES] times more, unless the daily bandwidth is used up: that takes hours.
     */
    private fun call(endpoint: String, body: String? = null, contentType: String? = null): String {
        val headers = buildMap {
            put("Authorization", "Bearer ${apiKey()}")
            contentType?.let { put("Content-Type", it) }
        }
        var retries = 0
        while (true) {
            if (!rateLimiter.acquirePermission()) {
                log.warn("gave up waiting for the turn of a TorBox request to {}", endpoint.substringBefore('?'))
                return ""
            }
            val url = API_URL + endpoint
            val response = if (body == null) httpHelper.getPageResponse(url, headers) else httpHelper.postPageResponse(url, body, headers)
            val isDailyLimit = response.status == TOO_MANY_REQUESTS && rememberDailyLimit(response.errorPage)
            if (response.status != TOO_MANY_REQUESTS || isDailyLimit || retries >= MAX_RETRIES) {
                // a refused key (401) or a failure comes without a page to read, so it would otherwise pass unseen
                if (response.status !in 200..299 && response.page.isEmpty()) log.error("TorBox answered a request to {} with HTTP {}", endpoint.substringBefore('?'), response.status)
                return response.page
            }
            // 1, 2, 4 seconds unless TorBox says how long
            val wait = Duration.ofSeconds((response.retryAfterSeconds ?: (1L shl retries)).coerceIn(1, MAX_RETRY_WAIT_SECONDS))
            log.warn("TorBox refused a request to {} with {}, trying again in {}s", endpoint.substringBefore('?'), response.status, wait.toSeconds())
            pause(wait)
            retries++
        }
    }

    private fun read(response: String): JsonNode? {
        if (response.isEmpty()) return null
        return try {
            jsonMapper.readTree(response)
        } catch (e: Exception) {
            log.error("couldn't read the answer of TorBox: {}", HttpHelper.redactSecrets(response.take(200)))
            null
        }
    }

    /** The `data` of a successful answer, null (and logged) for an error or an answer that can't be read. */
    private fun data(response: String): JsonNode? {
        val root = read(response) ?: return null
        if (!root.path("success").asBoolean()) {
            log.error("TorBox answered with an error: {}", errorOf(root))
            return null
        }
        return root.path("data").takeIf { !it.isMissingNode && !it.isNull }
    }

    private fun errorOf(root: JsonNode): String = root.path("error").asString() + " " + root.path("detail").asString()

    private fun requiredText(node: JsonNode, field: String): String {
        val value = node.path(field)
        require(!value.isMissingNode && !value.isNull) { "missing field [$field] in $node" }
        return value.asString()
    }

    companion object {
        private val log = LoggerFactory.getLogger(Torbox::class.java)
        private const val API_URL = "https://api.torbox.app/v1/api/"
        private const val FREE_PLAN = 0

        /**
         * The `plan` of `user/me`: 0 Free, 1 Essential, 2 Pro, 3 Standard (API docs). The slots are those TorBox names
         * for its plans, they aren't in the API.
         */
        private val ACTIVE_TORRENTS_BY_PLAN = mapOf(0 to 1, 1 to 3, 2 to 10, 3 to 5)

        /** The smallest paid plan, until the plan is known. */
        private const val DEFAULT_ACTIVE_TORRENTS = 3

        private const val GIB = 1024L * 1024 * 1024

        /** The size limits of `DOWNLOAD_TOO_LARGE` in the API docs: Free 10 GiB, Essential and Standard 200 GiB, Pro 1 TiB. */
        private val MAX_TORRENT_BYTES_BY_PLAN = mapOf(0 to 10 * GIB, 1 to 200 * GIB, 2 to 1024 * GIB, 3 to 200 * GIB)

        /** The smallest paid plan, until the plan is known. */
        private const val DEFAULT_MAX_TORRENT_BYTES = 200 * GIB

        /** The docs name "around 100" as what fits in the url. */
        internal const val MAX_HASHES_PER_CHECK = 100

        /** An eta further away is TorBox's way of saying it doesn't know (stalled). */
        private const val MAX_ETA_SECONDS = 365L * 24 * 3600

        /** Below the documented 300 a minute, one every 250 ms (240 a minute). */
        private const val REQUESTS_PER_SECOND = 4L
        private val MAX_WAIT_FOR_TURN: Duration = Duration.ofSeconds(30)
        private const val TOO_MANY_REQUESTS = 429
        private const val MAX_RETRIES = 3
        private const val MAX_RETRY_WAIT_SECONDS = 60L

        private const val DAILY_LIMIT_ERROR = "DAILY_BANDWIDTH_LIMIT_EXCEEDED"

        /** 1.5 TiB, what TorBox and the example in its API docs name in [DAILY_LIMIT_ERROR]. */
        internal const val DEFAULT_DAILY_LIMIT_BYTES = 1536 * GIB

        /** Then boat tries TorBox again if its statistics show traffic left. When the limit resets isn't documented. */
        internal val PAUSE_AFTER_DAILY_LIMIT: Duration = Duration.ofHours(1)
        private const val BYTES_PER_MB = 1024.0 * 1024
    }
}
