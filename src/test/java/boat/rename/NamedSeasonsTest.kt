package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class NamedSeasonsTest {

    // the database names the seasons in the original language, with the part in latin letters
    private val parts = mapOf(1 to "ボガボ三世 PART1", 2 to "ボガボ三世 PART2", 3 to "ボガボ三世 PARTⅢ", 4 to "ボガボ三世 PART4")
    private val gigs = mapOf(
        1 to "攻殻 NUK DOBI GOFE", 2 to "攻殻 N.D.G. 2nd GIG BOGABO \"NUK DOBI GOFE\"", 3 to "攻殻 NDG_2045", 4 to "攻殻 NDG_2045 (2022)",
    )

    @Test
    fun `should find the season named by a part in the title`() {
        assertThat(NamedSeasons.seasonOf("Bogabo III Part II", listOf("Bogabo III"), parts)).isEqualTo(2)
        assertThat(NamedSeasons.seasonOf("Bogabo III Part 3", listOf("Bogabo III"), parts)).isEqualTo(3)
        assertThat(NamedSeasons.seasonOf("Bogabo Nuk Dobi Gofe NDG 2nd GIG", listOf("Bogabo: Nuk Dobi Gofe"), gigs)).isEqualTo(2)
        assertThat(NamedSeasons.seasonOf("Bogabo NDG 2045", listOf("Bogabo: Nuk Dobi Gofe"), gigs)).isNull() // seasons 3 and 4
        assertThat(NamedSeasons.seasonOf("Dobi III", listOf("Dobi"), mapOf(1 to "ドビ", 2 to "ドビII", 3 to "ドビIII"))).isEqualTo(3)
    }

    @Test
    fun `should find no season for a name of the show or words no season has`() {
        assertThat(NamedSeasons.seasonOf("Bogabo III", listOf("Bogabo III"), parts)).isNull()
        assertThat(NamedSeasons.seasonOf("Bogabo the Third", listOf("Bogabo III"), parts)).isNull()
        assertThat(NamedSeasons.seasonOf("Bogabo III - Nuk Dobi", listOf("Bogabo III"), parts)).isNull()
        assertThat(NamedSeasons.seasonOf("Bogabo Nuk Dobi Gofe", listOf("Bogabo: Nuk Dobi Gofe"), gigs)).isNull()
        assertThat(NamedSeasons.seasonOf("Hrefib MD", listOf("Hrefib"), mapOf(1 to "Season 1", 2 to "Season 2"))).isNull()
        assertThat(NamedSeasons.seasonOf("Bogabo III Part II", listOf("Bogabo III"), mapOf(1 to "Part 2"))).isNull()
    }

    @Test
    fun `should read numerals, initials and other scripts as words`() {
        assertThat(NamedSeasons.words("ボガボ三世 PARTⅢ")).containsExactly("ボガボ三世", "part", "3")
        assertThat(NamedSeasons.words("N.D.G. 2nd GIG")).containsExactly("ndg", "2", "gig")
        assertThat(NamedSeasons.words("Bogabo the Third")).containsExactly("bogabo", "3")
        assertThat(NamedSeasons.words("Pokémon x Dobi")).containsExactly("pokémon", "x", "dobi")
    }
}
