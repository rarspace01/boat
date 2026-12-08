package boat.multifileHoster

import boat.torrent.Torrent
import boat.torrent.TorrentFile
import boat.utilities.RcloneProgress
import java.time.Duration
import java.time.Instant
import kotlin.math.roundToLong

/**
 * How long an upload to the drive still takes and how it is shown. Before enough bytes have been transferred to
 * measure throughput, the duration is estimated from the remaining byte size (10 MiB/s), afterwards from the live
 * rclone transfer speed or the cumulative measured byte rate.
 */
object UploadProgress {
    private const val INITIAL_BYTES_PER_SECOND = 10.0 * 1024.0 * 1024.0
    private const val MIN_BYTES_FOR_SPEED_ESTIMATE = 1L * 1024L * 1024L
    private const val MIN_MILLIS_FOR_SPEED_ESTIMATE = 1_000L

    /**
     * Tracks byte-based progress and remaining ETA across all files of a transfer as they are uploaded by rclone.
     */
    class Tracker(
        private val files: List<TorrentFile>,
        private val clock: () -> Instant = Instant::now,
    ) {
        val totalFiles: Int get() = files.size
        var completedFiles: Int = 0
            private set

        private val totalBytes: Long = files.sumOf { it.filesize.coerceAtLeast(0L) }
        private var doneBytes: Long = 0L
        private var currentFileBytes: Long = 0L
        private var currentFileTotalBytes: Long = 0L
        private var measuredBytes: Long = 0L
        private var measuredMillis: Long = 0L
        private var nonSkippedFiles: Int = 0
        private var activeFileStart: Instant? = null
        private var currentFileSpeedBytesPerSecond: Long = 0L
        private var currentFileEta: Duration? = null
        // kept from one file to the next, otherwise a transfer of small files would hardly ever show one
        private var lastSpeedBytesPerSecond: Long = 0L

        /** The last speed rclone told, 0 before the first one and after the last file. */
        fun speedBytesPerSecond(): Long = if (completedFiles >= files.size) 0L else lastSpeedBytesPerSecond

        fun startFile(index: Int) {
            activeFileStart = clock()
            currentFileBytes = 0L
            currentFileTotalBytes = files[index].filesize.coerceAtLeast(0L)
            currentFileSpeedBytesPerSecond = 0L
            currentFileEta = null
        }

        fun onFileProgress(index: Int, progress: RcloneProgress) {
            if (progress.skipped) return
            val knownSize = files[index].filesize
            if (knownSize > 0L) {
                currentFileBytes = progress.transferredBytes.coerceIn(0L, knownSize)
                currentFileTotalBytes = knownSize
            } else {
                currentFileBytes = progress.transferredBytes.coerceAtLeast(0L)
                currentFileTotalBytes = progress.totalBytes.coerceAtLeast(currentFileBytes)
            }
            currentFileSpeedBytesPerSecond = progress.speedBytesPerSecond.coerceAtLeast(0L)
            currentFileEta = progress.eta
            if (currentFileSpeedBytesPerSecond > 0L) lastSpeedBytesPerSecond = currentFileSpeedBytesPerSecond
        }

        fun finishFile(index: Int, skipped: Boolean = false) {
            val fileSize = files[index].filesize.coerceAtLeast(0L)
            val elapsedMillis = activeFileStart?.let { Duration.between(it, clock()).toMillis().coerceAtLeast(0L) } ?: 0L
            doneBytes += fileSize
            if (!skipped) {
                if (fileSize >= MIN_BYTES_FOR_SPEED_ESTIMATE) {
                    measuredBytes += fileSize
                    measuredMillis += elapsedMillis
                } else if (totalBytes <= 0L) {
                    measuredMillis += elapsedMillis
                }
                nonSkippedFiles++
            }
            completedFiles++
            activeFileStart = null
            currentFileBytes = 0L
            currentFileTotalBytes = 0L
            currentFileSpeedBytesPerSecond = 0L
            currentFileEta = null
        }

        fun progressInPercentage(): Double {
            if (files.isEmpty()) return 0.0
            if (completedFiles >= files.size) return 1.0
            if (totalBytes > 0L) {
                return ((doneBytes + currentFileBytes).toDouble() / totalBytes.toDouble()).coerceIn(0.0, 1.0)
            }
            if (files.size == 1 && currentFileTotalBytes > 0L) {
                return (currentFileBytes.toDouble() / currentFileTotalBytes.toDouble()).coerceIn(0.0, 1.0)
            }
            return (completedFiles.toDouble() / files.size.toDouble()).coerceIn(0.0, 1.0)
        }

        fun remainingDuration(): Duration {
            if (files.isEmpty() || completedFiles >= files.size) return Duration.ZERO
            if (totalBytes <= 0L) {
                if (files.size - completedFiles == 1 && currentFileEta != null) {
                    return currentFileEta!!
                }
                if (nonSkippedFiles > 0 && measuredMillis > 0L) {
                    val millisPerFile = measuredMillis / nonSkippedFiles
                    return Duration.ofMillis(millisPerFile * (files.size - completedFiles))
                }
                return Duration.ZERO
            }
            val remainingBytes = (totalBytes - doneBytes - currentFileBytes).coerceAtLeast(0L)
            if (remainingBytes == 0L) return Duration.ZERO
            val speedBytesPerSecond = effectiveSpeedBytesPerSecond()
            return Duration.ofSeconds((remainingBytes / speedBytesPerSecond).roundToLong())
        }

        fun statusString(): String = formatStatusString(completedFiles, totalFiles, remainingDuration())

        private fun effectiveSpeedBytesPerSecond(): Double {
            if (currentFileSpeedBytesPerSecond > 0L) {
                return currentFileSpeedBytesPerSecond.toDouble()
            }
            val activeMillis = activeFileStart?.let { Duration.between(it, clock()).toMillis().coerceAtLeast(0L) } ?: 0L
            val totalMeasuredBytes = measuredBytes + currentFileBytes
            val totalMeasuredMillis = measuredMillis + activeMillis
            if (totalMeasuredBytes >= MIN_BYTES_FOR_SPEED_ESTIMATE && totalMeasuredMillis >= MIN_MILLIS_FOR_SPEED_ESTIMATE) {
                return totalMeasuredBytes.toDouble() / (totalMeasuredMillis / 1000.0)
            }
            return INITIAL_BYTES_PER_SECOND
        }
    }

    fun getUploadDuration(
        listOfFiles: List<TorrentFile>,
        currentFileNumber: Int,
        startTime: Instant?,
    ): Duration {
        val fileCount = listOfFiles.size
        if (fileCount == 0 || currentFileNumber >= fileCount) return Duration.ZERO
        val totalBytes = listOfFiles.sumOf { it.filesize.coerceAtLeast(0L) }
        val completedBytes = listOfFiles.take(currentFileNumber.coerceAtLeast(0)).sumOf { it.filesize.coerceAtLeast(0L) }
        val remainingBytes = (totalBytes - completedBytes).coerceAtLeast(0L)

        if (totalBytes > 0L) {
            if (startTime != null && currentFileNumber > 0) {
                val elapsedMillis = Duration.between(startTime, Instant.now()).toMillis()
                if (completedBytes >= MIN_BYTES_FOR_SPEED_ESTIMATE && elapsedMillis >= MIN_MILLIS_FOR_SPEED_ESTIMATE) {
                    val bytesPerSecond = completedBytes.toDouble() / (elapsedMillis / 1000.0)
                    return Duration.ofSeconds((remainingBytes / bytesPerSecond).roundToLong())
                }
            }
            return Duration.ofSeconds((remainingBytes / INITIAL_BYTES_PER_SECOND).roundToLong())
        }

        if (startTime == null || currentFileNumber <= 0) return Duration.ZERO
        val diffMillis = Duration.between(startTime, Instant.now()).toMillis().coerceAtLeast(0L)
        val millisPerFile = diffMillis / currentFileNumber.toLong()
        return Duration.ofMillis(millisPerFile * (fileCount - currentFileNumber))
    }

    fun getUploadStatusString(
        @Suppress("UNUSED_PARAMETER") torrentToBeDownloaded: Torrent?,
        listOfFiles: List<TorrentFile>,
        currentFileNumber: Int,
        startTime: Instant?,
    ): String {
        val remainingDuration = getUploadDuration(listOfFiles, currentFileNumber, startTime)
        return formatStatusString(currentFileNumber, listOfFiles.size, remainingDuration)
    }

    fun formatStatusString(completedFiles: Int, totalFiles: Int, remainingDuration: Duration): String =
        String.format(
            "Uploading: %d/%d done ETA: %02d:%02d:%02d",
            completedFiles,
            totalFiles,
            remainingDuration.toHours(),
            remainingDuration.toMinutesPart(),
            remainingDuration.toSecondsPart(),
        )
}
