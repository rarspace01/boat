package boat.rename

import boat.media.TheTVDBService
import java.io.File
import java.nio.file.Files

/** What [AbsoluteEpisodeRemapper] needs to know about a series, [OnlineEpisodeTable] asks TVDB. */
fun interface EpisodeTable {
    /** The episodes (aired order, no specials) of the TVDB series [tvdbId] with their absolute numbers, empty if unknown. */
    fun of(tvdbId: String): List<TheTVDBService.EpisodeNumbers>
}

class OnlineEpisodeTable(private val tvdb: TheTVDBService) : EpisodeTable {
    override fun of(tvdbId: String) = tvdb.episodeNumberTable(tvdbId)
}

/**
 * Long running shows are released with absolute numbers (S01E120 for the 120th episode), TVDB splits them into seasons
 * (Hunter x Hunter 2011: S01 has 58 episodes, S02E62 is the 120th). Plex follows the numbers of the database, a file
 * named S01E120 has no metadata there. This plans the rename of such files to the season and episode TVDB gives the
 * absolute number, nothing else: a file is only touched if it is in season 1, its number is higher than the episodes of
 * season 1 at TVDB and TVDB tells exactly one episode with this absolute number. Everything else is [Plan.target] null
 * with the reason, it is never guessed. [plan] doesn't change any file.
 */
class AbsoluteEpisodeRemapper(private val table: EpisodeTable) {

    /** [target] is null if the file stays, [note] tells why it does when it is a case to look at (empty if the file is fine as it is). */
    data class Plan(val file: File, val target: File?, val note: String)

    fun plan(showFolder: File, tvdbId: String): List<Plan> {
        val candidates = showFolder.walkTopDown().filter { it.isFile }
            .mapNotNull { file -> episodePattern.find(file.name)?.let { Triple(file, it.groupValues[1].toInt(), it.groupValues[2].toInt()) } }
            .filter { (_, season, _) -> season == 1 }.toList()
        if (candidates.isEmpty()) return emptyList()
        val episodes = table.of(tvdbId)
        val seasonOneSize = episodes.count { it.season == 1 }
        val beyondSeasonOne = candidates.filter { (_, _, episode) -> episode > seasonOneSize }
        if (beyondSeasonOne.isEmpty()) return emptyList()
        val byAbsolute = episodes.filter { it.absolute != null }.groupBy { it.absolute!! }
        val plans = beyondSeasonOne.map { (file, _, number) ->
            val matches = byAbsolute[number].orEmpty()
            when {
                episodes.isEmpty() -> Plan(file, null, "TVDB has no episodes for {tvdb-$tvdbId}")
                matches.size == 1 -> Plan(file, targetOf(file, matches.single()), "")
                matches.isEmpty() -> Plan(file, null, "S01E${"%02d".format(number)} is beyond season 1 ($seasonOneSize episodes) and no episode has the absolute number $number")
                else -> Plan(file, null, "$number is the absolute number of ${matches.size} episodes")
            }
        }
        // two files for one episode (a video in two versions) are fine, they have different names, the same name is a collision
        val targets = plans.mapNotNull { it.target }
        return plans.map { plan ->
            if (plan.target != null && (plan.target.exists() || targets.count { it == plan.target } > 1)) {
                Plan(plan.file, null, "would collide with ${plan.target.name}")
            } else plan
        }
    }

    /** What [apply] did: the [moves] and the files which stayed, with the reason. */
    data class Result(val moves: List<Plan>, val left: List<Plan>)

    /**
     * Moves the files of the [plans] which have a target. Nothing is overwritten: a target which exists now (e.g. since the
     * plan was made) leaves the file where it is. Folders which are empty afterwards are removed. With [isTestRun] nothing is
     * moved, the result lists what would be.
     */
    fun apply(plans: List<Plan>, isTestRun: Boolean = true): Result {
        val moves = mutableListOf<Plan>()
        val left = mutableListOf<Plan>()
        plans.forEach { plan ->
            val target = plan.target
            when {
                target == null -> left += plan
                target.exists() -> left += Plan(plan.file, null, "would collide with ${target.name}")
                isTestRun -> moves += plan
                else -> try {
                    target.parentFile.mkdirs()
                    Files.move(plan.file.toPath(), target.toPath())
                    removeIfEmpty(plan.file.parentFile)
                    moves += plan
                } catch (e: Exception) {
                    left += Plan(plan.file, null, "could not be moved: ${e.message}")
                }
            }
        }
        return Result(moves, left)
    }

    private fun removeIfEmpty(folder: File?) {
        if (folder != null && folder.isDirectory && folder.list().isNullOrEmpty()) folder.delete()
    }

    private fun targetOf(file: File, episode: TheTVDBService.EpisodeNumbers): File {
        val name = episodePattern.replace(file.name) { "S%02dE%02d".format(episode.season, episode.episode) }
        val parent = file.parentFile
        val seasonFolder = if (seasonFolderPattern.matches(parent.name)) File(parent.parentFile, "Season ${episode.season}") else parent
        return File(seasonFolder, name)
    }

    private companion object {
        val episodePattern = "(?i)(?<![a-z0-9])S([0-9]{1,2})E([0-9]{1,4})(?![0-9])".toRegex()
        val seasonFolderPattern = "(?i)Season \\d+".toRegex()
    }
}
