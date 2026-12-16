package boat.web.admin

import boat.core.LoggerDelegate
import boat.hoster.HosterGateway
import boat.hoster.HosterLimitProbe
import boat.web.admin.AdminPages.TIME_FORMAT
import boat.web.admin.AdminPages.adminPage
import boat.web.admin.AdminPages.backToAdmin
import boat.web.admin.AdminPages.seeOther
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.b
import kotlinx.html.br
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h3
import kotlinx.html.input
import kotlinx.html.meta
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** Temporary: the page of [HosterLimitProbe], which finds out how many active transfers a hoster takes. */
@RestController
@RequestMapping("/boat/admin")
class HosterLimitController(
    private val probe: HosterLimitProbe,
    private val hosters: HosterGateway,
) {
    companion object {
        private val logger by LoggerDelegate()
    }

    @GetMapping("/hosterLimit")
    fun hosterLimitPage(): String = adminPage {
        backToAdmin()
        h3 { +"Active transfer limit of a hoster" }
        val state = probe.state
        p {
            +("Adds dummy magnets with random hashes, which never start, one by one until the hoster refuses one or the " +
                    "maximum is reached, then deletes them again. The limit is the active transfers before plus the dummies " +
                    "it took. The queue may add a real transfer meanwhile, which changes the count by one.")
        }
        form(action = "./probeHosterLimit", method = FormMethod.post) {
            select {
                name = "hoster"
                hosters.multifileHosterList.forEach { option { value = it.getName(); +it.getName() } }
            }
            +" at most "
            input(type = InputType.number, name = "max") {
                value = "40"; min = "1"; max = "${HosterLimitProbe.MAX_DUMMIES}"
            }
            +" dummies "
            button(type = ButtonType.submit) { disabled = state is HosterLimitProbe.State.Running; +"Probe" }
        }
        br()
        when (state) {
            HosterLimitProbe.State.Idle -> +"Nothing probed yet."
            is HosterLimitProbe.State.Running -> {
                meta { httpEquiv = "refresh"; content = "5" }
                +"${state.hoster}: ${state.added} of at most ${state.maxDummies} dummies added since ${TIME_FORMAT.format(state.since)}, this page reloads itself."
            }
            is HosterLimitProbe.State.Failed -> {
                b { +"The probe of ${state.hoster} failed: ${state.message}" }
                leftOver(state.leftOver)
            }
            is HosterLimitProbe.State.Done -> result(state.result)
        }
    }

    private fun FlowContent.result(result: HosterLimitProbe.Result) {
        p {
            b {
                +(if (result.refusal != null) "${result.hoster} takes ${result.activeLimit} active transfers"
                else "${result.hoster} takes at least ${result.activeLimit} active transfers, it refused none")
            }
            br()
            +"${result.activeBefore} active of ${result.totalBefore} transfers before, ${result.added} of at most ${result.maxDummies} dummies taken, at ${TIME_FORMAT.format(result.finishedAt)}"
            result.refusal?.let { br(); +"refused with: $it" }
        }
        leftOver(result.leftOver)
    }

    private fun FlowContent.leftOver(leftOver: List<String>) {
        if (leftOver.isNotEmpty()) p { b { +"These dummies couldn't be deleted, remove them at the hoster: ${leftOver.joinToString(", ")}" } }
        else p { +"All dummies were deleted." }
    }

    @PostMapping("/probeHosterLimit")
    fun probeHosterLimit(
        @RequestParam("hoster") hoster: String,
        @RequestParam(value = "max", required = false) max: Int?,
        authentication: Authentication?,
    ): ResponseEntity<Void> {
        if (probe.start(hoster, max ?: 40)) logger.info("limit probe of {} started (admin {})", hoster, authentication?.name)
        return seeOther("./hosterLimit")
    }
}
