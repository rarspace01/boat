package boat.hoster

import boat.core.BoatSettings
import boat.core.HttpUser
import boat.releases.MagnetUris
import boat.search.SearchHit
import boat.transfer.TransferStatus
import boat.core.TorrentFile
import boat.core.Formatting
import boat.core.HttpHelper
import boat.core.Parallel
import com.google.gson.JsonParser
import org.apache.logging.log4j.util.Strings
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern

/**
 * Premiumize, its API as documented at https://www.premiumize.me/api (checked by `PremiumizeContractTest`). The api key
 * goes in the `Authorization` header, so it is never part of an url; the endpoints which change something take their
 * parameters as POST form. Errors come as HTTP 200 with `"status": "error"`.
 */
class Premiumize(
    httpHelper: HttpHelper,
    private val settings: BoatSettings = BoatSettings(),
    /** Waits for the hoster, e.g. until an added transfer shows up in its list; the tests don't wait. */
    private val pause: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
) : HttpUser(httpHelper), MultifileHoster {
    private val apiKey: String get() = settings.premiumizeApiKey.orEmpty()

    private val jsonMapper = JsonMapper.builder().build()

    /** The bytes of the finished transfers by their remote id, see [withSizes]. */
    private val sizesOfFinished = ConcurrentHashMap<String, Long>()

    /**
     * For already cached torrents the id returned by transfer/create differs from the id in transfer/list,
     * so the remote id is resolved by diffing the transfer list before and after the add.
     */
    @Synchronized
    override fun addToDownloadQueue(uri: String): AddTransferResult {
        val remoteIdsBefore = getTransfers().map { it.remoteId }.toSet()
        val response = post("transfer/create", buildAddTransferForm(uri))
        val createdId = extractCreatedId(response) ?: return AddTransferResult(response)
        var remoteTorrentsAfter = getTransfers()
        if (remoteTorrentsAfter.none { it.remoteId !in remoteIdsBefore }) {
            pause(WAIT_FOR_ADDED_TRANSFER)
            remoteTorrentsAfter = getTransfers()
        }
        val remoteId = resolveRemoteId(uri, remoteIdsBefore, remoteTorrentsAfter, createdId)
        return AddTransferResult(response, remoteId)
    }

    private fun extractCreatedId(response: String): String? {
        return try {
            val jsonNode = jsonMapper.readTree(response)
            if (jsonNode.path("status").asString() == "success") jsonNode.path("id").asString().ifEmpty { null } else null
        } catch (_: Exception) {
            null
        }
    }

    fun resolveRemoteId(
        uri: String,
        remoteIdsBefore: Set<String>,
        remoteTorrentsAfter: List<HosterTransfer>,
        createdId: String
    ): String {
        val newRemoteTorrents = remoteTorrentsAfter.filter { it.remoteId !in remoteIdsBefore }
        val hash = (MagnetUris.infoHash(uri) ?: uri).lowercase()
        newRemoteTorrents.firstOrNull { it.magnetUri.isNotEmpty() && it.torrentId == hash }?.let { return it.remoteId }
        if (newRemoteTorrents.size == 1) {
            val remoteId = newRemoteTorrents.first().remoteId
            if (remoteId != createdId) {
                log.info("resolved remote id [{}] instead of created id [{}] for [{}]", remoteId, createdId, uri)
            }
            return remoteId
        }
        log.warn(
            "couldn't resolve remote id for [{}], {} new remote transfers, using created id [{}]",
            uri, newRemoteTorrents.size, createdId
        )
        return createdId
    }

    /**
     * The form of transfer/create. The magnet uri has to be url encoded as a whole, otherwise its own parameters (dn, tr)
     * are taken as parameters of the premiumize api and premiumize names the transfer after the truncated magnet uri.
     */
    fun buildAddTransferForm(magnetUri: String): String = "src=" + Formatting.urlEncode(cleanMagnetUri(magnetUri))

    private fun cleanMagnetUri(magnetUri: String): String {
        return magnetUri.replace(" ".toRegex(), "_")
    }

    override fun getTransfers(): List<HosterTransfer> {
        val hosterTransfers: List<HosterTransfer>
        val responseTorrents: String = get("transfer/list")
        hosterTransfers = parseRemoteTorrents(responseTorrents)
        return hosterTransfers
    }

    /**
     * The transfer list has no size. A running transfer may tell it in its message ([extractSizeFromString]), for a
     * finished one its files are asked for, once: their size doesn't change any more.
     */
    override fun withSizes(transfers: List<HosterTransfer>): List<HosterTransfer> {
        sizesOfFinished.keys.retainAll(transfers.map { it.remoteId }.toSet())
        return transfers.chunked(PARALLEL_SIZE_REQUESTS).flatMap { chunk ->
            Parallel.all(chunk.map { transfer -> { if (transfer.size.isEmpty()) transfer.copy(size = sizeText(sizeOfFinished(transfer))) else transfer } })
        }
    }

    /** The bytes of the files of a finished transfer, 0 if it isn't finished or they can't be read. */
    private fun sizeOfFinished(transfer: HosterTransfer): Long {
        if (transfer.remoteTransferStatus != TransferStatus.READY_TO_BE_DOWNLOADED) return 0
        sizesOfFinished[transfer.remoteId]?.let { return it }
        val size = try {
            when {
                isSingleFileTorrent(transfer) ->
                    jsonMapper.readTree(get("item/details?id=" + Formatting.urlEncode(transfer.fileId))).path("size").asLong(0)
                // without a folder of its own (e.g. in an external cloud) the root would be listed
                transfer.folderId.isNullOrBlank() || transfer.folderId == "null" -> 0
                else -> getFiles(transfer).sumOf { it.filesize }
            }
        } catch (e: Exception) {
            log.warn("could not read the size of [{}] at Premiumize: {}", transfer.name, e.message)
            0
        }
        if (size > 0) sizesOfFinished[transfer.remoteId] = size
        return size
    }

    private fun sizeText(bytes: Long): String = if (bytes > 0) Formatting.humanReadableByteCountBinary(bytes) else ""

    override fun getPrio(): Int {
        return 1
    }

    override fun getRemainingTrafficInMB(): Double {
        val (responseAccount, boostAccount) = Parallel.all(
            listOf(
                { get("account/info") },
                // the booster points as traffic are only on the account page of the website, which takes the key as parameter
                { httpHelper.getPage("https://www.premiumize.me/account?apikey=$apiKey") },
            )
        )
        return parseRemainingTrafficInMB(responseAccount) + parseRemainingBoostTrafficInMB(boostAccount)
    }

    override fun getMaximumActiveTransfers(): Int {
        return 25
    }

    private fun parseRemainingBoostTrafficInMB(boostAccount: String): Double {
        val document = Jsoup.parse(boostAccount)
        return document.getElementsByClass("col-md-12")
            .filter { element -> element.text().matches(Regex(".*Booster Points .* points available learn more.*")) }
            .filterNotNull()
            .map { element: Element ->
                var boosterPoints = 0.0
                val matcher =
                    Pattern.compile(".*Booster Points (.*) points available learn more.*").matcher(element.text())
                while (matcher.find()) {
                    boosterPoints = matcher.group(1).toDouble()
                }
                boosterPoints * 1024.0
            }.getOrElse(0, defaultValue = { 0.0 })
    }

    private fun parseRemainingTrafficInMB(responseAccount: String): Double {
        return try {
            val jsonNode = jsonMapper.readTree(responseAccount)
            (1.0 - jsonNode.get("limit_used").asDouble()) * 1024.0 * 1024.0
        } catch (_: Exception) {
            0.0
        }
    }

    override fun getName(): String {
        return this.javaClass.simpleName
    }

    override fun toString(): String {
        return getName()
    }

    override fun getFiles(torrent: HosterTransfer): List<TorrentFile> {
        if (isSingleFileTorrent(torrent)) return listOfNotNull(findSingleFile(torrent))
        val returnList: MutableList<TorrentFile> = ArrayList()
        val responseFilesPage = get("folder/list?id=" + Formatting.urlEncode(torrent.folderId.orEmpty()) + "&includebreadcrumbs=false")
        try {
            val rootNode = jsonMapper.readTree(responseFilesPage)
            val localNodes = rootNode.path("content")
            val fileList = localNodes.findParents("type")
            for (jsonFile in fileList) {
                if (jsonFile["type"].asString() == "file") {
                    extractTorrentFileFromJSON(returnList, jsonFile, "")
                } else if (jsonFile["type"].asString() == "folder") {
                    extractTorrentFilesFromJSONFolder(returnList, jsonFile, "")
                }
            }
        } catch (e: Exception) {
            // a partial listing would upload some files and then delete the rest from the hoster
            log.error("could not read the files of [{}]: {}", torrent.name, e.message)
            return emptyList()
        }
        return returnList
    }

    /**
     * The file of a single file transfer, by its `file_id`. It is looked for in the folder of the transfer (the root of
     * the cloud if it has none), only if it isn't there directly the folders below are looked through, one level after
     * the other. Those are the folders of other transfers: one which can't be read is skipped, it doesn't fail this one.
     */
    private fun findSingleFile(torrent: HosterTransfer): TorrentFile? {
        val folderId = torrent.folderId?.takeIf { it.isNotBlank() && it != "null" }
        var folders = listOf(folderId)
        val seen = mutableSetOf<String?>()
        while (folders.isNotEmpty()) {
            val subFolders = mutableListOf<String?>()
            for (folder in folders) {
                if (!seen.add(folder)) continue
                val entries = listFolder(folder) ?: if (folder == folderId) return null else continue
                entries.firstOrNull { it.path("type").asString() == "file" && it.path("id").asString() == torrent.fileId }?.let { file ->
                    return runCatching { mutableListOf<TorrentFile>().also { extractTorrentFileFromJSON(it, file, "") }.single() }
                        .onFailure { log.error("could not read the file of [{}]: {}", torrent.name, it.message) }
                        .getOrNull()
                }
                entries.filter { it.path("type").asString() == "folder" }.mapTo(subFolders) { it.path("id").asString() }
            }
            folders = subFolders
        }
        log.warn("file [{}] of [{}] not found at Premiumize", torrent.fileId, torrent.name)
        return null
    }

    /** The files and folders directly in the folder (the root without an id), null if it can't be read. */
    private fun listFolder(folderId: String?): List<JsonNode>? {
        val page = get("folder/list?" + (folderId?.let { "id=" + Formatting.urlEncode(it) + "&" } ?: "") + "includebreadcrumbs=false")
        return try {
            val content = jsonMapper.readTree(page).path("content")
            if (content.isArray) content.toList() else null
        } catch (e: Exception) {
            log.warn("could not list the folder [{}] at Premiumize: {}", folderId ?: "root", e.message)
            null
        }
    }

    private fun isSingleFileTorrent(torrent: HosterTransfer) =
        torrent.fileId.isNotEmpty() && !torrent.fileId.contains("null")

    private fun extractTorrentFilesFromJSONFolder(
        returnList: MutableList<TorrentFile>,
        jsonFolder: JsonNode,
        prefix: String
    ) {
        val responseFiles = get("folder/list?id=" + Formatting.urlEncode(jsonFolder["id"].asString()) + "&includebreadcrumbs=false")
        val folderName = prefix + jsonFolder["name"].asString() + "/"
        // errors propagate to getFiles, which then returns no files at all
        val rootNode = jsonMapper.readTree(responseFiles)
        val localNodes = rootNode.path("content")
        val fileList = localNodes.findParents("type")
        for (jsonFile in fileList) {
            if (jsonFile["type"].asString() == "file") {
                extractTorrentFileFromJSON(returnList, jsonFile, folderName)
            } else if (jsonFile["type"].asString() == "folder") {
                extractTorrentFilesFromJSONFolder(returnList, jsonFile, folderName)
            } else {
                // not the whole entry, it has the direct download link
                log.error("file extraction error, type: {} - file: {}", jsonFile["type"].asString(), jsonFile.path("name").asString())
            }
        }
    }

    private fun requiredText(node: JsonNode, field: String): String {
        val value = node.path(field)
        require(!value.isMissingNode && !value.isNull) { "missing field [$field] in $node" }
        return value.asString()
    }

    private fun extractTorrentFileFromJSON(
        returnList: MutableList<TorrentFile>,
        jsonFile: JsonNode,
        prefix: String
    ) {
        val tf = TorrentFile(
            name = prefix + requiredText(jsonFile, "name"),
            id = requiredText(jsonFile, "id"),
            filesize = jsonFile.path("size").asLong(),
            url = requiredText(jsonFile, "link"),
        )
        returnList.add(tf)
    }

    private fun parseRemoteTorrents(pageContent: String): ArrayList<HosterTransfer> {
        val hosterTransfers = ArrayList<HosterTransfer>()
        try {
            val rootNode = jsonMapper.readTree(pageContent)
            val localNodes = rootNode.path("transfers")
            for (localNode in localNodes) {
                try {
                    val status = localNode["status"].asString()
                    // deprecated, a link to a proxy of the source, the magnet uri only in older answers: optional
                    val src = localNode.path("src").asString()
                    val messages = localNode["message"].asString().split(",").toTypedArray()
                    hosterTransfers.add(
                        HosterTransfer(
                            source = getName(),
                            name = localNode["name"].asString(),
                            size = sizeText(extractSizeFromString(localNode["message"].asString())),
                            magnetUri = if (src.contains("btih")) src else "",
                            remoteId = localNode["id"].asString(),
                            remoteStatusText = status,
                            remoteTransferStatus = HosterStatus.of(status),
                            remoteProgress = localNode["progress"].toString(),
                            remoteProgressInPercent = localNode["progress"].asDouble(),
                            eta = if (messages.size == 3) extractDurationFromString(messages[2]) else Duration.ZERO,
                            speedBytesPerSecond = extractSpeedFromString(localNode["message"].asString()),
                            folderId = localNode["folder_id"].asString(),
                            fileId = localNode["file_id"].asString(),
                        )
                    )
                } catch (e: Exception) {
                    // a single malformed transfer must not hide all other transfers
                    log.error("couldn't parse transfer: {}", localNode, e)
                }
            }
        } catch (e: Exception) {
            log.error("couldn't parse transfers: {}", pageContent, e)
        }
        return hosterTransfers
    }

    /** The speed in a transfer message like "3.5 MB/s from 12 peers", 0 without one. */
    private fun extractSpeedFromString(message: String): Long {
        val match = SPEED_PATTERN.find(message) ?: return 0
        return Formatting.parseByteSize(match.groupValues[1], match.groupValues[2]) ?: 0
    }

    /** The size in a transfer message like "12% of 3.4 GB", 0 without one: the message is free text, its form isn't documented. */
    private fun extractSizeFromString(message: String): Long {
        val match = SIZE_PATTERN.find(message) ?: return 0
        return Formatting.parseByteSize(match.groupValues[1], match.groupValues[2]) ?: 0
    }

    /**
     * Parses the ETA of a transfer message like "2 days left", "1 hour left" or "about 3 mins left", unknown -> zero.
     */
    private fun extractDurationFromString(durationString: String): Duration {
        val match = durationPattern.find(durationString) ?: return Duration.ZERO
        val value = match.groupValues[1].toLong()
        return when (match.groupValues[2].lowercase()) {
            "day" -> Duration.ofDays(value)
            "hour" -> Duration.ofHours(value)
            "min" -> Duration.ofMinutes(value)
            else -> Duration.ofSeconds(value)
        }
    }

    override fun delete(transfer: HosterTransfer) {
        val page = post("transfer/delete", "id=" + Formatting.urlEncode(transfer.remoteId))
        if (!page.contains("success")) {
            log.error("Deleting failed: {} {}", transfer.remoteId, page.take(200))
        }
    }

    /** The cache of up to [MAXIMUM_QUERY_CACHE_SIZE] torrents is checked per request, the requests run in parallel. */
    override fun cachedTorrentIds(torrents: List<SearchHit>): Set<String> {
        val batches = torrents.chunked(MAXIMUM_QUERY_CACHE_SIZE)
        return if (batches.size <= 1) {
            batches.flatMap { cachedTorrentIdsOfBatch(it) }.toSet()
        } else {
            batches.parallelStream().map { cachedTorrentIdsOfBatch(it) }.toList().flatten().toSet()
        }
    }

    /** The hoster answers a boolean per torrent, in the order they were asked for. */
    private fun cachedTorrentIdsOfBatch(torrents: List<SearchHit>): List<String> {
        val form = torrents.joinToString("&") { Formatting.urlEncode("items[]") + "=" + Formatting.urlEncode(it.torrentId) }
        var pageContent = post("cache/check", form)
        if (Strings.isEmpty(pageContent)) {
            pause(WAIT_BEFORE_ASKING_THE_CACHE_AGAIN)
            pageContent = post("cache/check", form)
        }
        val jsonRoot = runCatching { JsonParser.parseString(pageContent) }.getOrNull()
        if (jsonRoot == null || !jsonRoot.isJsonObject) {
            log.error("couldn't retrieve the cache state of {} torrents: {}", torrents.size, pageContent.take(200))
            return emptyList()
        }
        val response = jsonRoot.asJsonObject["response"]
        if (response == null || response.isJsonNull) {
            log.error("couldn't retrieve the cache state of {} torrents: {}", torrents.size, pageContent.take(200))
            return emptyList()
        }
        val responseArray = response.asJsonArray
        if (responseArray.size() != torrents.size) return emptyList()
        return torrents.zip(responseArray.map { it.asBoolean }).filter { (_, cached) -> cached }.map { (torrent, _) -> torrent.torrentId }
    }

    /** A GET of the API, [endpointAndQuery] like `folder/list?id=1`. */
    private fun get(endpointAndQuery: String): String = httpHelper.getPage(API_URL + endpointAndQuery, null, headers(), HttpHelper.DEFAULT_TIMEOUT)

    /** A POST of the API with [form] (url encoded). */
    private fun post(endpoint: String, form: String): String =
        httpHelper.getPage(API_URL + endpoint, form, headers() + ("Content-Type" to "application/x-www-form-urlencoded"), HttpHelper.DEFAULT_TIMEOUT)

    private fun headers(): Map<String, String> = mapOf("Authorization" to "Bearer $apiKey")

    companion object {
        private const val API_URL = "https://www.premiumize.me/api/"
        private val SPEED_PATTERN = Regex("(\\d+(?:\\.\\d+)?)\\s*((?:[KMGT]i?)?B)/s", RegexOption.IGNORE_CASE)
        private val SIZE_PATTERN = Regex("\\bof\\s+(\\d+(?:\\.\\d+)?)\\s*((?:[KMGT]i?)?B)\\b(?!/s)", RegexOption.IGNORE_CASE)

        /** How many finished transfers are asked for their size at the same time. */
        private const val PARALLEL_SIZE_REQUESTS = 5
        private const val MAXIMUM_QUERY_CACHE_SIZE = 100

        /** An added transfer which isn't listed yet is looked for again after this. */
        private val WAIT_FOR_ADDED_TRANSFER: Duration = Duration.ofSeconds(2)

        /** The cache state is asked for again after this when the hoster answered nothing. */
        private val WAIT_BEFORE_ASKING_THE_CACHE_AGAIN: Duration = Duration.ofMillis(100)
        private val log = LoggerFactory.getLogger(Premiumize::class.java)
        private val durationPattern = Regex("(\\d+)\\s*(day|hour|min|sec)", RegexOption.IGNORE_CASE)
    }
}
