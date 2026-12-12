package boat.library

import boat.config.BoatSettings
import boat.torrent.TorrentFile
import boat.torrent.TorrentHelper.determineTypeOfMedia
import boat.torrent.TorrentHelper.prepareTorrentName
import boat.torrent.TorrentType
import boat.utilities.LoggerDelegate
import boat.utilities.StringUtil
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import org.springframework.util.StringUtils
import java.util.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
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

    private class FolderCheck(val nanos: Long, val isReady: Boolean)

    @Volatile
    private var lastFolderCheck: FolderCheck? = null
    private val folderCheckLock = ReentrantLock()

    private class FreeSpaceCheck(val nanos: Long, val bytes: Long?)

    @Volatile
    private var lastFreeSpaceCheck: FreeSpaceCheck? = null
    private val freeSpaceCheckLock = ReentrantLock()

    companion object {
        private val logger by LoggerDelegate()
        private val FOLDER_READY_NANOS = TimeUnit.DAYS.toNanos(1)
        private val FOLDER_RETRY_NANOS = TimeUnit.MINUTES.toNanos(1)
        private val FREE_SPACE_NANOS = TimeUnit.MINUTES.toNanos(10)
    }

    /**
     * Whether the target folder (`RCLONEDIR`) can be listed. Checked on the start, a success is kept for a day (so an
     * expired token is noticed). A failure is checked again after a minute, so a remote which is late or was fixed
     * doesn't need a restart. Only one check runs at a time, while it waits for a hanging remote the others get the last answer.
     */
    val isTargetFolderReady: Boolean
        get() {
            val last = lastFolderCheck
            val now = nanoTime()
            if (last != null && now - last.nanos < (if (last.isReady) FOLDER_READY_NANOS else FOLDER_RETRY_NANOS)) return last.isReady
            if (!folderCheckLock.tryLock()) return last?.isReady ?: false
            try {
                val path = settings.rcloneDir
                val isReady = path != null && cloudFileService.isDirectoryReachable(path)
                if (isReady) logger.info("target folder [{}] is ready", path) else logger.error("target folder [{}] can't be listed, nothing is downloaded until it can", path)
                lastFolderCheck = FolderCheck(nanoTime(), isReady)
                return isReady
            } finally {
                folderCheckLock.unlock()
            }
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
        get() {
            val last = lastFreeSpaceCheck
            val now = nanoTime()
            if (last != null && now - last.nanos < FREE_SPACE_NANOS) return last.bytes
            if (!freeSpaceCheckLock.tryLock()) return last?.bytes
            try {
                val path = settings.rcloneDir
                val bytes = if (path == null) null else cloudFileService.getFreeSpaceInBytes(path)
                lastFreeSpaceCheck = FreeSpaceCheck(nanoTime(), bytes)
                return bytes
            } finally {
                freeSpaceCheckLock.unlock()
            }
        }

    /** The next [freeSpaceInBytes] asks rclone again, e.g. after a download filled some of the space. */
    fun forgetFreeSpace() {
        lastFreeSpaceCheck = null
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

