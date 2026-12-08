package boat.torrent

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SeasonReleaseTest {

    @Test
    fun shouldAcceptOnlyTheWholeSeason() {
        listOf("Bogabo S07 1080p", "Bogabo.S07.COMPLETE.x265", "Bogabo Season 7 (720p)", "Bogabo (Season 07) - 1080p")
            .forEach { assertThat(SeasonRelease.isSeason(it, 7)).`as`(it).isTrue() }
        listOf(
            "Bogabo 1080p", "Bogabo S06 1080p", "Bogabo S07E01", "Bogabo S07.E01", "Bogabo S07 - 13", "Bogabo Season 7 Episode 3",
            "Bogabo S01-S07", "Bogabo Seasons 1 to 7", "Bogabo Season 1-7", "Bogabo S06 S07",
        ).forEach { assertThat(SeasonRelease.isSeason(it, 7)).`as`(it).isFalse() }
    }
}
