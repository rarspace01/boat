package boat.subscription

import boat.media.TheTVDBService.EpisodeNumbers
import boat.transfer.Transfer
import boat.transfer.TransferStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.LocalDate

internal class SeasonProgressTest {

    private val today = LocalDate.of(2026, 12, 19)

    /** Season 2 with [aired] episodes out, a week apart up to [today], and [upcoming] more of it in the coming weeks. */
    private fun table(aired: Int, upcoming: Int = 0, laterSeason: Boolean = false, lastAired: LocalDate = today): List<EpisodeNumbers> =
        listOf(EpisodeNumbers(1, 1, 1, LocalDate.of(2024, 1, 1))) +
                (1..aired).map { EpisodeNumbers(2, it, null, lastAired.minusWeeks((aired - it).toLong())) } +
                (1..upcoming).map { EpisodeNumbers(2, aired + it, null, today.plusWeeks(it.toLong())) } +
                (if (laterSeason) listOf(EpisodeNumbers(3, 1, null, null)) else emptyList())

    private fun file(episode: Int) = "remote:Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi - S02E%02d - Name.mkv".format(episode)

    private fun transfer(name: String, status: TransferStatus = TransferStatus.DOWNLOADING_TO_MULTIHOSTER, season: Int? = 2) =
        Transfer(hosterName = name, remoteMediaId = "{tvdb-1}", transferStatus = status, season = season)

    @Test
    fun shouldTellTheAiredEpisodesWhichAreMissing() {
        val progress = SeasonProgress.of(table(aired = 4, upcoming = 6), 2, listOf(file(1), file(3)), emptyList(), today)

        assertThat(progress.listed).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
        assertThat(progress.aired).containsExactly(1, 2, 3, 4)
        assertThat(progress.inLibrary).containsExactly(1, 3)
        assertThat(progress.missing).containsExactly(2, 4)
        assertThat(progress.isComplete(today)).isFalse
    }

    @Test
    fun shouldNotCountAnEpisodeAsMissingWhichATransferDownloads() {
        val transfers = listOf(
            transfer("Dobi.S02E02.1080p.WEB.h264-GRP"),
            // done for good, it brings nothing
            transfer("Dobi.S02E03.1080p.WEB.h264-GRP", TransferStatus.ERROR),
            transfer("Dobi.S01E04.1080p.WEB.h264-GRP", season = 1),
        )

        val progress = SeasonProgress.of(table(aired = 4), 2, emptyList(), transfers, today)

        assertThat(progress.downloading).containsExactly(2)
        assertThat(progress.missing).containsExactly(1, 3, 4)
    }

    @Test
    fun shouldCountAllEpisodesAsDownloadingWithASeasonPack() {
        val progress = SeasonProgress.of(table(aired = 4), 2, emptyList(), listOf(transfer("Dobi.S02.1080p.WEB.h264-GRP")), today)

        assertThat(progress.missing).isEmpty()
    }

    @Test
    fun shouldCountADoubleEpisodeForBoth() {
        val progress = SeasonProgress.of(table(aired = 4), 2, listOf("remote:Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi - S02E01-E02 - Name.mkv"), emptyList(), today)

        assertThat(progress.inLibrary).containsExactly(1, 2)
    }

    @Test
    fun shouldBeCompleteWhenTheNextSeasonIsListed() {
        val progress = SeasonProgress.of(table(aired = 3, laterSeason = true), 2, (1..3).map { file(it) }, emptyList(), today)

        assertThat(progress.isComplete(today)).isTrue
    }

    @Test
    fun shouldWaitForMoreEpisodesUntilTheSeasonEnded() {
        // TVDB often lists the next episode only shortly before it airs
        val recent = SeasonProgress.of(table(aired = 3), 2, (1..3).map { file(it) }, emptyList(), today)
        val longAgo = SeasonProgress.of(table(aired = 3, lastAired = today.minusDays(31)), 2, (1..3).map { file(it) }, emptyList(), today)

        assertThat(recent.isComplete(today)).isFalse
        assertThat(longAgo.isComplete(today)).isTrue
    }

    @Test
    fun shouldNotBeCompleteWhileEpisodesAreMissingOrToCome() {
        assertThat(SeasonProgress.of(table(aired = 3, laterSeason = true), 2, listOf(file(1), file(3)), emptyList(), today).isComplete(today)).isFalse
        assertThat(SeasonProgress.of(table(aired = 3, upcoming = 1, laterSeason = true), 2, (1..3).map { file(it) }, emptyList(), today).isComplete(today)).isFalse
        // a season TVDB lists nothing of yet
        assertThat(SeasonProgress.of(table(aired = 0, laterSeason = true), 2, emptyList(), emptyList(), today).isComplete(today)).isFalse
    }

    @Test
    fun shouldGiveUpOnMissingEpisodesLongAfterTheSeasonEnded() {
        assertThat(SeasonProgress.of(table(aired = 3, lastAired = today.minusDays(91)), 2, listOf(file(1)), emptyList(), today).isGivenUp(today)).isTrue
        assertThat(SeasonProgress.of(table(aired = 3, lastAired = today.minusDays(60)), 2, listOf(file(1)), emptyList(), today).isGivenUp(today)).isFalse
        assertThat(SeasonProgress.of(table(aired = 3, upcoming = 1, lastAired = today.minusDays(91)), 2, listOf(file(1)), emptyList(), today).isGivenUp(today)).isFalse
    }
}
