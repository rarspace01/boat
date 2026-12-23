package boat.rename

/** The title and the id which a path of the renamed library has, relative to the library like "Movies/A/Title (2020) {tmdb-1}.720p.mkv". */
object LibraryTitles {
    private val yearPattern = "^(.+?) \\(((?:19|20)[0-9]{2})\\)$".toRegex()

    /** The id with its brackets, "{tmdb-1}", null if the path has none. */
    fun idOf(relativePath: String): String? = remoteMediaIdPattern.findAll(relativePath).lastOrNull()?.value?.lowercase()

    /** The folder or file name of [relativePath] which has the id, the file name without its extension if none has. */
    fun segmentWithId(relativePath: String): String =
        relativePath.split('/').lastOrNull { remoteMediaIdPattern.containsMatchIn(it) } ?: relativePath.substringAfterLast('/').substringBeforeLast('.')

    /** What is in front of the id, with the year if there is one: "Title (2020)". */
    fun nameOf(relativePath: String): String {
        val segment = segmentWithId(relativePath)
        return (remoteMediaIdPattern.find(segment)?.let { segment.substring(0, it.range.first) } ?: segment).trim()
    }

    /** The title and the year in front of the id, "Title (2020) {tmdb-1}.720p.mkv". */
    fun titleOf(relativePath: String): Pair<String, Int?> = splitYear(nameOf(relativePath))

    /** "Title (2020)" as the title and the year, null if it has none. */
    fun splitYear(name: String): Pair<String, Int?> {
        val match = yearPattern.matchEntire(name) ?: return name to null
        return match.groupValues[1] to match.groupValues[2].toInt()
    }

    /** Whether the file is in an extras folder of its show or movie. Only below the folder of the title, a show can be called like an extras folder. */
    fun isInExtrasFolder(relativePath: String): Boolean =
        relativePath.split('/').dropLast(1).drop(3).any { it == LibraryPaths.otherExtrasFolder || LibraryFolders.isExtrasContainer(it) }
}
