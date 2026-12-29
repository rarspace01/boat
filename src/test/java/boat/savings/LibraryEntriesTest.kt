package boat.savings

import boat.library.CloudFileService.RemoteFile
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class LibraryEntriesTest {
    private val season = "Series-Shows/D/Dobi {tvdb-1}/Season 1"

    @Test
    fun `should group movies and seasons, the largest first`() {
        val entries = LibraryEntries.of(listOf(
            RemoteFile("Movies/A/Arapef (2009) {tmdb-5}.mkv", 30), RemoteFile("$season/Dobi - s01e02.mkv", 25), RemoteFile("$season/Dobi - s01e01.mkv", 20),
            RemoteFile("Series-Shows/D/Dobi {tvdb-1}/Season 2/Dobi - s02e01.mkv", 5),
        ))

        assertThat(entries.map { it.id }).containsExactly("series-tvdb-1-S1", "movie-tmdb-5", "series-tvdb-1-S2")
        assertThat(entries[0].sizeBytes).isEqualTo(45)
        assertThat(entries[0].videos.map { it.episodes }).containsExactly(listOf(1), listOf(2))
        assertThat(entries[1].title to entries[1].year).isEqualTo("Arapef" to 2009)
        assertThat(entries[1].mediaId).isEqualTo("{tmdb-5}")
    }

    @Test
    fun `should leave out what has no id, extras, subtitles and what is there twice`() {
        val entries = LibraryEntries.of(listOf(
            RemoteFile("Movies/O/Opave (2010).mkv", 30), RemoteFile("Movies/A/Arapef (2009) {tmdb-5}.srt", 1),
            RemoteFile("Movies/B/Bogabo (2015) {tmdb-6} 1080p.mkv", 30), RemoteFile("Movies/B/Bogabo (2015) {tmdb-6} 2160p.mkv", 60),
            RemoteFile("$season/Dobi - s01e01.mkv", 20), RemoteFile("$season/Dobi - s01e01.dup1.mkv", 10), RemoteFile("$season/Dobi - s01e02.mkv", 20),
        ))

        assertThat(entries.map { it.id }).containsExactly("series-tvdb-1-S1")
        assertThat(entries.single().videos.map { it.episodes }).containsExactly(listOf(2))
    }
}
