package boat.rename

import boat.releases.MediaExtensions

/**
 * Finds the files of a library which are no media: what is left of discs (menus, playlists), images, texts, archives
 * and the like. Only known types are found, never a video or a subtitle, a file of an unknown type is left alone.
 */
object UnwantedFiles {

    /** The [kind] is the extension the file is listed under, the parts of an archive are listed with it. */
    data class Unwanted(val path: String, val kind: String)

    // the files of Blu-rays, AVCHD and DVDs which are neither a stream nor a subtitle, and the streams of DVDs
    private val discExtensions = setOf("clpi", "mpls", "bdmv", "bdjo", "jar", "cpi", "mpl", "bdm", "vob", "ifo", "bup")

    // the copy protection and the certificates of Blu-rays (AACS, CERTIFICATE), e.g. "ContentHash000.tbl" or "MKB_RO.inf"
    private val discProtectionExtensions = setOf("cer", "tbl", "lst", "cci", "inf", "crt", "crl", "sig")

    private val splitRarExtensionPattern = "r[0-9]{2,3}".toRegex()

    fun find(files: List<String>): List<Unwanted> =
        files.mapNotNull { path -> kindOf(path)?.let { Unwanted(path, it) } }.sortedBy { it.path.lowercase() }

    private fun kindOf(path: String): String? {
        val extension = MediaExtensions.extensionOf(path)
        return when {
            paddingFilePattern.containsMatchIn(path.substringAfterLast('/')) -> "padding file"
            extension in MediaExtensions.video || extension in MediaExtensions.subtitle -> null
            // a subtitle boat is just writing
            extension == "part" && MediaExtensions.extensionOf(path.dropLast(".part".length)) in MediaExtensions.subtitle -> null
            // an unfinished download moved into a title of the library isn't downloading anymore, others may be
            extension == "!qb" -> extension.takeIf { remoteMediaIdPattern.containsMatchIn(path) }
            splitArchiveExtensionPattern.matches(extension) -> "zip"
            splitRarExtensionPattern.matches(extension) -> "rar"
            extension in discExtensions || extension in discProtectionExtensions || extension in nonMediaExtensions -> extension
            else -> null
        }
    }
}
