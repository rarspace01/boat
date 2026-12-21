package boat.web.admin

import boat.reencode.MissingSubtitles
import boat.subtitles.TranscriptionService
import boat.subtitles.TranscriptionState
import boat.web.admin.AdminPages.durationText
import kotlinx.html.FlowContent
import kotlinx.html.br
import kotlinx.html.p
import kotlinx.html.style
import kotlinx.html.table
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.tr
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** How far the transcription is, on the missing subtitles page and the subtitle queues: the counts, the skipped ones, the clients. */
internal object TranscriptionSummary {

    private const val NUMBER = "text-align:right;white-space:nowrap"
    private const val NO_WRAP = "white-space:nowrap"
    // a client is listed while it asked within the last minutes, the time of day is enough
    private val CLOCK = DateTimeFormatter.ofPattern("HH:mm 'UTC'").withZone(ZoneOffset.UTC)

    fun FlowContent.transcriptionSummary(transcriptions: TranscriptionService) {
        val skipped = transcriptions.skippedLanguages()
        table {
            tr {
                listOf("Queued", "Worked on", "Transcribed", "Failed", "Skipped").forEach { th { +it } }
            }
            tr {
                listOf(
                    transcriptions.count(TranscriptionState.QUEUED),
                    transcriptions.count(TranscriptionState.WORKING),
                    transcriptions.count(TranscriptionState.DONE),
                    transcriptions.count(TranscriptionState.FAILED),
                    skipped.sumOf { it.second },
                ).forEach { count -> td { style = NUMBER; +"$count" } }
            }
        }
        if (skipped.isNotEmpty()) {
            p { +"Skipped, by the language spoken:" }
            table {
                tr { th { +"Language" }; th { +"Videos" } }
                skipped.forEach { (code, count) ->
                    tr {
                        td { +(if (code.isEmpty()) "no speech, or not sure which" else "${MissingSubtitles.languageName(code)} ($code)") }
                        td { style = NUMBER; +"$count" }
                    }
                }
            }
        }
        val clients = transcriptions.clientsWork()
        if (clients.isEmpty()) {
            p { +"No client asked within ${TranscriptionService.LEASE.toMinutes()} minutes." }
            return
        }
        p { +"Clients:" }
        table {
            tr { th { +"Client" }; th { +"Last asked" }; th { +"Working on" }; th { +"Transcribed" }; th { +"Per video" } }
            clients.forEach { client ->
                tr {
                    td { +client.client }
                    td { style = NO_WRAP; +(client.lastSeen?.let(CLOCK::format) ?: "–") }
                    td {
                        if (client.working.isEmpty()) +"–"
                        client.working.forEachIndexed { index, record ->
                            if (index > 0) br()
                            +record.relativePath
                            record.claimedAt?.let { +" (since ${CLOCK.format(Instant.ofEpochMilli(it))})" }
                        }
                    }
                    td { style = NUMBER; +"${client.transcribed}" }
                    td { style = NUMBER; +(client.averagePerVideo?.let(::durationText) ?: "–") }
                }
            }
        }
    }
}
