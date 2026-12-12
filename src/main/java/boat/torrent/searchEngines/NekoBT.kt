package boat.torrent.searchEngines

import boat.torrent.HttpUser
import boat.torrent.SearchHit
import boat.torrent.Formatting
import boat.torrent.TorrentSearchEngine
import boat.utilities.HttpHelper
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
        val torrent = SearchHit(toString())
        torrent.name = item.selectFirst("title")?.text() ?: return null
        torrent.magnetUri = item.selectFirst("enclosure")?.attr("url")?.takeIf { it.startsWith("magnet:") } ?: return null
        val sizeInBytes = item.selectFirst("size")?.text()?.toLongOrNull() ?: 0L
        torrent.size = Formatting.humanReadableByteCountBinary(sizeInBytes)
        torrent.sizeInMB = sizeInBytes / 1024.0 / 1024.0
        torrent.seeder = item.selectFirst("[name=seeders]")?.attr("value")?.toIntOrNull() ?: 0
        torrent.leecher = item.selectFirst("[name=leechers]")?.attr("value")?.toIntOrNull() ?: 0
        return torrent
    }

    override fun getBaseUrl(): String {
        return "https://nekobt.to"
    }

    override fun toString(): String {
        return "NB"
    }
}
