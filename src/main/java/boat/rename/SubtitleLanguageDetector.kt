package boat.rename

import java.io.File
import java.io.IOException

/**
 * Tells the language of an srt file by its text, for those which don't have it in their name. It counts the most
 * common words of a few languages; a text which is too short, in another language or in two of them stays unknown.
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

    private val tagPattern = "<[^>]*>|\\{[^}]*}".toRegex()
    private val wordPattern = "\\p{L}+(?:'t)?".toRegex()

    /** The two letter code of the language of [file], null if it is no srt, can't be read or isn't clear. */
    fun detect(file: File): String? {
        if (!file.extension.equals("srt", ignoreCase = true) || !file.isFile) return null
        return try {
            languageOf(decode(file.inputStream().use { it.readNBytes(MAX_BYTES) }))
        } catch (_: IOException) {
            null
        }
    }

    internal fun languageOf(text: String): String? {
        val words = text.lineSequence().filterNot { "-->" in it }
            .flatMap { line -> wordPattern.findAll(line.replace(tagPattern, " ").replace('’', '\'').lowercase()).map { it.value } }.toList()
        if (words.size < MIN_WORDS) return null
        val (best, second) = commonWords.map { (language, common) -> language to words.count { it in common } }.sortedByDescending { it.second }
        return best.first.takeIf { best.second >= words.size * MIN_SHARE && best.second >= second.second * MIN_LEAD }
    }

    private fun decode(bytes: ByteArray): String {
        fun startsWith(first: Int, second: Int) = bytes.size >= 2 && bytes[0] == first.toByte() && bytes[1] == second.toByte()
        if (startsWith(0xFF, 0xFE) || startsWith(0xFE, 0xFF)) return String(bytes, Charsets.UTF_16)
        val text = String(bytes, Charsets.UTF_8)
        // the last character may be cut off, anywhere else it isn't UTF-8 but most likely the old Windows charset
        return if ('\uFFFD' in text.dropLast(3)) String(bytes, charset("windows-1252")) else text
    }
}
