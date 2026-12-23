package boat.rename

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.charset.Charset

class SubtitleLanguageDetectorTest {

    companion object {
        const val ENGLISH = "Where have you been all night?|I was at the harbour, and the boat was gone.|Do you know who took it?|No, but we can ask " +
                "the old man in the house over there.|He's not going to tell you.|Then what do you want me to do?|Just wait here, I'll be back in an hour.|" +
                "This is a bad idea.|It's the only one we have.|Don't touch that!|Why not? Is it broken?|My father gave it to me when I was a child."
        const val GERMAN = "Wo bist du die ganze Nacht gewesen?|Ich war am Hafen, und das Boot war weg.|Weißt du, wer es genommen hat?|Nein, aber wir können " +
                "den alten Mann in dem Haus da drüben fragen.|Er wird es dir nicht sagen.|Was soll ich dann tun?|Warte einfach hier, ich bin in einer Stunde zurück.|" +
                "Das ist eine schlechte Idee.|Es ist die einzige, die wir haben.|Fass das nicht an!|Warum nicht? Ist es kaputt?|Mein Vater hat es mir geschenkt."
        private const val FRENCH = "Où est-ce que tu étais toute la nuit ?|J'étais au port, et le bateau n'était plus là.|Tu sais qui l'a pris ?|Non, mais on peut " +
                "demander au vieil homme dans la maison là-bas.|Il ne va pas te le dire.|Alors qu'est-ce que je dois faire ?|Attends ici, je reviens dans une heure.|" +
                "C'est une mauvaise idée.|C'est la seule que nous avons.|Ne touche pas à ça !|Pourquoi pas ? Il est cassé ?|Mon père me l'a donné pour mes dix ans."
        private const val SPANISH = "¿Dónde has estado toda la noche?|Estaba en el puerto, y el barco no estaba.|¿Sabes quién se lo llevó?|No, pero podemos " +
                "preguntar al viejo de la casa de enfrente.|No te lo va a decir.|¿Entonces qué quieres que haga?|Espera aquí, vuelvo en una hora.|" +
                "Es una mala idea.|Es la única que tenemos.|¡No toques eso!|¿Por qué no? ¿Está roto?|Mi padre me lo dio cuando era un niño."
        private const val ITALIAN = "Dove sei stato tutta la notte?|Ero al porto, e la barca non c'era più.|Sai chi l'ha presa?|No, ma possiamo " +
                "chiedere al vecchio della casa di fronte.|Non te lo dirà mai.|Allora cosa vuoi che faccia?|Aspetta qui, torno tra un'ora.|" +
                "È una pessima idea.|È la sola che abbiamo.|Non toccare questo!|Perché no? Si è rotto?|Mio padre me lo ha dato per il mio compleanno."
        private const val PORTUGUESE = "Onde você esteve a noite toda?|Eu estava no porto, e o barco não estava mais lá.|Você sabe quem o levou?|Não, mas podemos " +
                "perguntar ao velho da casa em frente.|Ele não vai te dizer.|Então o que você quer que eu faça?|Espere aqui, eu volto em uma hora.|" +
                "É uma péssima ideia.|É a única que temos.|Não toque nisso!|Por que não? Está quebrado?|Meu pai me deu isso quando eu era um menino."
        private const val DUTCH = "Waar ben je de hele nacht geweest?|Ik was in de haven, en de boot was weg.|Weet je wie hem heeft meegenomen?|Nee, maar we kunnen " +
                "het de oude man in dat huis daar vragen.|Hij gaat het je niet vertellen.|Wat wil je dan dat ik doe?|Wacht hier, ik ben over een uur terug.|" +
                "Dat is een slecht idee.|Het is het enige dat we hebben.|Blijf daar van af!|Waarom niet? Is het kapot?|Mijn vader heeft het aan mij gegeven."
        private const val DANISH = "Hvor har du været hele natten?|Jeg var på havnen, og båden var væk.|Ved du, hvem der har taget den?|Nej, men vi kan " +
                "spørge den gamle mand i huset derovre.|Han siger det ikke til dig.|Hvad vil du så have mig til at gøre?|Bare vent her, jeg er tilbage om en time.|" +
                "Det er en dårlig idé.|Det er den eneste, vi har.|Rør ikke ved det!|Hvorfor ikke? Er den i stykker?|Min far gav mig den, da jeg var barn."
        private const val SWEDISH = "Var har du varit hela natten?|Jag var i hamnen, och båten var borta.|Vet du vem som tog den?|Nej, men vi kan " +
                "fråga den gamle mannen i huset där borta.|Han kommer inte att säga det till dig.|Vad vill du att jag ska göra då?|Vänta här, jag är tillbaka om en timme.|" +
                "Det är en dålig idé.|Det är den enda vi har.|Rör inte den!|Varför inte? Är den trasig?|Min far gav den till mig när jag var barn."
        private const val ROMANIAN = "Unde ai fost toată noaptea?|Eram în port, și barca nu mai era acolo.|Știi cine a luat-o?|Nu, dar putem să-l " +
                "întrebăm pe bătrânul din casa de vizavi.|Nu o să-ți spună.|Atunci ce vrei să fac?|Așteaptă aici, mă întorc într-o oră.|" +
                "E o idee proastă.|E singura pe care o avem.|Nu atinge asta!|De ce nu? E stricată?|Tatăl meu mi-a dat-o când eram copil."

        private const val NORWEGIAN = "Hvor har du vært hele natten?|Jeg var på havnen, og båten var borte.|Vet du hvem som tok den?|Nei, men vi kan " +
                "spørre den gamle mannen i huset der borte.|Han kommer ikke til å si det til deg.|Hva vil du at jeg skal gjøre da?|Bare vent her."
        private const val TAGALOG_AND_ENGLISH = "Saan ka ba galing kagabi?|Sa daungan lang ako, wala na yung bangka.|Alam mo ba kung sino ang kumuha?|" +
                "Hindi, pero we can ask the old man sa bahay na yun.|Hindi niya sasabihin sa iyo.|So ano ang gusto mo na gawin ko?|Dito ka lang."
        private const val RUSSIAN = "Где ты был всю ночь?|Я был в порту, а лодки там уже не было.|Ты знаешь, кто её взял?|Нет, но мы можем спросить старика из " +
                "того дома.|Он тебе не скажет.|Тогда что мне делать?|Просто подожди здесь, я вернусь через час."
        const val JAPANESE = "昨夜はどこにいたの？|港にいたんだけど、船がなくなっていた。|誰が持っていったか知ってる？|いや、でもあの家のおじいさんに聞いてみよう。|" +
                "彼は教えてくれないよ。|じゃあ、どうすればいいの？|ここで待っていて、一時間で戻るから。|それは悪い考えだ。"
        const val KOREAN = "어젯밤에 어디 있었어?|항구에 있었는데 배가 없어졌어.|누가 가져갔는지 알아?|아니, 하지만 저 집에 있는 할아버지에게 물어보자.|" +
                "그는 말해 주지 않을 거야.|그럼 나는 어떻게 해야 하지?|여기서 기다려, 한 시간 안에 돌아올게.|그건 나쁜 생각이야."
        const val CHINESE = "你昨天晚上在哪里？|我在港口，可是船不见了。|你知道是谁拿走的吗？|不知道，但是我们可以问那个房子里的老人。|" +
                "他不会告诉你的。|那你要我做什么？|在这里等着，我一个小时就回来。|这是个坏主意。"
        private const val TRADITIONAL_CHINESE = "你昨天晚上在哪裡？|我在港口，可是船不見了。|你知道是誰拿走的嗎？|不知道，但是我們可以問那個房子裡的老人。|" +
                "他不會告訴你的。|那你要我做什麼？|在這裡等著，我一個小時就回來。|這是個壞主意。"
        /** Short like a forced subtitle, mostly words of everyday speech. */
        private const val SHORT_ENGLISH = "Get out of there, right now!|Oh, I know.|Just look at all this.|If we can get up here, so can they.|Yeah, well, one more like that."

        /** The [lines], separated by "|", as an srt file. */
        fun srt(lines: String): String = lines.split('|').mapIndexed { index, line ->
            "${index + 1}\r\n00:00:%02d,000 --> 00:00:%02d,900\r\n<i>$line</i>\r\n".format(index, index)
        }.joinToString("\r\n")
    }

    @Test
    fun shouldTellTheLanguageOfTheText() {
        for ((language, lines) in mapOf(
            "en" to ENGLISH, "de" to GERMAN, "fr" to FRENCH, "es" to SPANISH, "it" to ITALIAN, "pt" to PORTUGUESE, "nl" to DUTCH, "ja" to JAPANESE,
            "ko" to KOREAN, "zh" to CHINESE,
        )) {
            assertThat(SubtitleLanguageDetector.languageOf(srt(lines))).describedAs(language).isEqualTo(language)
        }
    }

    @Test
    fun shouldTellTheLanguageOfAShortSubtitle() {
        assertThat(SubtitleLanguageDetector.languageOf(srt(SHORT_ENGLISH))).isEqualTo("en")
    }

    @Test
    fun shouldNotGuessAnotherLanguageABilingualOrAShortText() {
        for (lines in listOf(DANISH, SWEDISH, NORWEGIAN, ROMANIAN, TAGALOG_AND_ENGLISH, "$ENGLISH|$GERMAN", "$ENGLISH|$CHINESE", "$JAPANESE|$CHINESE",
            "$KOREAN|$JAPANESE", RUSSIAN, "ありがとう。", "Where are you?|I'm here.", "")) {
            assertThat(SubtitleLanguageDetector.languageOf(srt(lines))).describedAs(lines).isNull()
        }
    }

    @Test
    fun shouldReadTheUsualCharsets(@TempDir folder: File) {
        for (charset in listOf("UTF-8", "windows-1252", "UTF-16")) {
            val file = File(folder, "$charset.srt").apply { writeText(srt(PORTUGUESE), Charset.forName(charset)) }
            assertThat(SubtitleLanguageDetector.detect(file)).describedAs(charset).isEqualTo("pt")
        }
        // longer than what is read
        val long = File(folder, "long.srt").apply { writeText(srt(List(300) { FRENCH }.joinToString("|"))) }
        assertThat(long.length()).isGreaterThan(SubtitleLanguageDetector.MAX_BYTES.toLong())
        assertThat(SubtitleLanguageDetector.detect(long)).isEqualTo("fr")
    }

    @Test
    fun shouldReadTheOldCharsetsOfEastAsia(@TempDir folder: File) {
        for ((charset, language, lines) in listOf(
            Triple("GB18030", "zh", CHINESE), Triple("Big5", "zh", TRADITIONAL_CHINESE), Triple("Shift_JIS", "ja", JAPANESE),
            Triple("EUC-JP", "ja", JAPANESE), Triple("EUC-KR", "ko", KOREAN),
        )) {
            val file = File(folder, "$charset.srt").apply { writeText(srt(lines), Charset.forName(charset)) }
            assertThat(SubtitleLanguageDetector.detect(file)).describedAs(charset).isEqualTo(language)
            // cut off within a character or not
            for (more in listOf("", "a")) {
                file.writeText(more + srt(List(400) { lines }.joinToString("|")), Charset.forName(charset))
                assertThat(SubtitleLanguageDetector.detect(file)).describedAs("long $charset").isEqualTo(language)
            }
        }
    }

    @Test
    fun shouldNotGuessAnotherScriptInItsOldCharset(@TempDir folder: File) {
        val file = File(folder, "russian.srt").apply { writeText(srt(RUSSIAN), Charset.forName("windows-1251")) }
        assertThat(SubtitleLanguageDetector.detect(file)).isNull()
    }

    @Test
    fun shouldOnlyReadSrtFiles(@TempDir folder: File) {
        assertThat(SubtitleLanguageDetector.detect(File(folder, "a.sub").apply { writeText(srt(ENGLISH)) })).isNull()
        assertThat(SubtitleLanguageDetector.detect(File(folder, "gone.srt"))).isNull()
    }
}
