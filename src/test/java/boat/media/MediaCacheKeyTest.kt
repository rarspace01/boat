package boat.media

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class MediaCacheKeyTest {

    @Test
    fun shouldWriteTheKeysLikeTheCacheFileHasThem() {
        assertThat(MediaCacheKey.Search("Daca").text).isEqualTo("search:Daca")
        assertThat(MediaCacheKey.SearchWithYear("Daca", 2021).text).isEqualTo("search:Daca:2021")
        assertThat(MediaCacheKey.SearchWithType("Daca", MediaType.Movie).text).isEqualTo("search:Daca:Movie")
        assertThat(MediaCacheKey.SearchWithType("Daca", null).text).isEqualTo("search:Daca:null")
        assertThat(MediaCacheKey.YearSearch("Daca", 2021, MediaType.Series).text).isEqualTo("yearSearch:Daca:2021:Series")
        assertThat(MediaCacheKey.RemoteId("{tmdb-1}").text).isEqualTo("id:{tmdb-1}")
    }

    @Test
    fun shouldReadEveryKeyItWrites() {
        listOf(
            MediaCacheKey.Search("Daca"), MediaCacheKey.SearchWithYear("Daca", 2021), MediaCacheKey.SearchWithType("Daca", MediaType.Series),
            MediaCacheKey.SearchWithType("Daca", null), MediaCacheKey.YearSearch("Daca", 2021, null), MediaCacheKey.RemoteId("{tvdb-2}"),
        ).forEach { key ->
            val parsed = MediaCacheKey.parse(key.text)
            assertThat(parsed).isEqualTo(key)
            assertThat(parsed!!::class).isEqualTo(key::class)
        }
    }

    @Test
    fun shouldReadAColonOfTheTitleAsPartOfIt() {
        val key = MediaCacheKey.parse("search:Mikizac: Fuvavod")

        assertThat(key).isInstanceOf(MediaCacheKey.Search::class.java)
        assertThat((key as MediaCacheKey.Search).name).isEqualTo("Mikizac: Fuvavod")
        // a word after the last colon which is no media type is part of the title as well
        assertThat((MediaCacheKey.parse("search:Ivakisaka:Origins") as MediaCacheKey.Search).name).isEqualTo("Ivakisaka:Origins")
    }

    @Test
    fun shouldSkipKeysItDoesNotKnow() {
        assertThat(MediaCacheKey.parse("other:Daca")).isNull()
        assertThat(MediaCacheKey.parse("yearSearch:Daca:2021:Book")).isNull()
    }
}
