package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.jobs.DownloadMonitor
import boat.releases.SeasonRelease
import boat.releases.QualityLevel
import boat.savings.SavingsOptions
import boat.savings.SavingsRecord
import boat.savings.SmallerVersionsService
import boat.savings.SmallerVersionsService.State
import boat.savings.Suggestion
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.folderLink
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import boat.web.admin.AdminPages.urlEncode
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.details
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.hiddenInput
import kotlinx.html.label
import kotlinx.html.meta
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import kotlinx.html.style
import kotlinx.html.summary
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.Locale

/**
 * Smaller releases of the movies and seasons of the library, to save space ([SmallerVersionsService]): starts the next
 * batch, shows what was found so far, also while it runs, and downloads one. The old files stay, the check for duplicates
 * deletes them by the same rule ([DuplicateController]).
 */
@RestController
@RequestMapping("/boat/admin")
class SmallerVersionsController(
    private val service: SmallerVersionsService,
    private val jobs: DownloadMonitor,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()
        internal const val MAX_ROWS = 100
        internal const val FIRST_SUGGESTIONS = 3

        // what can be chosen, other values are the default
        private val FROM_HEIGHTS = listOf(1080, 2160)
        private val MINIMUM_HEIGHTS = listOf(720, 1080, 2160)
        private val SAVINGS = listOf(20, 30, 50, 70)
        private val SEARCHES = listOf(25, 50, 100, 250, 500)

        internal enum class Scope(val label: String, val movies: Boolean, val series: Boolean) {
            ALL("movies and series", true, true),
            MOVIES("only movies", true, false),
            SERIES("only series", false, true),
        }

        private fun size(bytes: Long): String =
            if (bytes >= 1e12) "%.2f TB".format(Locale.ROOT, bytes / 1e12) else "%.1f GB".format(Locale.ROOT, bytes / 1e9)
    }

    @GetMapping("/smallerVersions")
    fun smallerVersions(@RequestParam(value = "message", required = false) message: String? = null): String = adminPage(message = message) {
        h3 { +"Smaller versions" }
        val root = settings.rcloneDir?.takeIf { it.isNotBlank() } ?: return@adminPage run { +"RCLONEDIR is not set" }
        val isLocal = localLibrary(root) != null
        val state = service.state
        val options = service.lastOptions
        if (state is State.Running) {
            meta { httpEquiv = "refresh"; content = "10" }
            p {
                +("${state.searches} of ${options.searches} searches since ${TIME_FORMAT.format(state.since)}, ${state.examined} movies and seasons read. " +
                    "Now ${state.step}. This page reloads itself.")
            }
            form(action = "./stopSmallerVersions", method = FormMethod.post) { button(type = ButtonType.submit) { +"Stop" } }
        } else {
            startForm(options, isLocal)
        }
        when (state) {
            is State.Failed -> p { +state.message }
            is State.Done -> p {
                state.problem?.let { b { +it }; br() }
                +"${state.searches} searches until ${TIME_FORMAT.format(state.finishedAt)}, ${state.examined} movies and seasons read. "
                +(if (state.open == 0) "Everything is checked." else "${state.open} are not checked yet, the largest has ${size(state.largestOpenBytes)}: the next batch goes on with them.")
            }
            else -> Unit
        }
        results(service.found(), options)
        resetForm(state is State.Running)
    }

    private fun FlowContent.startForm(options: SavingsOptions, isLocal: Boolean) {
        fun <T> FlowContent.choice(text: String, field: String, values: List<T>, current: T, value: (T) -> String, show: (T) -> String) {
            label {
                +"$text "
                select { name = field; values.forEach { option { this.value = value(it); selected = it == current; +show(it) } } }
            }
            br()
        }
        form(action = "./searchSmallerVersions", method = FormMethod.post) {
            val scope = Scope.entries.first { it.movies == options.movies && it.series == options.series }
            choice("look at", "scope", Scope.entries, scope, { it.name }, { it.label })
            choice("videos of at least", "from", FROM_HEIGHTS, options.fromHeight, { "$it" }, { "${it}p" })
            choice("a smaller version has at least", "minimum", MINIMUM_HEIGHTS, options.minimumHeight, { "$it" }, { "${it}p" })
            choice("in the quality", "level", QualityLevel.entries, options.level, { it.name }, { it.label })
            choice("and saves at least", "saving", SAVINGS, options.minimumSavingPercent, { "$it" }, { "$it %" })
            choice("stop after", "searches", SEARCHES, options.searches, { "$it" }, { "$it searches" })
            button(type = ButtonType.submit) { disabled = !isLocal; +"Search the next batch" }
        }
        +(if (isLocal) "Starts with what can save the most and goes on where the last batch ended. What was checked is searched again after " +
            "${SmallerVersionsService.CHECK_AGAIN_AFTER.toDays()} days, if its files change or with other values. Nothing is downloaded by itself."
        else "The search needs RCLONEDIR to be a local folder, e.g. a mounted library.")
    }

    private fun FlowContent.results(found: List<SavingsRecord>, options: SavingsOptions) {
        if (found.isEmpty()) return
        val (hidden, listed) = found.partition { it.hidden }
        val (open, downloaded) = listed.partition { it.openSuggestions().isNotEmpty() }
        val (current, others) = open.partition { it.optionsKey == options.key }
        p { b { +"${current.size} movies and seasons have smaller versions, up to ${size(current.sumOf { it.savedBytes })} less." } }
        duplicatesHint(options)
        packsFirst(current)
        others.groupBy { it.optionsKey }.forEach { (key, records) ->
            val used = SavingsOptions.ofKey(key)
            section("${records.size} found with other values" + (used?.let { ": ${describe(it)}" } ?: ""), records) {
                p { +"Not checked with the values of the last search yet." }
                used?.let { duplicatesHint(it.copy(movies = records.any { record -> record.season == null })) }
                packsFirst(records)
            }
        }
        section("${downloaded.size} already downloaded", downloaded) { records(it) }
        section("${hidden.size} hidden", hidden) { all -> all.forEach { p { b { +nameOf(it) }; +" "; hideForm(it, hide = false) } } }
    }

    /** The link opens the check with the rule of the [options], so it keeps what they suggested. */
    private fun FlowContent.duplicatesHint(options: SavingsOptions) = p {
        val keep = if (options.movies) "SMALL_ALL" else "SMALL_EPISODES"
        +"The old files stay after a download. "
        a(href = "./duplicates?keep=$keep&minimum=${options.minimumHeight}&level=${options.level.name}") { +"Check for duplicates" }
        +" deletes them once the smaller version is there and good enough."
    }

    private fun FlowContent.packsFirst(records: List<SavingsRecord>) {
        val (onlyEpisodes, whole) = records.partition { it.hasOnlyEpisodes() }
        records(whole)
        section("${onlyEpisodes.size} seasons without a pack, only single episodes", onlyEpisodes) { records(it) }
    }

    private fun describe(options: SavingsOptions) =
        "videos of at least ${options.fromHeight}p, a smaller version of at least ${options.minimumHeight}p, " +
            "quality ${options.level.label.substringBefore(',')}, saves at least ${options.minimumSavingPercent} %"

    /** Also without results: what was checked without finding anything is only searched again after a reset. */
    private fun FlowContent.resetForm(isRunning: Boolean) {
        details {
            summary { +"Reset the search" }
            +"Forgets what was found, checked and downloaded here, the next batch starts from the beginning. No files are deleted, hidden titles stay hidden. "
            form(action = "./resetSmallerVersions", method = FormMethod.post) {
                button(type = ButtonType.submit) { disabled = isRunning; +"Reset" }
            }
        }
    }

    private fun FlowContent.section(title: String, records: List<SavingsRecord>, content: FlowContent.(List<SavingsRecord>) -> Unit) {
        if (records.isNotEmpty()) details {
            summary { +title }
            content(records)
        }
    }

    private fun FlowContent.records(records: List<SavingsRecord>) {
        records.take(MAX_ROWS).forEach { record(it) }
        if (records.size > MAX_ROWS) p { +"… and ${records.size - MAX_ROWS} more which save less." }
    }

    private fun nameOf(record: SavingsRecord) =
        record.title + (record.year?.let { " ($it)" } ?: "") + (record.season?.let { " S%02d".format(it) } ?: "")

    private fun FlowContent.hideForm(record: SavingsRecord, hide: Boolean) = form(action = "./hideSmallerVersion", method = FormMethod.post) {
        style = "display:inline"
        hiddenInput(name = "id") { value = record.id }
        hiddenInput(name = "hidden") { value = "$hide" }
        button(type = ButtonType.submit) { +(if (hide) "Hide" else "Show again") }
    }

    private fun FlowContent.record(record: SavingsRecord) = div {
        style = "margin:1em 0"
        b { +nameOf(record) }
        +": ${size(record.sizeBytes)} "
        folderLink(record.folder)
        +" "
        hideForm(record, hide = true)
        br()
        +"now: ${record.current}"
        br()
        val open = record.openSuggestions()
        open.take(FIRST_SUGGESTIONS).forEach { suggestion(record, it) }
        suggestions("${open.size - FIRST_SUGGESTIONS} more", record, open.drop(FIRST_SUGGESTIONS))
        val done = record.suggestions - open.toSet()
        val episodes = SeasonRelease.episodeRangesText(done.filter { it.key in record.requested }.flatMap { it.episodes })
        suggestions("downloaded" + (if (episodes.isEmpty()) "" else ": $episodes") + ", ${done.size} releases", record, done)
    }

    private fun FlowContent.suggestions(title: String, record: SavingsRecord, suggestions: List<Suggestion>) {
        if (suggestions.isNotEmpty()) details {
            summary { +title }
            suggestions.forEach { suggestion(record, it) }
        }
    }

    private fun FlowContent.suggestion(record: SavingsRecord, suggestion: Suggestion) = div {
        form(action = "./downloadSmallerVersion", method = FormMethod.post) {
            style = "display:inline"
            hiddenInput(name = "id") { value = record.id }
            hiddenInput(name = "key") { value = suggestion.key }
            button(type = ButtonType.submit) {
                // it may have failed, so it can be added again
                +(if (suggestion.key in record.requested) "Added, download again" else "Download")
            }
        }
        +" "
        b { +"-${size(suggestion.savedBytes)}" }
        +(" ${suggestion.name} (" + listOfNotNull(
            size(suggestion.sizeBytes), "${suggestion.height}p", suggestion.qualityPercent?.let { "about $it % of the quality" },
            SeasonRelease.episodeRangesText(suggestion.episodes).ifEmpty { null },
            if (suggestion.cached) "⚡ cached" else "${suggestion.seeders} seeders",
        ).joinToString(", ") + ")")
        suggestion.warning?.let { +" "; b { +"⚠ $it" } }
    }

    /** Starts the next batch, nothing is downloaded. */
    @PostMapping("/searchSmallerVersions")
    fun searchSmallerVersions(
        @RequestParam(value = "scope", required = false) scope: String? = null,
        @RequestParam(value = "from", required = false) from: Int? = null,
        @RequestParam(value = "minimum", required = false) minimum: Int? = null,
        @RequestParam(value = "level", required = false) level: String? = null,
        @RequestParam(value = "saving", required = false) saving: Int? = null,
        @RequestParam(value = "searches", required = false) searches: Int? = null,
        authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        settings.rcloneDir?.let { localLibrary(it) }?.let { library ->
            val chosen = Scope.entries.firstOrNull { it.name == scope } ?: Scope.ALL
            val default = SavingsOptions()
            val options = SavingsOptions(
                chosen.movies, chosen.series,
                from?.takeIf { it in FROM_HEIGHTS } ?: default.fromHeight,
                minimum?.takeIf { it in MINIMUM_HEIGHTS } ?: default.minimumHeight,
                QualityLevel.entries.firstOrNull { it.name == level } ?: default.level,
                saving?.takeIf { it in SAVINGS } ?: default.minimumSavingPercent,
                searches?.takeIf { it in SEARCHES } ?: default.searches,
            )
            if (service.start(library, options)) logger.info("search for smaller versions started: {} (admin {})", options, authentication?.name)
        }
        return seeOther("./smallerVersions")
    }

    /** Stops the run after the title it is at, what was found stays. */
    @PostMapping("/stopSmallerVersions")
    fun stopSmallerVersions(): ResponseEntity<Void> {
        service.stop()
        return seeOther("./smallerVersions")
    }

    /** Downloads a suggestion next to the files the library has. */
    @PostMapping("/downloadSmallerVersion")
    fun downloadSmallerVersion(
        @RequestParam("id") id: String, @RequestParam("key") key: String, authentication: Authentication? = null,
    ): ResponseEntity<Void> {
        val message = service.download(id, key)
        logger.info("smaller version of {}: {} (admin {})", id, message, authentication?.name)
        jobs.requestSync()
        return seeOther("./smallerVersions?message=" + urlEncode(message))
    }

    /** Takes a title off the list and out of the next searches, or puts it back. */
    @PostMapping("/hideSmallerVersion")
    fun hideSmallerVersion(@RequestParam("id") id: String, @RequestParam("hidden") hidden: Boolean): ResponseEntity<Void> {
        service.hide(id, hidden)
        return seeOther("./smallerVersions")
    }

    /** Forgets what was found and checked, so the next batch starts from the beginning. */
    @PostMapping("/resetSmallerVersions")
    fun resetSmallerVersions(authentication: Authentication? = null): ResponseEntity<Void> {
        val done = service.reset()
        if (done) logger.info("search for smaller versions reset (admin {})", authentication?.name)
        return seeOther("./smallerVersions?message=" + urlEncode(if (done) "The search starts from the beginning" else "Stop the search first"))
    }
}
