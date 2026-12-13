package boat.releases

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MagnetUrisTest {
    private val hash = "10e93389d579ba4538c68b8d297268a81620fae2"

    @Test
    fun shouldGetTheInfoHashInLowercase() {
        assertThat(MagnetUris.infoHash("magnet:?xt=urn:btih:${hash.uppercase()}&dn=Some.Movie")).isEqualTo(hash)
        assertThat(MagnetUris.infoHash("https://example.com/movie.mkv")).isNull()
        assertThat(MagnetUris.infoHash("magnet:?xt=urn:btih:&dn=Some.Movie")).isNull()
    }

    @Test
    fun shouldGetNameFromUriIfDnIsInTheMiddle() {
        assertThat(MagnetUris.displayName("magnet:?xt=urn:btih:$hash&dn=Some.Movie.2020&tr=udp%3A%2F%2Ftracker.org%3A6969")).isEqualTo("Some.Movie.2020")
    }

    @Test
    fun shouldGetNameFromUriIfDnIsTheLastParameter() {
        assertThat(MagnetUris.displayName("magnet:?xt=urn:btih:$hash&tr=udp%3A%2F%2Ftracker.org%3A6969&dn=Some.Movie.2020")).isEqualTo("Some.Movie.2020")
    }

    @Test
    fun shouldGetNameFromUriIfDnIsTheFirstParameter() {
        assertThat(MagnetUris.displayName("magnet:?dn=Some.Movie.2020&xt=urn:btih:$hash")).isEqualTo("Some.Movie.2020")
    }

    @Test
    fun shouldNotGetNameFromUriWithoutDn() {
        assertThat(MagnetUris.displayName("magnet:?xt=urn:btih:$hash&tr=udp%3A%2F%2Ftracker.org%3A6969")).isNull()
    }

    @Test
    fun shouldNotGetNameFromUriWithEmptyDn() {
        assertThat(MagnetUris.displayName("magnet:?xt=urn:btih:$hash&dn=&tr=udp%3A%2F%2Ftracker.org%3A6969")).isNull()
    }

    @Test
    fun shouldNotMistakeOtherParametersEndingWithDnAsName() {
        assertThat(MagnetUris.displayName("magnet:?xt=urn:btih:$hash&xdn=wrong")).isNull()
    }

    @Test
    fun shouldGiveAHashInBase32AsHex() {
        val hex = "c12fe1c06bba254a9dc9f519b335aa7c1367a88a"

        assertThat(MagnetUris.infoHash("magnet:?xt=urn:btih:YEX6DQDLXISUVHOJ6UM3GNNKPQJWPKEK&dn=Kapodo")).isEqualTo(hex)
        assertThat(MagnetUris.infoHash("magnet:?xt=urn:btih:yex6dqdlxisuvhoj6um3gnnkpqjwpkek")).isEqualTo(hex)
        assertThat(MagnetUris.infoHash("magnet:?xt=urn:btih:${hex.uppercase()}")).isEqualTo(hex)
    }
}
