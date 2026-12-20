package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class OpenSubtitlesHashTest {

    @Test
    fun `should hash a file like the reference implementation of OpenSubtitles`(@TempDir base: File) {
        // the value of the python implementation of the OpenSubtitles wiki for the same bytes
        val file = File(base, "video.mkv").apply { writeBytes(ByteArray(200_000) { i -> ((i * 31 + i / 7) % 256).toByte() }) }

        assertThat(OpenSubtitlesHash.of(file)).isEqualTo("de5b6c81061e89f8")
    }

    @Test
    fun `should not hash a file below 128 KiB`(@TempDir base: File) {
        assertThat(OpenSubtitlesHash.of(File(base, "small.mkv").apply { writeBytes(ByteArray(131_071)) })).isNull()
        assertThat(OpenSubtitlesHash.of(File(base, "zeros.mkv").apply { writeBytes(ByteArray(131_072)) })).isEqualTo("0000000000020000")
    }

    @Test
    fun `should hash like the reference implementation for any size`(@TempDir base: File) {
        assumeTrue(isInstalled("python3"), "python3 is not installed")
        val random = java.util.Random(42)
        // odd sizes, the 128 KiB boundary, and the first and last 64 KiB overlapping or not
        listOf(131_072, 131_073, 196_607, 1_000_003, 5_242_880).forEach { size ->
            val file = File(base, "video-$size.mkv").apply { writeBytes(ByteArray(size).also(random::nextBytes)) }

            assertThat(OpenSubtitlesHash.of(file)).`as`("hash of $size bytes").isEqualTo(referenceHash(file))
        }
    }

    /** The python implementation of the OpenSubtitles wiki ("HashSourceCodes"), as it is written there. */
    private fun referenceHash(file: File): String {
        val script = """
            |import struct, os, sys
            |def hashFile(name):
            |    longlongformat = '<q'
            |    bytesize = struct.calcsize(longlongformat)
            |    with open(name, "rb") as f:
            |        filesize = os.path.getsize(name)
            |        hash = filesize
            |        for x in range(65536 // bytesize):
            |            (l_value,) = struct.unpack(longlongformat, f.read(bytesize))
            |            hash += l_value
            |            hash = hash & 0xFFFFFFFFFFFFFFFF
            |        f.seek(max(0, filesize - 65536), 0)
            |        for x in range(65536 // bytesize):
            |            (l_value,) = struct.unpack(longlongformat, f.read(bytesize))
            |            hash += l_value
            |            hash = hash & 0xFFFFFFFFFFFFFFFF
            |    return "%016x" % hash
            |print(hashFile(sys.argv[1]))
        """.trimMargin()
        val process = ProcessBuilder("python3", "-I", "-c", script, file.path).redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8).trim()
        assertThat(process.waitFor()).`as`("python3: $output").isZero()
        return output
    }

    private fun isInstalled(command: String): Boolean =
        runCatching { ProcessBuilder(command, "--version").redirectErrorStream(true).start().also { it.inputStream.readAllBytes() }.waitFor() == 0 }.getOrDefault(false)
}
