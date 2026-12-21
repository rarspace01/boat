package boat.subtitles

import boat.core.HttpHelper
import boat.core.LoggerDelegate
import io.github.resilience4j.ratelimiter.RateLimiter
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The subtitles of BSPlayer (bsplayer-subtitles.com) by the hash of a video, the one of OpenSubtitles with the size of
 * the file: a SOAP api without an account (the player logs in with an empty user) and without a daily limit. Its
 * subtitles were uploaded by the users of the player with the hash of their file, so they are hash matches.
 *
 * The api only answers on plain http (the certificate of its https is not valid), nothing secret is sent. The session
 * it hands out is kept for a while and taken again when an answer says it isn't valid anymore. Two requests a second.
 */
internal class BsPlayerSubtitles(
    private val transport: ProviderTransport,
    private val rateLimiter: RateLimiter = SubtitleProviders.rateLimiter(SubtitleProviders.BSPLAYER, REQUESTS_PER_SECOND),
    private val clock: () -> Instant = Instant::now,
) : SubtitleProvider {
    constructor(httpHelper: HttpHelper) : this(ProviderTransport.of(httpHelper))

    override val name = SubtitleProviders.BSPLAYER

    private class Session(val handle: String, val host: String, val since: Instant)

    @Volatile
    private var session: Session? = null

    /** The host asked next, the next one when one doesn't answer. */
    private val hostIndex = AtomicInteger()

    override fun searchByHash(hash: String, size: Long, languages: Collection<String>): SubtitleSearch {
        val wanted = languages.mapNotNull { language -> code(language)?.let { it to language } }.toMap()
        if (wanted.isEmpty() || size <= 0) return SubtitleSearch.Found(emptyList())
        fun parameters(handle: String) = "<handle>${escape(handle)}</handle><movieHash>${escape(hash.lowercase())}</movieHash><movieSize>$size</movieSize>" +
                "<languageId>${escape(wanted.keys.sorted().joinToString(","))}</languageId><imdbId>*</imdbId>"
        // a session which isn't valid anymore is taken again once
        repeat(2) { attempt ->
            val current = session?.takeIf { Duration.between(it.since, clock()) < SESSION_RENEWAL } ?: logIn()
                ?: return SubtitleSearch.Failed("BSPlayer didn't hand out a session")
            val response = call(current.host, "searchSubtitles", parameters(current.handle))
            if (response == null) {
                // the next search logs in on the next server
                session = null
                hostIndex.incrementAndGet()
                return SubtitleSearch.Failed("no answer from BSPlayer")
            }
            when (val answer = parseSearch(response.page)) {
                null -> return SubtitleSearch.Failed("the answer of BSPlayer can't be read (HTTP ${response.status})")
                is Answer.Matches -> return SubtitleSearch.Found(answer.items.mapNotNull { match(it, wanted) })
                Answer.SessionInvalid -> {
                    session = null
                    if (attempt > 0) return SubtitleSearch.Failed("BSPlayer refused its own session")
                }
            }
        }
        return SubtitleSearch.Failed("BSPlayer refused its own session")
    }

    override fun fetch(url: String): Fetched {
        if (!isBsPlayerUrl(url)) return Fetched.Failed("$url isn't a file of BSPlayer")
        if (!rateLimiter.acquirePermission()) return Fetched.Failed("gave up waiting for the turn of a request to BSPlayer")
        val response = transport.bytes(url, mapOf("User-Agent" to DOWNLOAD_USER_AGENT)) ?: return Fetched.Failed("no answer from BSPlayer")
        return when (response.status) {
            200 -> {
                val bytes = runCatching { gunzipIfNeeded(response.body) }.getOrNull() ?: return Fetched.Failed("the subtitle of BSPlayer can't be unpacked")
                // the api answers an error with a page saying "500"
                if (bytes.isEmpty() || bytes.contentEquals("500".toByteArray())) Fetched.Gone else Fetched.File(bytes)
            }
            404, 410 -> Fetched.Gone
            else -> Fetched.Failed("BSPlayer answered the download with HTTP ${response.status}")
        }
    }

    /**
     * A session of the next server which hands one out. At most [MAX_HOSTS_PER_LOGIN] are tried: a server which
     * doesn't answer costs its timeout, and the names of the servers are one machine (one which doesn't answer an
     * address mostly doesn't answer the others either); the next search goes on with the next one.
     */
    private fun logIn(): Session? {
        repeat(MAX_HOSTS_PER_LOGIN) {
            val host = HOSTS[Math.floorMod(hostIndex.get(), HOSTS.size)]
            val response = call(host, "logIn", "<username></username><password></password><AppID>$APP_ID</AppID>")
            val handle = response?.let { parseLogin(it.page) }
            if (handle != null) return Session(handle, host, clock()).also { session = it }
            logger.info("BSPlayer {} didn't hand out a session (HTTP {}), asking the next server", host, response?.status)
            hostIndex.incrementAndGet()
        }
        return null
    }

    private fun call(host: String, function: String, parameters: String): HttpHelper.PageResponse? {
        if (!rateLimiter.acquirePermission()) return null
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Content-Type" to "text/xml; charset=utf-8",
            "SOAPAction" to "\"$NAMESPACE#$function\"",
        )
        return transport.post("http://$host/v1.php", envelope(function, parameters), headers).takeIf { it.status != 0 }
    }

    private fun match(item: Map<String, String>, wanted: Map<String, String>): SubtitleMatch? {
        val url = item["subDownloadLink"]?.takeIf(::isBsPlayerUrl) ?: return null
        val language = wanted[item["subLang"]?.lowercase()] ?: return null
        val name = item["subName"]
        val season = item["season"]?.toIntOrNull()
        val episode = item["episode"]?.toIntOrNull()
        val feature = item["movieName"]?.let { title ->
            if (season != null && episode != null && episode > 0) String.format(java.util.Locale.ROOT, "%s S%02dE%02d", title, season, episode) else title
        }
        return SubtitleMatch(
            language = language,
            release = name?.substringBeforeLast('.'),
            hearingImpaired = false,
            foreignPartsOnly = false,
            downloadCount = 0,
            hashMatch = true,
            fileId = null,
            feature = feature,
            provider = this@BsPlayerSubtitles.name,
            url = url,
        )
    }

    internal sealed interface Answer {
        /** [items] the fields of each subtitle, by their names. */
        data class Matches(val items: List<Map<String, String>>) : Answer
        data object SessionInvalid : Answer
    }

    companion object {
        private val logger by LoggerDelegate()

        internal const val REQUESTS_PER_SECOND = 2L
        internal const val MAX_HOSTS_PER_LOGIN = 1
        private const val NAMESPACE = "http://api.bsplayer-subtitles.com/v1.php"
        private const val APP_ID = "BSPlayer v2.67"
        private const val USER_AGENT = "BSPlayer/2.x (1022.12360)"
        private const val DOWNLOAD_USER_AGENT = "Mozilla/4.0 (compatible; Synapse)"
        private val SESSION_RENEWAL: Duration = Duration.ofMinutes(10)
        private const val MAX_SUBTITLE_BYTES = 16 * 1024 * 1024

        /** The servers of the api, all answer the same. */
        internal val HOSTS = listOf("s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8").map { "$it.api.bsplayer-subtitles.com" }

        /** The two letter codes BSPlayer has subtitles in, with its codes (mostly the bibliographic ones of ISO 639-2). */
        private val CODES = mapOf(
            "ar" to "ara", "bg" to "bul", "cs" to "cze", "da" to "dan", "de" to "ger", "el" to "ell", "en" to "eng",
            "es" to "spa", "fi" to "fin", "fr" to "fre", "hu" to "hun", "it" to "ita", "ja" to "jpn", "ko" to "kor",
            "nl" to "dut", "pl" to "pol", "pt" to "por", "ro" to "rum", "ru" to "rus", "sv" to "swe", "tr" to "tur",
            "uk" to "ukr", "zh" to "chi",
        )

        /** The code BSPlayer has for the two letter [language], null if it has no subtitles in it. */
        internal fun code(language: String): String? = CODES[language.lowercase()]

        internal fun isBsPlayerUrl(url: String): Boolean = runCatching { java.net.URI(url) }.getOrNull()
            ?.takeIf { it.scheme == "http" || it.scheme == "https" }?.host?.lowercase()
            ?.let { it == "bsplayer-subtitles.com" || it.endsWith(".bsplayer-subtitles.com") } == true

        internal fun envelope(function: String, parameters: String) =
            """<?xml version="1.0" encoding="UTF-8"?><SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/" """ +
                    """xmlns:SOAP-ENC="http://schemas.xmlsoap.org/soap/encoding/" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" """ +
                    """xmlns:xsd="http://www.w3.org/2001/XMLSchema" xmlns:ns1="$NAMESPACE"><SOAP-ENV:Body """ +
                    """SOAP-ENV:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><ns1:$function>$parameters</ns1:$function>""" +
                    "</SOAP-ENV:Body></SOAP-ENV:Envelope>"

        private fun escape(value: String) =
            value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

        /** The session of the answer of `logIn`, null if it handed out none. */
        internal fun parseLogin(xml: String): String? {
            val result = document(xml)?.let { child(it, "return") } ?: return null
            if (!text(result, "status").equals("OK", ignoreCase = true)) return null
            return text(result, "data")?.takeIf { it.isNotBlank() }
        }

        /**
         * The answer of `searchSubtitles`, null if it isn't one. "402 Not found" is an answer without subtitles (with
         * one empty item), another code than 200 says the session isn't valid (anymore).
         */
        internal fun parseSearch(xml: String): Answer? {
            val result = document(xml)?.let { child(it, "return") } ?: return null
            val code = child(result, "result")?.let { text(it, "result") } ?: return null
            return when (code) {
                "200" -> Answer.Matches(children(child(result, "data"), "item").map { item ->
                    children(item).mapNotNull { field -> field.textContent?.trim()?.takeIf { it.isNotEmpty() }?.let { field.localName to it } }.toMap()
                })
                "402" -> Answer.Matches(emptyList())
                else -> Answer.SessionInvalid
            }
        }

        private fun gunzipIfNeeded(bytes: ByteArray): ByteArray {
            if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
            return GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                input.readNBytes(MAX_SUBTITLE_BYTES + 1).also { require(it.size <= MAX_SUBTITLE_BYTES) { "the subtitle is too large" } }
            }
        }

        /** The body of a SOAP answer; no DOCTYPE and no external entities, the answer comes over plain http. */
        private fun document(xml: String): Element? = runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
                setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
                isExpandEntityReferences = false
            }
            val root = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8))).documentElement
            // Envelope > Body > …Response
            children(child(root, "Body")).firstOrNull()
        }.getOrNull()

        private fun children(element: Element?, name: String? = null): List<Element> {
            val nodes = element?.childNodes ?: return emptyList()
            return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }.filter { name == null || it.localName == name }
        }

        private fun child(element: Element?, name: String): Element? = children(element, name).firstOrNull()

        private fun text(element: Element, name: String): String? = child(element, name)?.textContent?.trim()
    }
}
