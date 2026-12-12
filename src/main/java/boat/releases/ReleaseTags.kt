package boat.releases

import java.io.IOException
import java.io.InputStreamReader

/** The tags of release names (like "1080p", "x264", "web-dl"), lowercase, from `releasetags.txt`. Read once. */
object ReleaseTags {
    val all: List<String> by lazy {
        try {
            val inputStream = ReleaseTags::class.java.getResourceAsStream("/releasetags.txt") ?: return@lazy emptyList()
            InputStreamReader(inputStream, Charsets.UTF_8).use { it.readText() }.lines().map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        } catch (e: IOException) {
            emptyList()
        }
    }
}
