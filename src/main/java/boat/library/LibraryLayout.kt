package boat.library

import boat.releases.ReleaseNames.prepareTorrentName
import boat.releases.TorrentType
import org.springframework.util.StringUtils
import java.text.Normalizer
import java.util.Arrays
import java.util.Locale
import java.util.stream.Collectors

/**
 * Where things go in the library, pure: below the type folders ([TorrentType.type]), the letter folders
 * below them and their letter, and the folder of a download without a matched title. The file names of matched
 * titles are built by `rename.LibraryPaths` on top of it.
 */
object LibraryLayout {
    /** A letter folder of the library ([basePath] is `RCLONEDIR`), e.g. "remote:Library/Movies/A/", the key of its listing. */
    fun letterFolder(basePath: String?, typeFolder: String, letter: String): String = "$basePath/$typeFolder/$letter/"

    /** The letter folder of a release [name] (made like the search makes it, [prepareTorrentName]) for the [type]. */
    fun letterFolderOf(basePath: String?, name: String?, type: TorrentType): String =
        letterFolder(basePath, type.type, letterOf(prepareTorrentName(name)))

    /**
     * The letter folder of a title or release name: its first letter without accents and articles ("The Osugol" is
     * "O", "École" is "E"), "0-9" for a digit and "?" for anything else.
     */
    fun letterOf(preparedTorrentName: String): String {
        // replace Umlauts
        var preparedTorrentName = preparedTorrentName
        preparedTorrentName = preparedTorrentName.replace("[äÄ]".toRegex(), "A")
        preparedTorrentName = preparedTorrentName.replace("[öÖ]".toRegex(), "O")
        preparedTorrentName = preparedTorrentName.replace("[üÜ]".toRegex(), "U")

        // ligatures and accents fold to their base letter ("Æon" -> "A", "École" -> "E")
        preparedTorrentName = preparedTorrentName.replace("[æÆ]".toRegex(), "A").replace("[œŒøØ]".toRegex(), "O")
        preparedTorrentName = Normalizer.normalize(preparedTorrentName, Normalizer.Form.NFD).replace("\\p{M}+".toRegex(), "")

        // take only name infront of year, unless the name starts with it ("2001: A Sebaz Ocumaze")
        val split = preparedTorrentName.split("[1-2][0-9]{3}".toRegex()).dropLastWhile { it.isEmpty() }.toTypedArray()
        if (split.isNotEmpty() && split[0].isNotBlank()) {
            preparedTorrentName = split[0]
        }
        // remove articles
        preparedTorrentName = preparedTorrentName.replace("^(?:a|an|the|der|die|das)[ .]+".toRegex(RegexOption.IGNORE_CASE), "")
        //
        preparedTorrentName = preparedTorrentName.trim { it <= ' ' }
        preparedTorrentName = preparedTorrentName.replace("[\".]".toRegex(), "")
        // leading punctuation like the inverted marks of "¡Three Amigos!"
        preparedTorrentName = preparedTorrentName.replace("^[¡¿!?'\\-_]+".toRegex(), "")
        if (preparedTorrentName.isNotEmpty()) {
            preparedTorrentName = preparedTorrentName.substring(0, 1)
        }
        preparedTorrentName = preparedTorrentName.replace("[\\W]".toRegex(), "?")
        preparedTorrentName = preparedTorrentName.replace("[0-9]".toRegex(), "0-9")
        preparedTorrentName = preparedTorrentName.uppercase(Locale.getDefault())
        //
        return preparedTorrentName
    }

    /** The show folder of a release name without a matched title: the name before the season, "Some.Show". */
    fun seriesFolderOf(preparedTorrentName: String): String {
        return Arrays.stream(
            preparedTorrentName
                .lowercase(Locale.getDefault())
                .trim { it <= ' ' }
                .replace("s[0-9]+e[0-9]+.*".toRegex(), "")
                .replace("season[.\\s]?[0-9-]+.*".toRegex(), "")
                .trim { it <= ' ' }
                .replace("\\s+".toRegex(), ".")
                .split("\\.".toRegex())
                .dropLastWhile { it.isEmpty() }
                .toTypedArray()
        )
            .map { str: String -> StringUtils.capitalize(str) }
            .collect(Collectors.joining("."))
    }

    /**
     * Where a download without a matched title goes, in the library at [basePath]: its letter and the folder
     * "base/Type/Letter/" (plus the show folder for a series).
     */
    fun unmatchedDestination(basePath: String?, name: String?, torrentType: TorrentType): Pair<String, String> {
        val preparedTorrentName = prepareTorrentName(name)
        val torrentNameFirstLetterDeducted = letterOf(preparedTorrentName)
        var optionalSeriesString = ""
        if (TorrentType.SERIES_SHOWS == torrentType) {
            optionalSeriesString = seriesFolderOf(preparedTorrentName) + "/"
        }
        return Pair(
            torrentNameFirstLetterDeducted,
            (basePath + "/" + torrentType.type + "/" + torrentNameFirstLetterDeducted + "/"
                    + optionalSeriesString)
        )
    }
}
