package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.queue.QueueService
import boat.rename.EpisodeCheckService
import boat.rename.EpisodeCompleteness
import boat.rename.EpisodeCompleteness.Companion.episodeRanges
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.backToAdmin
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.label
import kotlinx.html.id
import kotlinx.html.hiddenInput
import kotlinx.html.checkBoxInput
import kotlinx.html.details
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.summary
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.io.File

/**
 * The episode check of a local library: goes through the show folders like the rename run and lists the aired episodes
 * each show has no file for. Nothing changes.
 */
@RestController
@RequestMapping("/boat/admin")
class EpisodeCheckController(
    private val episodeCheck: EpisodeCheckService,
    private val queueService: QueueService,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()
    }

    /** The button which starts the check, its progress or the shows with missing episodes. */
    @GetMapping("/episodeCheck")
    fun episodeCheckPage(@RequestParam(value = "message", required = false) message: String? = null): String = adminPage {
        backToAdmin()
        h3 { +"Missing episodes" }
        message?.takeIf { it.isNotBlank() }?.let { b { +it }; br(); br() }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val isLocal = localLibrary(root) != null
        val state = episodeCheck.state
        form(action = "./checkEpisodes", method = FormMethod.post) {
            button(type = ButtonType.submit) { disabled = !isLocal || state is EpisodeCheckService.State.Running; +"Check all series" }
        }
        +(if (isLocal) "Compares the episodes of each show folder with the aired episodes of TVDB, nothing is changed."
        else "The episode check needs RCLONEDIR to be a local folder, e.g. a mounted library.")
        br(); br()
        when (state) {
            EpisodeCheckService.State.Idle -> +"Nothing checked yet."
            is EpisodeCheckService.State.Running -> {
                meta { httpEquiv = "refresh"; content = "10" }
                +"checked ${state.checked} of ${state.total} shows since ${TIME_FORMAT.format(state.since)}"
                state.current?.let { +", now ${it.name}" }
                +", this page reloads itself."
            }
            is EpisodeCheckService.State.Failed -> +state.message
            is EpisodeCheckService.State.Checked -> checkResult(state)
        }
    }

    private fun FlowContent.checkResult(result: EpisodeCheckService.State.Checked) {
        fun name(folder: File) = folder.path.removePrefix(result.libraryFolder.path + "/")
        val incomplete = result.shows.filter { it.isChecked && !it.isComplete }
        val complete = result.shows.filter { it.isComplete }
        val unchecked = result.shows.filterNot { it.isChecked }
        p {
            b {
                +("${result.shows.size} shows checked at ${TIME_FORMAT.format(result.finishedAt)}: ${complete.size} complete, " +
                        "${incomplete.size} with ${incomplete.sumOf { it.missingCount }} missing episodes, ${unchecked.size} not checked")
            }
        }
        h3 { +"Missing episodes [${incomplete.size}]" }
        if (incomplete.isEmpty()) +"No show misses an aired episode."
        else {
            // "queue all" only posts the id, its button is in the form of the shows (form="queueAll")
            form(action = "./queueMissingEpisodes", method = FormMethod.post) {
                id = "queueAll"
                hiddenInput(name = "id") { value = result.id }
                hiddenInput(name = "all") { value = "true" }
            }
            form(action = "./queueMissingEpisodes", method = FormMethod.post) {
                hiddenInput(name = "id") { value = result.id }
                queueButtons(incomplete)
                incomplete.forEach { show ->
                    p { incompleteShow(show, result.shows.indexOf(show), name(show.folder)) }
                }
                queueButtons(incomplete)
            }
        }
        h3 { +"Not checked [${unchecked.size}]" }
        unchecked.forEach { show ->
            +"${name(show.folder)} "
            folderLink(name(show.folder))
            +" (${show.note})"
            br()
        }
        details {
            summary { +"Complete [${complete.size}]" }
            complete.forEach { show -> +"${name(show.folder)} (${show.aired} episodes)"; br() }
        }
    }

    private fun FlowContent.queueButtons(incomplete: List<EpisodeCompleteness.ShowCheck>) {
        p {
            +("A season which is missing as a whole is queued as one entry for a season pack, the queue takes its episodes " +
                    "one by one if it finds none. The other missing episodes are queued on their own. The queue checks each " +
                    "entry against the library first.")
            br()
            button(type = ButtonType.submit) { +"Queue the missing episodes of the selected shows" }
            +" "
            button(type = ButtonType.submit) {
                attributes["form"] = "queueAll"
                +"Queue the missing episodes of all ${incomplete.size} shows"
            }
        }
    }

    private fun FlowContent.incompleteShow(show: EpisodeCompleteness.ShowCheck, index: Int, name: String) {
        label {
            checkBoxInput(name = "show") { value = "$index" }
            +" "
            b { +name }
        }
        +" "
        folderLink(name)
        br()
        +"${show.present} of ${show.aired} aired episodes, ${show.missingCount} missing"
        br()
        show.missing.forEach { (season, episodes) ->
            +("Season $season: " + if (show.missesWholeSeason(season)) "all ${episodes.size} episodes missing" else "missing ${episodeRanges(episodes)}")
            br()
        }
    }

    /**
     * Queues the missing episodes of the [selected] shows (their indexes in the result), with [all] those of every show.
     * Nothing is queued if [id] is not the result on the page any more.
     */
    @PostMapping("/queueMissingEpisodes")
    fun queueMissingEpisodes(
        @RequestParam("id") id: String,
        @RequestParam(value = "show", required = false) selected: List<Int>?,
        @RequestParam(value = "all", required = false) all: Boolean?,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        val result = episodeCheck.state as? EpisodeCheckService.State.Checked
        if (result == null || result.id != id) return redirectToCheck("the check changed meanwhile, nothing was queued")
        val shows = if (all == true) result.shows else selected.orEmpty().toSet().mapNotNull { result.shows.getOrNull(it) }
        val items = shows.flatMap { it.missingMediaItems() }
        queueService.addAll(items)
        val seasons = items.count { it.episode == null }
        val queued = "${items.size - seasons} missing episode(s) and $seasons missing season(s)"
        logger.info("queued {} of {} shows (admin {})", queued, shows.count { it.missingCount > 0 }, authentication?.name)
        return redirectToCheck("queued $queued")
    }

    private fun redirectToCheck(message: String): ResponseEntity<Void> = seeOther("./episodeCheck?message=" + urlEncode(message))

    /** Starts the check, nothing changes. */
    @PostMapping("/checkEpisodes")
    fun checkEpisodes(authentication: Authentication?): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            if (episodeCheck.check(library)) logger.info("episode check started (admin {})", authentication?.name)
        }
        return seeOther("./episodeCheck")
    }
}
