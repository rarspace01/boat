package boat.rename

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.text.Normalizer

/**
 * Tells the language of an srt file by its text, for those which don't have it in their name. It counts the most
 * common words of the languages ([SubtitleWords]); Japanese, Korean, Chinese and those which have a script of their own,
 * like Thai, are told by it. A text which is too short, in another language or in two of them stays unknown.
 */
object SubtitleLanguageDetector {

    /** Enough for some hundred lines, the library may be a mount which loads what is read. */
    const val MAX_BYTES = 64 * 1024

    /** Forced subtitles are short, but a few words tell nothing. */
    private const val MIN_WORDS = 20

    /** The common words are a third or more of a dialogue; related languages which aren't known here stay below. */
    private const val MIN_SHARE = 0.2

    /**
     * How many times more common words the language needs than any other one, without those both have: Danish and
     * Norwegian share most of them.
     */
    private const val MIN_LEAD = 1.5

    /** So many words which the other language doesn't have are needed, fewer are names or a quote. */
    private const val MIN_OWN_WORDS = 3

    /** The scripts which only one language is written in, at least only one with subtitles. */
    private val ownScripts = mapOf(
        Character.UnicodeScript.THAI to "th", Character.UnicodeScript.TAMIL to "ta", Character.UnicodeScript.TELUGU to "te",
        Character.UnicodeScript.KANNADA to "kn", Character.UnicodeScript.MALAYALAM to "ml", Character.UnicodeScript.TIBETAN to "bo",
    )

    /** Fewer characters of a script tell nothing, a word has about two in East Asia. */
    private const val MIN_SCRIPT_CHARACTERS = 30

    /** The share of the letters which has to be in the script, the rest are names; a bilingual subtitle is below. */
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
     * rare characters, so the most common ones of the language have to be there. An alphabet has fewer characters, most
     * of a text are common ones.
     */
    private class OldCharset(val charset: String, val language: String, val commonCharacters: String, val minShare: Double = 0.15)

    private val oldCharsets = listOf(
        OldCharset("GB18030", "zh", "的是不我了你在他这有们那么来个人一好说到要就会吗"),
        OldCharset("Big5-HKSCS", "zh", "的是不我了你在他這有們那麼來個人一好說到要就會嗎"),
        OldCharset("windows-31j", "ja", "のはいたにてとでしなかをがるっんもだらよ"),
        OldCharset("EUC-JP", "ja", "のはいたにてとでしなかをがるっんもだらよ"),
        OldCharset("x-windows-949", "ko", "이다는을가어지에고나아니그내거하도자야리"),
        OldCharset("x-windows-874", "th", "านรอกงยมลวดทสตะปบคหจพ", minShare = 0.5),
    )

    /** The old Windows charsets and the languages written in them, the other ones are in [WESTERN_CHARSET]. */
    private val alphabetCharsets = mapOf(
        "windows-1250" to setOf("pl", "cs", "hu", "ro", "bs", "sr"),
        "windows-1251" to setOf("ru", "uk", "mk", "sr"),
        "windows-1253" to setOf("el"),
        "windows-1254" to setOf("tr"),
        "windows-1255" to setOf("he"),
        "windows-1256" to setOf("ar", "fa"),
        "windows-1257" to setOf("lv", "et"),
    )

    private const val WESTERN_CHARSET = "windows-1252"

    private val tagPattern = "<[^>]*>|\\{[^}]*}".toRegex()
    private val wordPattern = "[\\p{L}\\p{M}]+(?:'t)?".toRegex()

    /** The two letter code of the language of [file], null if it is no srt, can't be read or isn't clear. */
    fun detect(file: File): String? {
        if (!file.extension.equals("srt", ignoreCase = true) || !file.isFile) return null
        return try {
            val bytes = file.inputStream().use { it.readNBytes(MAX_BYTES) }
            val unicode = decodeUnicode(bytes)
            // what isn't Unicode is most likely in an old Windows charset
            if (unicode != null) languageOf(unicode) else languageOfOldCharset(bytes) ?: languageOfAlphabetCharset(bytes)
        } catch (_: IOException) {
            null
        }
    }

    internal fun languageOf(text: String): String? = guess(text)?.language

    /** The [share] are the common words of the language, or 1 if the script tells it. */
    private class Guess(val language: String, val share: Double)

    private fun guess(text: String): Guess? {
        // accents may be characters of their own
        val lines = Normalizer.normalize(text, Normalizer.Form.NFC).lineSequence().filterNot { "-->" in it }.map { it.replace(tagPattern, " ") }.toList()
        val scripts = Scripts(lines)
        if (scripts.share > MAX_FOREIGN_SHARE) return scripts.language()?.let { Guess(it, 1.0) }
        if (scripts.isMixed) return null
        val words = lines.flatMap { line -> wordPattern.findAll(lowercase(line)).map { it.value } }
        if (words.size < MIN_WORDS) return null
        val counts = words.groupingBy { it }.eachCount()
        val found = SubtitleWords.byLanguage.mapValues { (_, common) -> common.filter { it in counts } }
        val hits = found.mapValues { (_, common) -> common.sumOf(counts::getValue) }
        val best = hits.maxBy { it.value }
        val share = best.value.toDouble() / words.size
        if (best.key in SubtitleWords.neighbours || share < MIN_SHARE) return null
        // how many words are common in the language, but not in the other one
        fun ownWords(language: String, other: String) =
            found.getValue(language).filterNot { it in SubtitleWords.byLanguage.getValue(other) }.sumOf(counts::getValue)
        val isClear = hits.keys.all { other ->
            other == best.key || ownWords(best.key, other) >= maxOf(MIN_OWN_WORDS.toDouble(), ownWords(other, best.key) * MIN_LEAD)
        }
        return if (isClear) Guess(best.key, share) else null
    }

    /** The Turkish İ becomes an i with a second dot, which is a character of its own. */
    private fun lowercase(line: String) = line.replace('’', '\'').lowercase().replace("i\u0307", "i")

    /** How many letters of the [lines] are in which script. */
    private class Scripts(lines: List<String>) {
        private var hangul = 0
        private var kana = 0
        private var han = 0
        private var hanWithoutKana = 0
        private val alphabets = mutableMapOf<Character.UnicodeScript, Int>()
        private val own = mutableMapOf<String, Int>()

        init {
            for (line in lines) count(line)
        }

        private fun count(line: String) {
            val kanaBefore = kana
            val hanBefore = han
            line.codePoints().filter(Character::isLetter).forEach {
                when (val script = Character.UnicodeScript.of(it)) {
                    Character.UnicodeScript.HANGUL -> hangul++
                    Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
                    Character.UnicodeScript.HAN -> han++
                    // the long vowel mark of the kana
                    Character.UnicodeScript.COMMON -> {}
                    else -> ownScripts[script]?.let { language -> own.merge(language, 1, Int::plus) } ?: alphabets.merge(script, 1, Int::plus)
                }
            }
            if (kana == kanaBefore) hanWithoutKana += han - hanBefore
        }

        private val known = hangul + kana + han + own.values.sum()
        private val others = alphabets.values.sum()

        /** The share of the letters in the scripts which tell a language. */
        val share: Double = if (known == 0) 0.0 else known.toDouble() / (known + others)

        /** True for a text in two alphabets, like a bilingual one in English and Arabic. */
        val isMixed: Boolean = others > 0 && alphabets.values.max() < others * MIN_SCRIPT_SHARE

        fun language(): String? {
            if (known < MIN_SCRIPT_CHARACTERS || share < MIN_SCRIPT_SHARE) return null
            fun isStray(count: Int) = count <= known * MAX_STRAY_SHARE
            own.entries.firstOrNull { isStray(known - it.value) }?.let { return it.key }
            return when {
                !isStray(own.values.sum()) -> null
                isStray(kana) && isStray(han) -> "ko"
                !isStray(hangul) -> null
                kana >= known * MIN_KANA_SHARE && hanWithoutKana <= known * MAX_LINES_WITHOUT_KANA_SHARE -> "ja"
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
        if (share >= old.minShare) old.language to share else null
    }.maxByOrNull { it.second }?.first

    /**
     * The language of a text in one of the old Windows charsets. Every one of them can be decoded as any other, so a
     * language only counts in its own; the one with the most common words is it.
     */
    private fun languageOfAlphabetCharset(bytes: ByteArray): String? {
        val others = SubtitleWords.byLanguage.keys - alphabetCharsets.values.flatten().toSet()
        return (alphabetCharsets + (WESTERN_CHARSET to others)).mapNotNull { (charset, languages) ->
            guess(String(bytes, charset(charset)))?.takeIf { it.language in languages }
        }.maxByOrNull { it.share }?.language
    }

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
