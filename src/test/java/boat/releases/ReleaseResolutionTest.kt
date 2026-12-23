package boat.releases

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.api.Test

internal class ReleaseResolutionTest {

    @ParameterizedTest
    @CsvSource(
        "Dobi.S01.1080p.WEB.x265-GRP, 1080",
        "Dobi S01E02 720p HDTV, 720",
        "Dobi.2020.2160p.UHD.BluRay, 2160",
        "Dobi 2020 4K HDR, 2160",
        "Dobi 2020 4K Remastered 1080p BluRay, 1080",
        "Dobi.2020.UHD.BluRay.1080p, 1080",
        "Dobi 2020 1080p + 720p, 720",
        "Dobi [1920x1080] 01, 1080",
        "Dobi.hd720p30, 720",
        "Dobi.2020.1080i.HDTV, 1080",
    )
    fun `should read the height a name tells`(name: String, height: Int) {
        assertThat(ReleaseResolution.heightOf(name)).isEqualTo(height)
    }

    @Test
    fun `should tell nothing without a resolution`() {
        assertThat(ReleaseResolution.heightOf("Dobi.S01.DVDRip.x264")).isNull()
        assertThat(ReleaseResolution.heightOf("Dobi 1080 2020")).isNull()
    }
}
