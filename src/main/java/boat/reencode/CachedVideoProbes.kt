package boat.reencode

import boat.rename.LibraryVideoProbes
import boat.rename.VideoProbe
import org.springframework.stereotype.Component
import java.io.File

/** The duplicate cleanup reads the videos through the [ProbeCache] of the re-encode analysis ([CachedVideoProbe]). */
@Component
class CachedVideoProbes(private val cache: ProbeCache) : LibraryVideoProbes {
    override fun forLibrary(libraryFolder: File): VideoProbe = CachedVideoProbe(FfprobeStreamProbe(), cache, libraryFolder)

    override fun save() = cache.save()
}
