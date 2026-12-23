package boat.web

import boat.subtitles.TranscriptionAudio
import boat.subtitles.TranscriptionService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * The api of the faster-whisper clients ([TranscriptionService]), for users with the role TRANSCRIBER (or ADMIN), see
 * [boat.SecurityConfiguration]. A client takes a video (`claim`), fetches its sound (`audio`), sends a `heartbeat`
 * every minute while it transcribes and uploads the subtitle (`result`) or gives up (`fail`). [client] tells several
 * clients of one user apart.
 *
 * - `POST /boat/api/transcription/claim?client=` → 200 `{"id", "relativePath", "languages"}` (the spoken languages it is
 *   transcribed in, two letter codes), 204 when there is nothing to do
 * - `GET /boat/api/transcription/queue` → 200 `{"waiting"}`, how many videos a `claim` could get, without taking one
 * - `GET /boat/api/transcription/{id}/audio?client=` → 200 the first audio track as 16 kHz mono FLAC, 409 (also
 *   when the video has no audio track, it failed then, the text tells which), 422 when the video is gone (it failed then too) or ffmpeg can't read it, 429 when boat is extracting as many as it does at once: ask again after `Retry-After` (10 s)
 * - `POST /boat/api/transcription/{id}/heartbeat?client=` → 204, 409 when the video is no longer the client's: stop
 * - `POST /boat/api/transcription/{id}/skip?client=&language=ja&reason=` → 204, 409: the video speaks another language
 *   (no `language`: no speech, or the client isn't sure which, the `reason`), it isn't transcribed
 * - `POST /boat/api/transcription/{id}/result?client=&language=en` with the SRT as body → 200 `{"fileName"}`, 409, 422
 * - `POST /boat/api/transcription/{id}/fail?client=&error=` → 204, 409
 *
 * `claim`, `queue`, `audio` and `result` answer 503 with the reason while the library isn't there (not mounted yet): the video
 * stays the client's, it asks again.
 */
@RestController
@RequestMapping("/boat/api/transcription")
class TranscriptionApiController(private val transcriptions: TranscriptionService, private val audio: TranscriptionAudio) {

    companion object {
        const val AUDIO_FLAC = "audio/flac"
        /**
         * How soon a client asks again for the sound while boat extracts as many as it does at once: asking costs boat
         * nothing, a gpu waiting longer than the slot stays taken costs its owner.
         */
        const val RETRY_AFTER_SECONDS = 10
        private val CLIENT_PATTERN = Regex("[A-Za-z0-9._@-]{1,64}")

        /** "user/client", the user of the login and the name the client gave itself. */
        internal fun clientName(authentication: Authentication, client: String?): String? {
            val name = client?.trim()?.ifEmpty { null } ?: "default"
            return if (CLIENT_PATTERN.matches(name)) "${authentication.name}/$name" else null
        }

        private fun badClient(): ResponseEntity<Any> =
            ResponseEntity.badRequest().contentType(MediaType.TEXT_PLAIN).body("client: 1-64 letters, digits or . _ @ -")

        private fun unavailable(reason: String): ResponseEntity<Any> =
            ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.TEXT_PLAIN).body(reason)

        private fun notYours(): ResponseEntity<Any> =
            ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.TEXT_PLAIN).body("the video is no longer this client's")
    }

    @PostMapping("/claim")
    fun claim(@RequestParam(value = "client", required = false) client: String?, authentication: Authentication): ResponseEntity<Any> {
        val name = clientName(authentication, client) ?: return badClient()
        transcriptions.notConfiguredReason?.let { return unavailable(it) }
        val claim = transcriptions.claim(name) ?: return ResponseEntity.noContent().build()
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(mapOf("id" to claim.id, "relativePath" to claim.relativePath, "languages" to claim.languages))
    }

    @GetMapping("/queue")
    fun queue(): ResponseEntity<Any> {
        transcriptions.notConfiguredReason?.let { return unavailable(it) }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(mapOf("waiting" to transcriptions.waiting()))
    }

    /**
     * The sound of the video, written to the response as ffmpeg makes it: for a long film that takes minutes, so it is
     * no async response (whose timeout would cut it off). An error is only answered with its status while nothing was sent.
     */
    @GetMapping("/{id}/audio")
    fun audio(
        @PathVariable id: String,
        @RequestParam(value = "client", required = false) client: String?,
        authentication: Authentication,
        response: HttpServletResponse,
    ) {
        fun answer(status: HttpStatus, text: String) {
            response.status = status.value()
            response.contentType = "text/plain;charset=UTF-8"
            response.writer.write(text)
        }
        val name = clientName(authentication, client) ?: return answer(HttpStatus.BAD_REQUEST, "client: 1-64 letters, digits or . _ @ -")
        val video = when (val found = transcriptions.video(id, name)) {
            is TranscriptionService.Video.Found -> found
            TranscriptionService.Video.NotYours -> return answer(HttpStatus.CONFLICT, "the video is no longer this client's")
            TranscriptionService.Video.Gone -> {
                // renamed or deleted since it was queued: it failed for good, the client would only get it again
                transcriptions.failForGood(id, name, TranscriptionService.GONE)
                return answer(HttpStatus.UNPROCESSABLE_CONTENT, TranscriptionService.GONE)
            }
            is TranscriptionService.Video.Unavailable -> return answer(HttpStatus.SERVICE_UNAVAILABLE, found.reason)
        }
        val result = audio.stream(video.file, video.languages) {
            response.status = HttpStatus.OK.value()
            response.contentType = AUDIO_FLAC
            response.outputStream
        }
        when (result) {
            TranscriptionAudio.Result.Streamed -> {}
            TranscriptionAudio.Result.Busy -> {
                response.setHeader(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS.toString())
                answer(HttpStatus.TOO_MANY_REQUESTS, "boat is extracting as many as it does at once, ask again later")
            }
            TranscriptionAudio.Result.NoAudio -> {
                // nothing the client could do about it: it failed for good, and with 409 it goes on with the next video
                transcriptions.failForGood(id, name, TranscriptionService.NO_AUDIO)
                answer(HttpStatus.CONFLICT, TranscriptionService.NO_AUDIO)
            }
            is TranscriptionAudio.Result.Failed ->
                if (!response.isCommitted) answer(HttpStatus.UNPROCESSABLE_CONTENT, result.reason)
                // the end of a cleanly closed answer would look like a short film to the client: the connection is
                // broken off instead, which it sees as an incomplete answer
                else throw IllegalStateException("the sound of ${video.file} was cut off: ${result.reason}")
        }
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

    @PostMapping("/{id}/skip")
    fun skip(
        @PathVariable id: String,
        @RequestParam(value = "client", required = false) client: String?,
        @RequestParam(value = "language", required = false) language: String?,
        @RequestParam(value = "reason", required = false) reason: String?,
        authentication: Authentication,
        @RequestParam(value = "probability", required = false) probability: Double? = null,
        @RequestParam(value = "model", required = false) model: String? = null,
    ): ResponseEntity<Any> {
        val name = clientName(authentication, client) ?: return badClient()
        return if (transcriptions.skip(id, name, language?.ifBlank { null }, reason, probability, model)) ResponseEntity.noContent().build() else notYours()
    }

    @PostMapping("/{id}/result")
    fun result(
        @PathVariable id: String,
        @RequestParam(value = "client", required = false) client: String?,
        @RequestParam("language") language: String,
        request: HttpServletRequest,
        authentication: Authentication,
        @RequestParam(value = "probability", required = false) probability: Double? = null,
        @RequestParam(value = "model", required = false) model: String? = null,
    ): ResponseEntity<Any> {
        val name = clientName(authentication, client) ?: return badClient()
        // read at most one byte more than allowed, a longer body isn't read to its end
        val srt = request.inputStream.readNBytes(TranscriptionService.MAX_SUBTITLE_BYTES + 1)
        if (srt.size > TranscriptionService.MAX_SUBTITLE_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).contentType(MediaType.TEXT_PLAIN)
                .body("at most ${TranscriptionService.MAX_SUBTITLE_BYTES} bytes")
        }
        return when (val result = transcriptions.complete(id, name, srt, language, probability, model)) {
            is TranscriptionService.Result.Written -> ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(mapOf("fileName" to result.fileName))
            TranscriptionService.Result.NotYours -> notYours()
            is TranscriptionService.Result.Unavailable -> unavailable(result.reason)
            is TranscriptionService.Result.Rejected ->
                ResponseEntity.unprocessableContent().contentType(MediaType.TEXT_PLAIN).body(result.reason)
            is TranscriptionService.Result.Skipped ->
                ResponseEntity.unprocessableContent().contentType(MediaType.TEXT_PLAIN).body(result.reason)
        }
    }
}
