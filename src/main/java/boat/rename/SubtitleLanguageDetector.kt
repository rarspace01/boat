package boat.rename

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset

/**
 * Tells the language of an srt file by its text, for those which don't have it in their name. It counts the most
 * common words of a few languages, Japanese, Korean and Chinese are told by their script; a text which is too short, in
 * another language or in two of them stays unknown.
 */
object SubtitleLanguageDetector {

    /** Enough for some hundred lines, the library may be a mount which loads what is read. */
    const val MAX_BYTES = 64 * 1024

    /** Forced subtitles are short, but a few words tell nothing. */
    private const val MIN_WORDS = 20

    /** The common words are a third or more of a dialogue; related languages which aren't known here stay below. */
    private const val MIN_SHARE = 0.2

    /** How many times more common words the language needs than the second best. */
    private const val MIN_LEAD = 1.5

    private val commonWords: Map<String, Set<String>> = mapOf(
        "en" to ("the you and to i a it is of that what we he she this my your are have was not be for with do they don't know all just but oh there " +
                "like get here right out can up well about if one now yeah me on at so re ll"),
        "de" to ("ich du sie das die der ist nicht und es wir ein eine was er mir mich zu den mit wie auf ja sind habe dich dir hier war von dass " +
                "für aber haben hat wenn sich einen als dem bin ihr uns nur kann meine noch nein mein"),
        "fr" to ("je tu vous est pas le la les de et que il elle nous un une ce ça des en pour dans qui mais moi suis sont avec à c j ai qu mon du " +
                "plus était au tout y bien fait sur être"),
        "es" to ("que no de la el y es en lo un una por qué me se los te con para mi está pero su eres las muy tengo aquí sí bien eso más como del " +
                "yo así todo ya esto cuando ahora hay cómo"),
        "it" to ("che non di il la è e un una per mi ti sono ho lo si con ma cosa hai questo come sei gli della io del qui più sì mio perché così " +
                "mai bene essere ora quando"),
        "pt" to ("que não de o a é e um uma eu você para com os isso mas está do da em por meu ele se foi no muito vou como mais bem ela minha só " +
                "quando tudo aqui sim fazer tem porque estava estou agora"),
        "nl" to ("ik je het de is een en niet dat van we wat hij ze zijn op te voor met maar heb deze er naar mijn jij hebben ben dit aan zo geen " +
                "dan kan hem nog nu moet bij weet hier uit goed nee"),
    ).mapValues { (_, words) -> words.split(' ').toSet() }

    /** Fewer characters of the East Asian scripts tell nothing, a word has about two. */
    private const val MIN_SCRIPT_CHARACTERS = 30

    /** The share of the letters which has to be East Asian, the rest are names; a bilingual subtitle is below. */
    private const val MIN_SCRIPT_SHARE = 0.8

    /** From this share on a text isn't only in a language with Latin letters. */
    private const val MAX_FOREIGN_SHARE = 0.1

    /** More than half of a Japanese dialogue is kana. */
    private const val MIN_KANA_SHARE = 0.4

    /** Few Japanese lines are without any kana, more of them are Chinese. */
    private const val MAX_LINES_WITHOUT_KANA_SHARE = 0.15

    /** The share of a single script in a text of another one, e.g. a name or a sign. */
    private const val MAX_STRAY_SHARE = 0.05

    /**
     * The charsets older subtitles are in. They decode the text of each other (and Cyrillic) without an error, but to
     * rare characters, so the most common ones of the language have to be there.
     */
    private class OldCharset(val charset: String, val language: String, val commonCharacters: String)

    private val oldCharsets = listOf(
        OldCharset("GB18030", "zh", "的是不我了你在他这有们那么来个人一好说到要就会吗"),
        OldCharset("Big5-HKSCS", "zh", "的是不我了你在他這有們那麼來個人一好說到要就會嗎"),
        OldCharset("windows-31j", "ja", "のはいたにてとでしなかをがるっんもだらよ"),
        OldCharset("EUC-JP", "ja", "のはいたにてとでしなかをがるっんもだらよ"),
        OldCharset("x-windows-949", "ko", "이다는을가어지에고나아니그내거하도자야리"),
    )

    private const val MIN_COMMON_CHARACTERS_SHARE = 0.15

    private val tagPattern = "<[^>]*>|\\{[^}]*}".toRegex()
    private val wordPattern = "\\p{L}+(?:'t)?".toRegex()

    /** The two letter code of the language of [file], null if it is no srt, can't be read or isn't clear. */
    fun detect(file: File): String? {
        if (!file.extension.equals("srt", ignoreCase = true) || !file.isFile) return null
        return try {
            val bytes = file.inputStream().use { it.readNBytes(MAX_BYTES) }
            val unicode = decodeUnicode(bytes)
            // what isn't Unicode is most likely in the old Windows charset
            if (unicode != null) languageOf(unicode) else languageOfOldCharset(bytes) ?: languageOf(String(bytes, charset("windows-1252")))
        } catch (_: IOException) {
            null
        }
    }

    internal fun languageOf(text: String): String? {
        val lines = text.lineSequence().filterNot { "-->" in it }.map { it.replace(tagPattern, " ") }.toList()
        val scripts = Scripts(lines)
        if (scripts.eastAsianShare > MAX_FOREIGN_SHARE) return scripts.language()
        val words = lines.flatMap { line -> wordPattern.findAll(line.replace('’', '\'').lowercase()).map { it.value } }
        if (words.size < MIN_WORDS) return null
        val (best, second) = commonWords.map { (language, common) -> language to words.count { it in common } }.sortedByDescending { it.second }
        return best.first.takeIf { best.second >= words.size * MIN_SHARE && best.second >= second.second * MIN_LEAD }
    }

    /** How many letters of the [lines] are in which script. */
    private class Scripts(lines: List<String>) {
        private var hangul = 0
        private var kana = 0
        private var han = 0
        private var hanWithoutKana = 0
        private var others = 0

        init {
            for (line in lines) count(line)
        }

        private fun count(line: String) {
            val kanaBefore = kana
            val hanBefore = han
            line.codePoints().filter(Character::isLetter).forEach {
                when (Character.UnicodeScript.of(it)) {
                    Character.UnicodeScript.HANGUL -> hangul++
                    Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
                    Character.UnicodeScript.HAN -> han++
                    // the long vowel mark of the kana
                    Character.UnicodeScript.COMMON -> {}
                    else -> others++
                }
            }
            if (kana == kanaBefore) hanWithoutKana += han - hanBefore
        }

        private val eastAsian = hangul + kana + han

        val eastAsianShare: Double = if (eastAsian == 0) 0.0 else eastAsian.toDouble() / (eastAsian + others)

        fun language(): String? {
            if (eastAsian < MIN_SCRIPT_CHARACTERS || eastAsianShare < MIN_SCRIPT_SHARE) return null
            fun isStray(count: Int) = count <= eastAsian * MAX_STRAY_SHARE
            return when {
                isStray(kana) && isStray(han) -> "ko"
                !isStray(hangul) -> null
                kana >= eastAsian * MIN_KANA_SHARE && hanWithoutKana <= eastAsian * MAX_LINES_WITHOUT_KANA_SHARE -> "ja"
                isStray(kana) -> "zh"
                else -> null
            }
        }
    }

    /** The language of a text in one of the [oldCharsets], null if it is in none of them. */
    private fun languageOfOldCharset(bytes: ByteArray): String? = oldCharsets.mapNotNull { old ->
        val text = decodeStrictly(bytes, old.charset)?.takeIf { languageOf(it) == old.language } ?: return@mapNotNull null
        val characters = text.filter { it.isLetter() && it.code > 0x7F }
        val share = characters.count { it in old.commonCharacters }.toDouble() / characters.length
        old.language to share
    }.filter { it.second >= MIN_COMMON_CHARACTERS_SHARE }.maxByOrNull { it.second }?.first

    /** Null if the [bytes] aren't in the [charset]; the last character may be cut off. */
    private fun decodeStrictly(bytes: ByteArray, charset: String): String? {
        if (!Charset.isSupported(charset)) return null
        val decoder = Charset.forName(charset).newDecoder()
        val text = CharBuffer.allocate((bytes.size * decoder.maxCharsPerByte()).toInt() + 1)
        if (decoder.decode(ByteBuffer.wrap(bytes), text, false).isError) return null
        return text.flip().toString()
    }

    /** Null if the [bytes] are neither UTF-16 nor UTF-8. */
    private fun decodeUnicode(bytes: ByteArray): String? {
        fun startsWith(first: Int, second: Int) = bytes.size >= 2 && bytes[0] == first.toByte() && bytes[1] == second.toByte()
        if (startsWith(0xFF, 0xFE) || startsWith(0xFE, 0xFF)) return String(bytes, Charsets.UTF_16)
        // the last character may be cut off, anywhere else it isn't UTF-8
        return String(bytes, Charsets.UTF_8).takeUnless { '\uFFFD' in it.dropLast(3) }
    }
}
