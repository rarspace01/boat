package boat.mediathek

/** The language of the sound of a programme: German unless the title tells another one, "The Job (Englisch)". */
object MediathekLanguage {
    const val GERMAN = "de"

    /** The title says it is the original sound, but not which language that is. */
    const val ORIGINAL = "original"

    /** The languages by their code with their names for the user and the releases. */
    val NAMES = mapOf(
        "de" to "German", "en" to "English", "fr" to "French", "it" to "Italian", "es" to "Spanish", "da" to "Danish", "sv" to "Swedish",
        "no" to "Norwegian", "nl" to "Dutch", "pl" to "Polish", "ru" to "Russian", "tr" to "Turkish",
    )
    private val codes = mapOf(
        "englisch" to "en", "französisch" to "fr", "italienisch" to "it", "spanisch" to "es", "dänisch" to "da", "schwedisch" to "sv",
        "norwegisch" to "no", "niederländisch" to "nl", "polnisch" to "pl", "russisch" to "ru", "türkisch" to "tr",
        "originalversion" to ORIGINAL, "originalfassung" to ORIGINAL, "ov" to ORIGINAL,
    )
    private val inBrackets = Regex("\\s*\\((${codes.keys.joinToString("|")})\\)", RegexOption.IGNORE_CASE)

    fun of(title: String): String = inBrackets.find(title)?.let { codes[it.groupValues[1].lowercase()] } ?: GERMAN

    fun withoutLanguage(title: String): String = title.replace(inBrackets, "")
}
