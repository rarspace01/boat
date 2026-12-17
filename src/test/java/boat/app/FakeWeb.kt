package boat.app

import boat.core.HttpHelper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The internet of the Spring tests: answers the urls boat calls (hosters, search engines, TMDB, TVDB) from the routes
 * a test sets with [on], everything else gets a 404. Every request is kept in [requests].
 */
class FakeWeb : HttpHelper() {

    data class Request(val url: String, val body: String? = null, val headers: Map<String, String>? = null)

    private class Route(val matches: (String) -> Boolean, val answer: (Request) -> PageResponse)

    val requests = CopyOnWriteArrayList<Request>()
    private val routes = CopyOnWriteArrayList<Route>()

    /** Answers the urls which contain [urlPart] with [answer], status 200. A later route wins over an earlier one. */
    fun on(urlPart: String, answer: (Request) -> String) {
        routes += Route({ it.contains(urlPart) }) { PageResponse(200, answer(it)) }
    }

    /** Answers the urls which contain [urlPart] with [status] and no page. */
    fun onStatus(urlPart: String, status: Int) {
        routes += Route({ it.contains(urlPart) }) { PageResponse(status, "") }
    }

    fun requestsTo(urlPart: String): List<Request> = requests.filter { it.url.contains(urlPart) }

    fun reset() {
        routes.clear()
        requests.clear()
    }

    private fun answer(request: Request): PageResponse {
        requests += request
        return routes.lastOrNull { it.matches(request.url) }?.answer?.invoke(request) ?: PageResponse(404, "")
    }

    // like HttpHelper: the page only for a success
    private fun page(request: Request): String = answer(request).let { if (it.status in 200..299) it.page else "" }

    override fun getPage(url: String): String = page(Request(url))

    override fun getPage(url: String, timeout: Int): String = page(Request(url))

    override fun getPage(url: String, body: String?, headers: Map<String, String>?): String = page(Request(url, body, headers))

    override fun getPage(url: String, body: String?, headers: Map<String, String>?, timeout: Int): String = page(Request(url, body, headers))

    override fun getPageWithCookies(url: String, cookies: String, timeout: Int): String = page(Request(url))

    override fun getPageResponse(url: String): PageResponse = answer(Request(url))

    override fun postPageResponse(url: String, body: String, headers: Map<String, String>): PageResponse =
        answer(Request(url, body, headers))

    override fun getBinary(url: String, timeout: Int, headers: Map<String, String>): BinaryResponse =
        answer(Request(url, headers = headers)).let { BinaryResponse(it.status, it.page.toByteArray()) }

    override fun isBlockedByBotCheck(url: String): Boolean = false
}
