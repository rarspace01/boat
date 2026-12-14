package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.rename.EpisodeCheckService
import boat.rename.EpisodeCompleteness
import boat.rename.EpisodeCompleteness.Companion.episodeRanges
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.backToAdmin
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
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
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()
    }

    /** The button which starts the check, its progress or the shows with missing episodes. */
    @GetMapping("/episodeCheck")
    fun episodeCheckPage(): String = adminPage {
        backToAdmin()
        h3 { +"Missing episodes" }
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
        incomplete.forEach { show -> p { incompleteShow(show, name(show.folder)) } }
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

    private fun FlowContent.incompleteShow(show: EpisodeCompleteness.ShowCheck, name: String) {
        b { +name }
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

    /** Starts the check, nothing changes. */
    @PostMapping("/checkEpisodes")
    fun checkEpisodes(authentication: Authentication?): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            if (episodeCheck.check(library)) logger.info("episode check started (admin {})", authentication?.name)
        }
        return seeOther("./episodeCheck")
    }
}
