package boat.web

import boat.subtitles.TranscriptionService
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * The api of the faster-whisper clients ([TranscriptionService]), for users with the role TRANSCRIBER (or ADMIN), see
 * [boat.SecurityConfiguration]. A client takes a video (`claim`), reads it from the `mediaUrl` with the same login,
 * sends a `heartbeat` every minute while it transcribes and uploads the subtitle (`result`) or gives up (`fail`).
 * [client] tells several clients of one user apart.
 *
 * - `POST /boat/api/transcription/claim?client=` → 200 `{"id", "relativePath", "mediaUrl"}`, 204 when there is nothing to do
 * - `POST /boat/api/transcription/{id}/heartbeat?client=` → 204, 409 when the video is no longer the client's: stop
 * - `POST /boat/api/transcription/{id}/result?client=&language=en` with the SRT as body → 200 `{"fileName"}`, 409, 422
 * - `POST /boat/api/transcription/{id}/fail?client=&error=` → 204, 409
 */
@RestController
@RequestMapping("/boat/api/transcription")
class TranscriptionApiController(private val transcriptions: TranscriptionService) {

    companion object {
        private val CLIENT_PATTERN = Regex("[A-Za-z0-9._@-]{1,64}")

        /** "user/client", the user of the login and the name the client gave itself. */
        internal fun clientName(authentication: Authentication, client: String?): String? {
            val name = client?.trim()?.ifEmpty { null } ?: "default"
            return if (CLIENT_PATTERN.matches(name)) "${authentication.name}/$name" else null
        }

        private fun badClient(): ResponseEntity<Any> =
            ResponseEntity.badRequest().contentType(MediaType.TEXT_PLAIN).body("client: 1-64 letters, digits or . _ @ -")

        private fun notYours(): ResponseEntity<Any> =
            ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.TEXT_PLAIN).body("the video is no longer this client's")
    }

    @PostMapping("/claim")
    fun claim(@RequestParam(value = "client", required = false) client: String?, authentication: Authentication): ResponseEntity<Any> {
        val name = clientName(authentication, client) ?: return badClient()
        if (!transcriptions.isConfigured) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.TEXT_PLAIN).body("TRANSCRIPTION_MEDIA_URL is not set")
        }
        val claim = transcriptions.claim(name) ?: return ResponseEntity.noContent().build()
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("id" to claim.id, "relativePath" to claim.relativePath, "mediaUrl" to claim.mediaUrl))
    }

    @PostMapping("/{id}/heartbeat")
    fun heartbeat(@PathVariable id: String, @RequestParam(value = "client", required = false) client: String?, authentication: Authentication): ResponseEntity<Any> {
        val name = clientName(authentication, client) ?: return badClient()
        return if (transcriptions.heartbeat(id, name)) ResponseEntity.noContent().build() else notYours()
    }

    @PostMapping("/{id}/fail")
    fun fail(
        @PathVariable id: String,
        @RequestParam(value = "client", required = false) client: String?,
        @RequestParam(value = "error", required = false) error: String?,
        authentication: Authentication,
    ): ResponseEntity<Any> {
        val name = clientName(authentication, client) ?: return badClient()
        return if (transcriptions.fail(id, name, error?.ifBlank { null } ?: "no reason given")) ResponseEntity.noContent().build() else notYours()
    }

    @PostMapping("/{id}/result")
    fun result(
        @PathVariable id: String,
        @RequestParam(value = "client", required = false) client: String?,
        @RequestParam("language") language: String,
        request: HttpServletRequest,
        authentication: Authentication,
    ): ResponseEntity<Any> {
        val name = clientName(authentication, client) ?: return badClient()
        // read at most one byte more than allowed, a longer body isn't read to its end
        val srt = request.inputStream.readNBytes(TranscriptionService.MAX_SUBTITLE_BYTES + 1)
        if (srt.size > TranscriptionService.MAX_SUBTITLE_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).contentType(MediaType.TEXT_PLAIN)
                .body("at most ${TranscriptionService.MAX_SUBTITLE_BYTES} bytes")
        }
        return when (val result = transcriptions.complete(id, name, srt, language)) {
            is TranscriptionService.Result.Written -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(mapOf("fileName" to result.fileName))
            TranscriptionService.Result.NotYours -> notYours()
            is TranscriptionService.Result.Rejected ->
                ResponseEntity.unprocessableContent().contentType(MediaType.TEXT_PLAIN).body(result.reason)
        }
    }
}
