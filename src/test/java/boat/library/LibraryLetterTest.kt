package boat.library

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class LibraryLetterTest {

    @Test
    fun shouldDeductFirstLetter() {
        assertThat(LibraryLayout.letterOf("ivakisaka")).isEqualTo("I")
        assertThat(LibraryLayout.letterOf("Ivakisaka.2010.1080p")).isEqualTo("I")
    }

    @Test
    fun shouldIgnoreArticles() {
        assertThat(LibraryLayout.letterOf("The Dobi Kafide")).isEqualTo("D")
        assertThat(LibraryLayout.letterOf("the.matrix")).isEqualTo("M")
        assertThat(LibraryLayout.letterOf("A Bociborop Mifi")).isEqualTo("B")
        assertThat(LibraryLayout.letterOf("An Akegalez Wdofupin")).isEqualTo("A")
        assertThat(LibraryLayout.letterOf("Das Bibo")).isEqualTo("B")
    }

    @Test
    fun shouldNotRemoveArticleLikeWordStarts() {
        assertThat(LibraryLayout.letterOf("Topumu of Ecadubidig")).isEqualTo("T")
        assertThat(LibraryLayout.letterOf("Amemunaro")).isEqualTo("A")
    }

    @Test
    fun shouldMapDigitsToNumberFolder() {
        assertThat(LibraryLayout.letterOf("300 Rise of an Empire")).isEqualTo("0-9")
        assertThat(LibraryLayout.letterOf("12 Monkeys")).isEqualTo("0-9")
    }

    @Test
    fun shouldTakeNameInFrontOfYear() {
        assertThat(LibraryLayout.letterOf("Movie 2012")).isEqualTo("M")
    }

    @Test
    fun shouldMapUmlautsAndSpecialCharacters() {
        assertThat(LibraryLayout.letterOf("Ärger")).isEqualTo("A")
        assertThat(LibraryLayout.letterOf("Ödland")).isEqualTo("O")
        assertThat(LibraryLayout.letterOf("Über den Wtozen")).isEqualTo("U")
        assertThat(LibraryLayout.letterOf("über")).isEqualTo("U")
        assertThat(LibraryLayout.letterOf("\"Quoted\"")).isEqualTo("Q")
        assertThat(LibraryLayout.letterOf("#hashtag")).isEqualTo("?")
    }

    @Test
    fun shouldHandleEmptyName() {
        assertThat(LibraryLayout.letterOf("")).isEqualTo("")
        assertThat(LibraryLayout.letterOf("   ")).isEqualTo("")
    }

    @Test
    fun shouldUseNumberFolderForTitlesStartingWithAYear() {
        assertThat(LibraryLayout.letterOf("2001 A Sebaz Ocumaze")).isEqualTo("0-9")
        assertThat(LibraryLayout.letterOf("1917")).isEqualTo("0-9")
        assertThat(LibraryLayout.letterOf("Bubes Rutepe 2049")).isEqualTo("B")
    }

    @Test
    fun shouldIgnoreLeadingPunctuationAndFoldLigatures() {
        assertThat(LibraryLayout.letterOf("¡Three Amigos! (1986)")).isEqualTo("T")
        assertThat(LibraryLayout.letterOf("Æon Flux (2005)")).isEqualTo("A")
        assertThat(LibraryLayout.letterOf("École (2010)")).isEqualTo("E")
    }
}
