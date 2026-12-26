package boat.releases

/**
 * The mark of a video which isn't in the language its title was made in: "Title (2010) {id}.1080p.dub-de.mp4". There
 * should be one version of a title, the original one: a marked version doesn't count as there for the queue, and the
 * duplicate cleaner deletes it once the original is there. Only boat sets the mark, for a download which tells its
 * language (the Mediatheken). It isn't a plain ".de": "Title.1080p.de.srt" are the German subtitles of "Title.1080p.mkv".
 */
object DubbedVersion {
    private val mark = Regex("\\.dub-([a-z]{2})(?=\\.|$)", RegexOption.IGNORE_CASE)

    /** The language of the dubbed version, null for the original or one nobody marked. Also of its subtitles. */
    fun languageOf(fileName: String): String? = mark.findAll(fileName.substringAfterLast('/')).lastOrNull()?.groupValues?.get(1)?.lowercase()

    fun isDubbed(fileName: String): Boolean = languageOf(fileName) != null

    /** The end of the name of a version in [language], empty for none. */
    fun markOf(language: String?): String = language?.let { ".dub-$it" }.orEmpty()
}
