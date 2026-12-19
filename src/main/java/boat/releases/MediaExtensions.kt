package boat.releases

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** The file extensions of videos and subtitles, the files boat puts into the library. */
object MediaExtensions {
    val subtitle = setOf("srt", "sub", "idx", "ass", "ssa", "vtt", "sup")

    val video = setOf(
        "mkv", "mp4", "avi", "m4v", "mov", "wmv", "mpg", "mpeg", "ts", "m2ts", "webm", "flv", "divx", "ogm",
        // containers of older rips, broadcasts, cameras and recorders
        "mts", "m2t", "tp", "trp", "3gp", "3g2", "rm", "rmvb", "asf", "f4v", "qt", "ogv", "mk3d", "wtv", "mxf", "evo",
        "amv", "mpe", "m2v", "nsv", "nuv", "ty", "pva", "viv", "vp3", "svq3", "dv", "fli", "bivx", "xvid"
    )

    /** The lowercase extension of a file name or path, also of an url encoded one, empty if it has none. */
    fun extensionOf(name: String): String {
        val decoded = if (name.contains('%')) runCatching { URLDecoder.decode(name, StandardCharsets.UTF_8) }.getOrDefault(name) else name
        return decoded.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    }

    fun isVideo(name: String): Boolean = extensionOf(name) in video

    /**
     * Whether the listed files of a torrent have no video at all: then it is no release of a movie or an episode but
     * a fake, often a program (an exe) named like one. An empty list tells nothing.
     */
    fun hasNoVideo(fileNames: List<String>): Boolean = fileNames.isNotEmpty() && fileNames.none { isVideo(it) }
}
