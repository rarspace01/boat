package boat.web

import boat.core.Caches
import boat.core.ConfigurationService
import boat.core.ExternalTools
import boat.core.Formatting.humanReadableByteCountBinary
import boat.core.Parallel
import boat.core.Parallel.await
import boat.core.PropertiesHelper
import boat.hoster.HosterCounts
import boat.hoster.HosterGateway
import boat.hoster.HosterStatistics
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.media.MediaCache
import boat.media.MediaProxyService
import boat.search.TorrentSearchEngineService
import boat.web.WebPages.webPage
import boat.web.admin.AdminController
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.durationText
import boat.web.html.Section
import kotlinx.html.FlowContent
import kotlinx.html.br
import kotlinx.html.h3
import kotlinx.html.li
import kotlinx.html.ul
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.lang.management.ManagementFactory
import java.time.Duration
import java.time.Instant
import java.util.Date

/**
 * The status of boat for every user: its version and mode, the library, the search engines, the hosters and the caches.
 * It asks the hosters and the drive, so it takes a moment; the progress page doesn't. Which hosters there are, their
 * traffic each and the torrents at them are for the admins only, like the hoster of a transfer on the progress page.
 */
@RestController
class StatusController(
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val cloudService: CloudService,
    private val hosterGateway: HosterGateway,
    private val libraryIndex: LibraryIndex,
    private val configurationService: ConfigurationService,
    private val mediaProxyService: MediaProxyService,
    private val hosterStatistics: HosterStatistics,
    private val externalTools: ExternalTools = ExternalTools(),
) {

    @GetMapping("/boat/status")
    fun status(authentication: Authentication? = null): String {
        val isAdmin = AdminController.isAdmin(authentication)
        // the hosters and the drive are asked at the same time
        val hosterTransfers = Parallel.async {
            // only the admins see the torrents and their sizes
            if (isAdmin) hosterGateway.hosterTransfersWithSizes() else hosterGateway.hosterTransfers
        }
        val traffic = Parallel.async { hosterGateway.getRemainingTrafficInMBByHoster() }
        val targetFolderReady = Parallel.async { cloudService.isTargetFolderReady }
        val freeSpace = Parallel.async { cloudService.freeSpaceInBytes }
        val tools = Parallel.async { externalTools.checks() }
        val startDate = Date(ManagementFactory.getRuntimeMXBean().startTime)
        val blockedSearchEngines = torrentSearchEngineService.blockedSearchEngines
        return webPage("Status", Section.STATUS, isAdmin = isAdmin) {
            h3 { +"boat" }
            +"version: ${PropertiesHelper.version}"; br()
            +"started: $startDate"; br()
            +"mode: ${configurationService.getServiceMode()}"; br()
            h3 { +"Tools" }
            tools(tools.await())
            h3 { +"Library" }
            +"target folder: ${if (targetFolderReady.await()) "✅" else "❌"}"; br()
            +"space left: ${freeSpace.await()?.let { humanReadableByteCountBinary(it) } ?: "unknown"}"; br()
            h3 { +"Search cache" }
            +"filled: ${if (libraryIndex.isFilled) "✅" else "❌"}"; br()
            searchCache(libraryIndex.lastRefresh, libraryIndex.refreshStartedAt, Instant.now())
            h3 { +"Search engines" }
            +"active: ${torrentSearchEngineService.getActiveSearchEngines()}"; br()
            +"inactive: ${torrentSearchEngineService.inActiveSearchEngines - blockedSearchEngines.toSet()}"; br()
            +"blocked: $blockedSearchEngines"; br()
            searchEngineTimes(torrentSearchEngineService.responseTimes)
            h3 { +"Hosters" }
            val trafficByHoster = traffic.await()
            +"traffic left: ${bytes(trafficByHoster.values.sum())}"
            if (isAdmin) +(" (" + trafficByHoster.entries.joinToString(", ") { (hoster, mb) -> "$hoster: ${bytes(mb)}" } + ")")
            br()
            val atTheHosters = runCatching { hosterTransfers.await() }.getOrNull()
            +"torrents at the hosters: ${atTheHosters?.size ?: "unknown"}"; br()
            if (isAdmin) {
                +"hosters: ${hosterGateway.multifileHosterList}"; br()
                +"hosters for downloads: ${hosterGateway.multifileHosterListForDownloads}"; br()
                atTheHosters?.takeIf { it.isNotEmpty() }?.let { transfers -> ul { transfers.forEach { li { +it.toString() } } } }
                hosterCounts(runCatching { hosterStatistics.all() }.getOrDefault(emptyList()))
            }
            h3 { +"Media cache" }
            cacheStatistics(mediaProxyService.cacheStatistics())
            h3 { +"Caches" }
            caches()
        }
    }

    private fun bytes(megabytes: Double): String = humanReadableByteCountBinary(megabytes.toLong() * 1024 * 1024)

    /** The status was an admin page before, for bookmarks and links. */
    @GetMapping("/boat/admin/status")
    fun adminStatusRedirect(): ResponseEntity<Void> =
        ResponseEntity.status(HttpStatus.MOVED_PERMANENTLY).header(HttpHeaders.LOCATION, "../status").build()

    companion object {
        /** Whether each program boat runs is installed, with its version, and what of boat is off without it. */
        internal fun FlowContent.tools(checks: List<ExternalTools.Check>) {
            checks.forEach { check ->
                +"${check.tool.command}: "
                if (check.version != null) +"✅ ${check.version}" else +"❌ not installed, needed for ${check.tool.neededFor}"
                br()
            }
        }

        /** What became of the torrents each hoster didn't have cached, see [HosterStatistics]. */
        internal fun FlowContent.hosterCounts(counts: List<HosterCounts>) {
            if (counts.isEmpty()) return
            +"torrents which weren't cached, since they are counted:"
            ul {
                counts.forEach {
                    li {
                        +"${it.hoster}: ${it.added} added, ${it.finished} finished, ${it.stalled} stalled, ${it.failed} failed at the hoster"
                        if (it.takenOver > 0) +" (${it.takenOver} taken over from another hoster, ${it.takenOverFinished} of them finished)"
                    }
                }
            }
        }

        /** What each cache keeps how long, see [Caches]. */
        internal fun FlowContent.caches() {
            Caches.ALL.forEach { +"${it.name}: ${durationText(it.ttl)}"; br() }
        }

        internal fun FlowContent.cacheStatistics(stats: MediaCache.Statistics) {
            +"entries: ${stats.entries} of ${stats.maxEntries} (${stats.expiredEntries} expired)"; br()
            +"media items: ${stats.items}"; br()
            +"oldest entry: ${stats.oldestCachedAt?.let { TIME_FORMAT.format(Instant.ofEpochMilli(it)) } ?: "none"}"; br()
        }

        /**
         * When the search cache (the listings of the letter folders of the library) was built last and how long that took,
         * and since when a build is running.
         */
        internal fun FlowContent.searchCache(last: LibraryIndex.Refresh?, runningSince: Instant?, now: Instant) {
            if (last == null) {
                +"not built yet since the start"
            } else {
                +("last build: ${TIME_FORMAT.format(last.finishedAt)}, took ${durationText(last.duration)} for ${last.folders} folders" +
                        if (last.folders > 0) " (${durationText(last.duration.dividedBy(last.folders.toLong()))} per folder)" else "")
            }
            br()
            runningSince?.let { +"building since ${TIME_FORMAT.format(it)} (${durationText(Duration.between(it, now))})"; br() }
        }

        internal fun FlowContent.searchEngineTimes(times: TorrentSearchEngineService.ResponseTimes?) {
            if (times == null) {
                +"not measured yet"; br()
                return
            }
            +"response times checked: ${TIME_FORMAT.format(times.measuredAt)}"; br()
            times.engines.forEach { +"${it.engine}: ${it.millis} ms"; br() }
        }
    }
}
