package boat.jobs

import boat.core.BoatSettings
import com.sun.net.httpserver.HttpServer
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.TimeUnit

/** [UpdateDownload] and the script it calls, `runBoat.sh`, against a release on this machine. */
internal class UpdateDownloadTest {

    @TempDir
    lateinit var folder: File

    private var release = "new"
    private var checksum: String? = null
    private val requests = mutableListOf<String>()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val file = exchange.requestURI.path.removePrefix("/")
            synchronized(requests) { requests += file }
            val answer = if (file == "boat.jar") release else "${checksum ?: sha256(release)}  boat.jar\n"
            exchange.sendResponseHeaders(200, answer.length.toLong())
            exchange.responseBody.use { it.write(answer.toByteArray()) }
        }
        start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun file(name: String) = File(folder, name)

    /** Runs the script with a `java` which only prints the jar it was started with. */
    private fun runScript(argument: String): Pair<Int, String> {
        val java = File(folder, "bin/java").apply { parentFile.mkdirs(); writeText("#!/bin/bash\necho \"started \$(cat \"\$2\") \$BOAT_UPDATE_SCRIPT\"\nexit 3\n"); setExecutable(true) }
        val builder = ProcessBuilder(File("runBoat.sh").absolutePath, argument).directory(folder).redirectErrorStream(true)
        builder.environment()["PATH"] = java.parent + File.pathSeparator + System.getenv("PATH")
        builder.environment()["BOAT_RELEASE_URL"] = "http://127.0.0.1:${server.address.port}"
        builder.environment()["no_proxy"] = "127.0.0.1"
        val process = builder.start()
        val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue
        return process.exitValue() to output
    }

    @Test
    fun shouldLoadTheReleaseNextToTheRunningJarAndStartItWithoutLoadingItAgain() {
        file("boat.jar").writeText("old")

        assertThat(runScript("--download").first).isEqualTo(0)
        assertThat(file("boat.jar").readText()).isEqualTo("old")
        assertThat(file("boat.jar.next").readText()).isEqualTo("new")

        val (status, output) = runScript("--once")
        assertThat(output).contains("started new").contains("/runBoat.sh")
        assertThat(status).isEqualTo(3)
        assertThat(file("boat.jar.next")).doesNotExist()
        assertThat(requests).containsExactly("boat.jar.sha256", "boat.jar", "boat.jar.sha256")
    }

    @Test
    fun shouldNotLoadAJarWhichIsUpToDate() {
        file("boat.jar").writeText("new")

        assertThat(runScript("--once").second).contains("started new")
        assertThat(requests).containsExactly("boat.jar.sha256")
    }

    @Test
    fun shouldKeepTheJarIfTheChecksumIsWrong() {
        file("boat.jar").writeText("old")
        checksum = sha256("something else")

        assertThat(runScript("--download").first).isEqualTo(1)
        assertThat(runScript("--once").second).contains("started old")
        assertThat(folder.list()).containsExactlyInAnyOrder("bin", "boat.jar")
    }

    @Test
    fun shouldStartTheLoadedJarIfTheReleaseCannotBeReached() {
        file("boat.jar").writeText("old")
        assertThat(runScript("--download").first).isEqualTo(0)
        checksum = "not found"

        assertThat(runScript("--once").second).contains("started new")
    }

    @Test
    fun shouldCallTheScriptWithDownload() {
        val script = file("update.sh").apply { writeText("#!/bin/bash\necho \"\$1\" > \"${folder.absolutePath}/called\"\n"); setExecutable(true) }

        UpdateDownload(BoatSettings.of(BoatSettings.UPDATE_SCRIPT to script.absolutePath)).run()

        assertThat(file("called").readText().trim()).isEqualTo("--download")
    }

    @Test
    fun shouldGiveUpOnAHangingDownload() {
        val script = file("update.sh").apply { writeText("#!/bin/bash\nsleep 60\n"); setExecutable(true) }
        val start = System.nanoTime()

        UpdateDownload(BoatSettings.of(BoatSettings.UPDATE_SCRIPT to script.absolutePath), Duration.ofMillis(300)).run()

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(20))
    }

    @Test
    fun shouldDoNothingWithoutTheScript() {
        UpdateDownload(BoatSettings.of()).run()

        assertThat(folder.list()).isEmpty()
    }
}
