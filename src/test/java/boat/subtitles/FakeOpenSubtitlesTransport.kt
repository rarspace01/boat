package boat.subtitles

import boat.core.HttpHelper
import boat.hoster.TestHosters
import java.time.Duration
import java.time.Instant
import java.util.Collections

/** What the client sent, [body] null for a GET. */
internal data class SentRequest(val url: String, val body: String?, val headers: Map<String, String>)

/** Answers the client of OpenSubtitles with [answer] and the subtitle files with [file], and keeps what was sent, also by several threads. */
internal class FakeOpenSubtitlesTransport(
    private val answer: (SentRequest) -> HttpHelper.PageResponse,
    private val file: (String) -> HttpHelper.BinaryResponse? = { HttpHelper.BinaryResponse(200, "1\n00:00:01,000 --> 00:00:02,000\nHello\n".toByteArray()) },
) : OpenSubtitlesTransport {
    val sent: MutableList<SentRequest> = Collections.synchronizedList(mutableListOf())
    val fetched: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun get(url: String, headers: Map<String, String>) = SentRequest(url, null, headers).also { sent += it }.let(answer)
    override fun post(url: String, body: String, headers: Map<String, String>) = SentRequest(url, body, headers).also { sent += it }.let(answer)
    override fun bytes(url: String) = file(url).also { fetched += url }

    companion object {
        /** The answers in turn, the last one again and again. */
        fun inTurn(vararg responses: HttpHelper.PageResponse): FakeOpenSubtitlesTransport {
            var count = 0
            return FakeOpenSubtitlesTransport({ responses.getOrElse(count++) { responses.last() } })
        }

        /** A client without rate limit and pauses, which keeps the pauses it was asked for in [pauses]. */
        fun client(
            transport: OpenSubtitlesTransport,
            key: String? = "key",
            credentials: Pair<String, String>? = "user" to "password",
            pauses: MutableList<Duration> = mutableListOf(),
            clock: () -> Instant = Instant::now,
            rateLimiter: io.github.resilience4j.ratelimiter.RateLimiter = TestHosters.noRateLimit("opensubtitles-test"),
        ) = OpenSubtitles({ key }, transport, rateLimiter, { pauses += it }, { credentials }, clock)
    }
}
