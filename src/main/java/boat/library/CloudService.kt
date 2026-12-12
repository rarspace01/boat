package boat.library

import boat.config.Caches
import boat.utilities.Expiring
import boat.config.BoatSettings
import boat.torrent.TorrentFile
import boat.torrent.ReleaseNames.determineTypeOfMedia
import boat.torrent.ReleaseNames.prepareTorrentName
import boat.torrent.TorrentType
import boat.utilities.LoggerDelegate
import boat.utilities.StringUtil
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import org.springframework.util.StringUtils
import java.util.*
import java.util.stream.Collectors

@Service
class CloudService internal constructor(
    private val cloudFileService: CloudFileService,
    private val nanoTime: () -> Long,
    private val settings: BoatSettings = BoatSettings(),
) {
    @Autowired
    constructor(cloudFileService: CloudFileService, settings: BoatSettings) : this(cloudFileService, System::nanoTime, settings)

    /** For tests, with the settings of boat.cfg. */
    constructor(cloudFileService: CloudFileService) : this(cloudFileService, System::nanoTime)

    private val folderCheck = Expiring<Boolean>(nanoTime) { isReady -> if (isReady) Caches.TARGET_FOLDER_READY else Caches.TARGET_FOLDER_NOT_READY }

    private val freeSpace = Expiring<Long?>(Caches.FREE_SPACE, nanoTime)

    companion object {
        private val logger by LoggerDelegate()
    }

    /**
     * Whether the target folder (`RCLONEDIR`) can be listed. Checked on the start, a success is kept for a day (so an
     * expired token is noticed). A failure is checked again after a minute, so a remote which is late or was fixed
     * doesn't need a restart. Only one check runs at a time, while it waits for a hanging remote the others get the last answer.
     */
    val isTargetFolderReady: Boolean
        get() = folderCheck.getOrLast(whileLoading = false) {
            val path = settings.rcloneDir
            val isReady = path != null && cloudFileService.isDirectoryReachable(path)
            if (isReady) logger.info("target folder [{}] is ready", path) else logger.error("target folder [{}] can't be listed, nothing is downloaded until it can", path)
            isReady
        }

    @EventListener(ApplicationReadyEvent::class)
    fun verifyTargetFolderOnStart() {
        isTargetFolderReady
    }

    /**
     * The free space on the remote of the target folder in bytes, null if unknown. Kept for ten minutes; while a check
     * runs, the others get the last answer instead of waiting for rclone.
     */
    val freeSpaceInBytes: Long?
        get() = freeSpace.getOrLast(whileLoading = null) {
            settings.rcloneDir?.let { cloudFileService.getFreeSpaceInBytes(it) }
        }

    /** The next [freeSpaceInBytes] asks rclone again, e.g. after a download filled some of the space. */
    fun forgetFreeSpace() {
        freeSpace.forget()
    }

    private fun deductSeriesNameFrom(preparedTorrentName: String): String {
        return Arrays.stream(
            preparedTorrentName
                .lowercase(Locale.getDefault())
                .trim { it <= ' ' }
                .replace("s[0-9]+e[0-9]+.*".toRegex(), "")
                .replace("season[.\\s]?[0-9-]+.*".toRegex(), "")
                .trim { it <= ' ' }
                .replace("\\s+".toRegex(), ".")
                .split("\\.".toRegex())
                .dropLastWhile { it.isEmpty() }
                .toTypedArray()
        )
            .map { str: String -> StringUtils.capitalize(str) }
            .collect(Collectors.joining("."))
    }

    /** The folder of a download without a matched title, by the kind of files in it. */
    fun buildDestinationPath(name: String?, filesFromTorrent: List<TorrentFile>): Pair<String, String> =
        buildDestinationPathWithTypeOfMedia(name, determineTypeOfMedia(filesFromTorrent))

    private fun buildDestinationPathWithTypeOfMedia(name: String?, torrentType: TorrentType): Pair<String, String> {
        val basePath = settings.rcloneDir
        val preparedTorrentName = prepareTorrentName(name)
        val torrentNameFirstLetterDeducted = StringUtil.deductFirstTorrentLetter(preparedTorrentName)
        var optionalSeriesString = ""
        if (TorrentType.SERIES_SHOWS == torrentType) {
            optionalSeriesString = deductSeriesNameFrom(preparedTorrentName) + "/"
        }
        return Pair(
            torrentNameFirstLetterDeducted,
            (basePath + "/" + torrentType.type + "/" + torrentNameFirstLetterDeducted + "/"
                    + optionalSeriesString)
        )
    }

}

