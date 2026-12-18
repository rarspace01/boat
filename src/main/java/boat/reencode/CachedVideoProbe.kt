package boat.reencode

import boat.rename.ProbeResult
import boat.rename.VideoProbe
import java.io.File

/**
 * The [VideoProbe] of the duplicate cleanup on the [ProbeCache] of the re-encode analysis: a video one of them read is
 * not read again by the other while it has the same path below [libraryFolder], size and time, a replaced file is read
 * again. Only what ffprobe read is kept: a file it rejected or could not read (a timeout, an I/O error of the mount) is
 * read again the next time. A file outside [libraryFolder] is read without the cache.
 */
class CachedVideoProbe(
    private val probe: StreamProbe,
    private val cache: ProbeCache,
    libraryFolder: File,
) : VideoProbe {
    private val prefix = libraryFolder.path.trimEnd('/') + "/"

    override fun probe(file: File): ProbeResult {
        val relativePath = file.path.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)
        val size = file.length()
        val modified = file.lastModified()
        relativePath?.let { cache.get(it, size, modified) }?.let { return ProbeResult.Read(it.toVideoInfo()) }
        return when (val result = probe.probe(file)) {
            is StreamProbeResult.Read -> {
                relativePath?.let { cache.put(it, size, modified, result.streams) }
                ProbeResult.Read(result.streams.toVideoInfo())
            }
            is StreamProbeResult.Unreadable -> if (result.broken) ProbeResult.Broken(result.reason) else ProbeResult.Failed(result.reason)
        }
    }
}
