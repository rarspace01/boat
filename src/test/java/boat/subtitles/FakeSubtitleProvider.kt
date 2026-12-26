package boat.subtitles

import boat.core.HttpHelper
import java.util.Collections

/** A provider which answers with [byHash] and [byId] and keeps what it was asked, its files are [files] by their url. */
internal class FakeSubtitleProvider(
    override val name: String,
    var byHash: (Collection<String>) -> SubtitleSearch = { SubtitleSearch.Found(emptyList()) },
    var byId: (SubtitleQuery, Collection<String>) -> SubtitleSearch = { _, _ -> SubtitleSearch.Found(emptyList()) },
    var files: (String) -> Fetched = { Fetched.File("1\n00:00:01,000 --> 00:00:02,000\nHello\n".toByteArray()) },
) : SubtitleProvider {
    /** "hash:en,de" and "id:en" in turn. */
    val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val fetched: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun searchByHash(hash: String, size: Long, languages: Collection<String>): SubtitleSearch {
        asked += "hash:" + languages.joinToString(",")
        return byHash(languages)
    }

    override fun searchById(query: SubtitleQuery, languages: Collection<String>): SubtitleSearch {
        asked += "id:" + languages.joinToString(",")
        return byId(query, languages)
    }

    override fun fetch(url: String): Fetched = files(url).also { fetched += url }

    /** A subtitle of this provider at "https://<name>/<id>". */
    fun match(language: String, id: String, hashMatch: Boolean, release: String? = null, downloads: Int = 0) =
        SubtitleMatch(language, release, false, false, downloads, hashMatch, fileId = null, feature = null, provider = name, url = "https://$name/$id")
}

/** Answers the GETs and POSTs of a provider with [answer] and the files with [file], and keeps what was sent, also by several threads. */
internal class FakeProviderTransport(
    private val answer: (SentRequest) -> HttpHelper.PageResponse,
    private val file: (String) -> HttpHelper.BinaryResponse? = { null },
) : ProviderTransport {
    val sent: MutableList<SentRequest> = Collections.synchronizedList(mutableListOf())
    val fetched: MutableList<String> = Collections.synchronizedList(mutableListOf())

    override fun get(url: String, headers: Map<String, String>) = SentRequest(url, null, headers).also { sent += it }.let(answer)
    override fun post(url: String, body: String, headers: Map<String, String>) = SentRequest(url, body, headers).also { sent += it }.let(answer)
    override fun bytes(url: String, headers: Map<String, String>) = file(url).also { fetched += url }
}
