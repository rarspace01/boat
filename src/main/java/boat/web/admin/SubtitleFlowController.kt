package boat.web.admin

import boat.core.BoatSettings
import boat.core.LoggerDelegate
import boat.reencode.MissingSubtitles
import boat.reencode.ReencodeAnalysisService
import boat.subtitles.SubtitleEmbedding
import boat.subtitles.SubtitleFlow
import boat.subtitles.SubtitleLookupService
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.localLibrary
import boat.web.admin.AdminPages.seeOther
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.a
import kotlinx.html.b
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.h4
import kotlinx.html.li
import kotlinx.html.meta
import kotlinx.html.p
import kotlinx.html.ul
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Adds the missing subtitles of the library in the language of each title, with one button ([SubtitleFlow]). */
@RestController
@RequestMapping("/boat/admin")
class SubtitleFlowController(
    private val flow: SubtitleFlow,
    private val analysis: ReencodeAnalysisService,
    private val lookups: SubtitleLookupService,
    private val embedding: SubtitleEmbedding,
    private val settings: BoatSettings,
) {
    companion object {
        private val logger by LoggerDelegate()
        private const val PAGE = "./addSubtitles"
        private const val ROWS = 20
    }

    @GetMapping("/addSubtitles")
    fun page(): String = adminPage(title = "Add missing subtitles") {
        h3 { +"Add missing subtitles" }
        p {
            +("Gives every movie and episode a subtitle in the language it was made in (TMDB, TVDB, else English), if it has none: " +
                    "downloaded by the hash of the file, else by the id of the title and synced to its speech, else transcribed. " +
                    "A srt file without a language in its name is named by the language of its text first. " +
                    "A file which turns out to speak another language gets one in that. ")
            +(if (settings.subtitleEmbed) "The subtitles are put into the videos (an avi becomes a mkv), nothing is encoded again."
            else "The subtitles are written next to the videos (SUBTITLE_EMBED is false).")
        }
        val isLocal = settings.rcloneDir?.let(::localLibrary) != null
        if (!isLocal) p { b { +"It needs RCLONEDIR to be a local folder, e.g. a mounted library." } }
        val state = flow.state
        if (state is SubtitleFlow.State.Running) {
            meta { httpEquiv = "refresh"; content = "10" }
            p { +"Since ${TIME_FORMAT.format(state.since)}: ${state.step.text}${progress(state.step)}. This page reloads itself." }
            action("stopAddSubtitles", "Stop")
        } else action("startAddSubtitles", "Add the missing subtitles", isLocal)
        when (state) {
            is SubtitleFlow.State.Done -> outcome(state)
            is SubtitleFlow.State.Failed -> p { b { +"Ended early: ${state.reason}" } }
            else -> {}
        }
        if (flow.queuedDownloads > 0) p { +"${flow.queuedDownloads} subtitles are queued to download. They are kept and come first, new ones are put behind them." }
        p { a(href = "./subtitleQueues") { +"What is downloaded and transcribed" } }
        embedded()
    }

    private fun progress(step: SubtitleFlow.Step): String = when (step) {
        SubtitleFlow.Step.READING -> (analysis.state as? ReencodeAnalysisService.State.Running)?.let { ", ${it.files.size} of ${it.total ?: "${it.found} found so far"}" }
        SubtitleFlow.Step.LOOKING_UP -> (lookups.state as? SubtitleLookupService.State.Running)?.let { ", ${it.done} of ${it.total}" }
        else -> null
    }.orEmpty()

    private fun FlowContent.outcome(state: SubtitleFlow.State.Done) {
        val outcome = state.outcome
        p { +"${TIME_FORMAT.format(state.finishedAt)}: ${outcome.missing} of ${outcome.videos} videos with sound had no subtitle in their language." }
        ul {
            if (outcome.named > 0) li { +"${outcome.named} srt files without a language were named by the language of their text" }
            li { +"${outcome.downloading} queued to download" }
            li { +"${outcome.transcribing} queued to be transcribed" }
            if (outcome.underway > 0) li { +"${outcome.underway} were queued already and stay as they are" }
            if (outcome.unanswered > 0) li { +"${outcome.unanswered} couldn't be looked up, start it again later for them" }
            if (outcome.without > 0) li { +"${outcome.without} left out: no speech was heard, or their subtitle was written before and is gone" }
            if (outcome.unknownTitles > 0) li { +"${outcome.unknownTitles} of a title whose language isn't known, English was taken" }
        }
        if (outcome.languages.isNotEmpty()) p {
            +("Languages: " + outcome.languages.entries.sortedByDescending { it.value }.joinToString(", ") { "${MissingSubtitles.languageName(it.key)} ${it.value}" })
        }
    }

    private fun FlowContent.embedded() {
        val failed = embedding.failed()
        h4 { +"Into the videos" }
        p { +"${embedding.waiting} subtitles waiting, ${embedding.embeddedSinceStart} put into their video since boat started, ${failed.size} failed (they are still next to it)." }
        if (failed.isEmpty()) return
        ul { failed.take(ROWS).forEach { li { +"${it.id}: ${it.problem}" } } }
        action("retryEmbedding", "Try the failed again")
    }

    private fun FlowContent.action(action: String, text: String, isEnabled: Boolean = true) =
        form(action = "./$action", method = FormMethod.post) { button(type = ButtonType.submit) { disabled = !isEnabled; +text } }

    @PostMapping("/startAddSubtitles")
    fun start(authentication: Authentication? = null): ResponseEntity<Void> {
        if (flow.start()) logger.info("adding the missing subtitles started (admin {})", authentication?.name)
        return seeOther(PAGE)
    }

    @PostMapping("/stopAddSubtitles")
    fun stop(): ResponseEntity<Void> {
        flow.stop()
        return seeOther(PAGE)
    }

    @PostMapping("/retryEmbedding")
    fun retryEmbedding(): ResponseEntity<Void> {
        embedding.retryFailed()
        return seeOther(PAGE)
    }
}
