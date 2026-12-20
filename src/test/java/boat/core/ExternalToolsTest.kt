package boat.core

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

internal class ExternalToolsTest {

    private fun shell(script: String) = ExternalTools.Tool("sh", listOf("-c", script), "testing")

    @Test
    fun `should tell the version of an installed tool and none of a missing or failing one`() {
        assertThat(ExternalTools.version(shell("echo; echo 'ffprobe version 9.1 Copyright (c) 2007-2026 the FFmpeg developers'; seq 1 5000")))
            .isEqualTo("ffprobe version 9.1")
        assertThat(ExternalTools.version(ExternalTools.Tool("boat-no-such-tool", listOf("--version"), "testing"))).isNull()
        assertThat(ExternalTools.version(shell("echo 'usage: x'; exit 2"))).isNull()
    }

    @Test
    fun `should ask again only after a while`() {
        var now = Instant.parse("2026-12-20T12:00:00Z")
        val counter = kotlin.io.path.createTempFile().toFile().apply { deleteOnExit() }
        val tools = ExternalTools(listOf(shell("echo x >> '${counter.path}'; echo v1")), { now }, Duration.ofMinutes(5))

        assertThat(tools.checks().single().version).isEqualTo("v1")
        tools.checks()
        assertThat(counter.readLines()).hasSize(1)
        now = now.plus(Duration.ofMinutes(6))
        assertThat(tools.checks().single().isInstalled).isTrue()
        assertThat(counter.readLines()).hasSize(2)
    }
}
