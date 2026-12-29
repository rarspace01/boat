package boat.web.admin

import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.redirectToAdmin
import boat.media.MediaProxyService
import boat.core.LoggerDelegate
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import kotlinx.html.ButtonType
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.li
import kotlinx.html.onSubmit
import kotlinx.html.section
import kotlinx.html.ul

/**
 * The admin page (only for users with the role ADMIN, see [boat.SecurityConfiguration]): a card for each topic with the
 * links to its admin pages, the last one with the media cache and the restart of boat ([RestartController]).
 */
@RestController
@RequestMapping("/boat/admin")
class AdminController(private val mediaProxyService: MediaProxyService) {
    private class Topic(val title: String, vararg val pages: Pair<String, String>)

    companion object {
        private val logger by LoggerDelegate()
        const val ADMIN_ROLE = "ADMIN"

        fun isAdmin(authentication: Authentication?): Boolean =
            authentication?.authorities?.any { it.authority == "ROLE_$ADMIN_ROLE" } == true

        private val TOPICS = listOf(
            Topic(
                "Library",
                "files" to "Browse library",
                "renameRun" to "Rename run",
                "missingIds" to "Check for missing IDs",
                "duplicates" to "Check for duplicates",
                "episodeCheck" to "Missing episodes",
                "emptyFolders" to "Empty folders",
                "unwantedFiles" to "Unwanted files",
                "largeFiles" to "Large files",
                "reencode" to "Re-encode estimate",
                "lowQuality" to "Low quality videos",
                "smallerVersions" to "Smaller versions",
                "backup" to "Backup",
            ),
            Topic(
                "Subtitles",
                "addSubtitles" to "Add missing subtitles",
                "subtitles" to "Missing subtitles",
                "subtitleQueues" to "Subtitle queues",
                "subtitleFit" to "Subtitle fit",
                "orphanSubtitles" to "Orphan subtitles",
            ),
            Topic(
                "Downloads",
                "hosterLimit" to "Hoster transfer limit",
                "fakeReleases" to "Blocked releases",
            ),
            Topic("Users", "users" to "Manage users"),
        )
    }

    @GetMapping("")
    fun admin(@RequestParam(value = "message", required = false) message: String?): String =
        adminPage(message = message, base = "./") {
            h1 { +"Admin" }
            div(classes = "cards") {
                TOPICS.forEach { topic ->
                    section(classes = "card") {
                        h2 { +topic.title }
                        ul { topic.pages.forEach { (path, text) -> li { a(href = "./admin/$path") { +text } } } }
                    }
                }
                section(classes = "card") {
                    h2 { +"Server" }
                    // what is in the caches is on the status page
                    form(action = "./admin/clearMediaCache", method = FormMethod.post) {
                        button(type = ButtonType.submit) { +"clear media cache" }
                    }
                    // the container starts boat again; the normal restart waits for a running upload (at most an hour)
                    form(action = "./admin/restart", method = FormMethod.post) {
                        button(type = ButtonType.submit) { +"restart" }
                    }
                    form(action = "./admin/restartNow", method = FormMethod.post) {
                        onSubmit = AdminPages.CONFIRM_RESTART_NOW_SCRIPT
                        button(type = ButtonType.submit) { +"force restart" }
                    }
                }
            }
        }

    @PostMapping("/clearMediaCache")
    fun clearMediaCache(): ResponseEntity<Void> {
        logger.info("clear media cache request received (admin)")
        return redirectToAdmin("cleared media cache, removed ${mediaProxyService.clearCache()} entries")
    }
}
