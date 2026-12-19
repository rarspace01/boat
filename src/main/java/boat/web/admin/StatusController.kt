package boat.web.admin

import boat.core.ConfigurationService
import boat.core.Formatting.humanReadableByteCountBinary
import boat.core.Parallel
import boat.core.Parallel.await
import boat.core.PropertiesHelper
import boat.hoster.HosterGateway
import boat.library.CloudService
import boat.library.LibraryIndex
import boat.search.TorrentSearchEngineService
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.backToAdmin
import boat.web.html.sourceComment
import kotlinx.html.br
import kotlinx.html.h3
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.lang.management.ManagementFactory
import java.util.Date

/**
 * The status of boat: its version and mode, the drive, the search engines and the hosters with their traffic. It asks
 * the hosters and the drive, so it takes a moment; the progress page doesn't, it only shows the transfers.
 */
@RestController
@RequestMapping("/boat/admin")
class StatusController(
    private val torrentSearchEngineService: TorrentSearchEngineService,
    private val cloudService: CloudService,
    private val hosterGateway: HosterGateway,
    private val libraryIndex: LibraryIndex,
    private val configurationService: ConfigurationService,
) {

    @GetMapping("/status")
    fun status(): String {
        // the hosters and the drive are asked at the same time
        val hosterTransfers = Parallel.async { hosterGateway.hosterTransfers }
        val traffic = Parallel.async { hosterGateway.getRemainingTrafficInMBByHoster() }
        val targetFolderReady = Parallel.async { cloudService.isTargetFolderReady }
        val freeSpace = Parallel.async { cloudService.freeSpaceInBytes }
        val startDate = Date(ManagementFactory.getRuntimeMXBean().startTime)
        val blockedSearchEngines = torrentSearchEngineService.blockedSearchEngines
        return adminPage {
            backToAdmin()
            h3 { +"System status" }
            +"v:${PropertiesHelper.version} started: $startDate"
            br(); +"MODE: ${configurationService.getServiceMode()}"
            br(); +"target folder: ${if (targetFolderReady.await()) "✅" else "❌"}"
            br(); +"search Cache: ${if (libraryIndex.isFilled) "✅" else "❌"}"
            br(); +"ActiveSearchEngines: ${torrentSearchEngineService.getActiveSearchEngines()}"
            br(); +"InActiveSearchEngines: ${torrentSearchEngineService.inActiveSearchEngines - blockedSearchEngines.toSet()}"
            br(); +"BlockedSearchEngines: $blockedSearchEngines"
            br(); +"Active MultifileHoster: ${hosterGateway.multifileHosterList}"
            br(); +"Active DL MultifileHoster: ${hosterGateway.multifileHosterListForDownloads}"
            br(); +("TrafficLeft: " + traffic.await().entries
                .joinToString(", ") { (hoster, trafficInMB) -> hoster + ": " + humanReadableByteCountBinary(trafficInMB.toLong() * 1024 * 1024) })
            br(); +"SpaceLeft: ${freeSpace.await()?.let { humanReadableByteCountBinary(it) } ?: "unknown"}"
            val atTheHosters = runCatching { hosterTransfers.await() }.getOrNull()
            br(); +"Torrents at the hosters: ${atTheHosters?.size ?: "unknown"}"
            sourceComment(" D [${atTheHosters?.size}]: $atTheHosters ")
        }
    }
}
