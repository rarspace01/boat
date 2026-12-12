package boat.search.engines

import boat.core.HttpUser
import boat.search.SearchHit
import boat.core.Formatting
import boat.search.TorrentSearchEngine
import boat.core.HttpHelper
import org.springframework.stereotype.Component
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

@Component
class NekoBT internal constructor(httpHelper: HttpHelper) : HttpUser(httpHelper), TorrentSearchEngine {

    override fun searchTorrents(searchName: String): List<SearchHit> {
        val encodedSearch = URLEncoder.encode(searchName, StandardCharsets.UTF_8)
        // a torznab API, it answers with RSS
        val xml = httpHelper.getPage("$baseUrl/api/torznab/api?t=search&q=$encodedSearch&limit=100")
        return SearchHits.parseEach(this, Jsoup.parse(xml, "", Parser.xmlParser()).select("rss > channel > item")) { item: Element -> parse(item) }
    }

    private fun parse(item: Element): SearchHit? {
        val name = item.selectFirst("title")?.text() ?: return null
        val magnetUri = item.selectFirst("enclosure")?.attr("url")?.takeIf { it.startsWith("magnet:") } ?: return null
        val sizeInBytes = item.selectFirst("size")?.text()?.toLongOrNull() ?: 0L
        return SearchHit(
            source = toString(),
            name = name,
            magnetUri = magnetUri,
            size = Formatting.humanReadableByteCountBinary(sizeInBytes),
            sizeInMB = sizeInBytes / 1024.0 / 1024.0,
            seeder = item.selectFirst("[name=seeders]")?.attr("value")?.toIntOrNull() ?: 0,
            leecher = item.selectFirst("[name=leechers]")?.attr("value")?.toIntOrNull() ?: 0,
        )
    }

    override fun getBaseUrl(): String {
        return "https://nekobt.to"
    }

    override fun toString(): String {
        return "NB"
    }
}
