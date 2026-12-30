package boat.rename

import boat.rename.DuplicateCleaner.DuplicateGroup
import boat.rename.DuplicateCleaner.Version
import java.io.File

/**
 * What could be done with a group the [DuplicateCleaner] can't decide. The [label] is the same for all episodes with the
 * same problem, so one answer solves all of a show. The [group] says what is deleted then.
 */
class UnsureSolution(val label: String, val group: DuplicateGroup) {

    companion object {
        const val DELETE_LONGER_THAN_OFFICIAL = "Delete the versions which are longer than the official runtime"
        const val DELETE_SHORTER = "Delete the shorter versions"
        const val DELETE_LONGER = "Delete the longer versions"
        const val DELETE_WORSE = "The numbering is right, delete the worse versions"

        /** The solution which deletes [remove] of the [versions], null if nothing or everything would be deleted. */
        private fun deleting(label: String, key: String, versions: List<Version>, remove: List<Version>): UnsureSolution? {
            val kept = versions - remove.toSet()
            if (remove.isEmpty() || kept.isEmpty()) return null
            // the subtitles of another content don't fit the version which stays
            return UnsureSolution(label, DuplicateGroup(key, kept.first(), remove, alsoKeep = kept.drop(1), moveSubtitles = false))
        }

        /**
         * For [versions] of different lengths, which are all known. The ones [tooLong] for the official runtime are wrong
         * if another one [fitsOfficial]. Without that only a person knows whether the short or the long ones are,
         * [sameLength] is how short a version may be next to a longer one (0.8) to count as equally long.
         */
        fun forLengths(key: String, versions: List<Version>, tooLong: List<Version>, fitsOfficial: Boolean, sameLength: Double): List<UnsureSolution> {
            if (fitsOfficial) return listOfNotNull(deleting(DELETE_LONGER_THAN_OFFICIAL, key, versions, versions.filter { it in tooLong }))
            val lengths = versions.mapNotNull { it.info.durationSeconds }
            if (lengths.size < versions.size || lengths.isEmpty()) return emptyList()
            return listOfNotNull(
                deleting(DELETE_SHORTER, key, versions, versions.filter { it.info.durationSeconds!! < lengths.max() * sameLength }),
                deleting(DELETE_LONGER, key, versions, versions.filter { it.info.durationSeconds!! * sameLength > lengths.min() }),
            )
        }

        /** For [files] with different titles: one solution per title, which deletes its files. None if a file can't be read or has no title. */
        fun forTitles(key: String, files: List<File>, versions: List<Version>, officialNames: List<String>): List<UnsureSolution> {
            if (versions.size < files.size || files.any { DuplicateCleaner.episodeTitleOf(it) == null }) return emptyList()
            val byTitle = mutableListOf<MutableList<Version>>()
            versions.forEach { version ->
                byTitle.firstOrNull { DuplicateCleaner.differentTitlesOf(listOf(it.first().file, version.file), officialNames).size == 1 }?.add(version)
                    ?: byTitle.add(mutableListOf(version))
            }
            return byTitle.mapNotNull { same -> deleting("Delete the files of '${DuplicateCleaner.episodeTitleOf(same.first().file)}'", key, versions, same) }
        }
    }
}
