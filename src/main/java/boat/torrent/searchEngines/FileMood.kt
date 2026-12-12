package boat.torrent.searchEngines

import boat.torrent.HttpUser
import boat.torrent.SearchHit
import boat.torrent.ReleaseNames
import boat.torrent.TorrentSearchEngine
import boat.utilities.HttpHelper
import org.springframework.stereotype.Component
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

@Component
class FileMood internal constructor(httpHelper: HttpHelper) : HttpUser(httpHelper), TorrentSearchEngine {


    override fun searchTorrents(searchName: String): List<SearchHit> {
        val encodedSearch = URLEncoder.encode("${searchName.lowercase()} in:title", StandardCharsets.UTF_8)
        // the search wants to be called from the site
        val page = httpHelper.getPage("$baseUrl/result?q=$encodedSearch", body = null, headers = mapOf("Referer" to "$baseUrl/"))
        return SearchHits.parseEach(this, Jsoup.parse(page).select("table > tbody > tr:has(a.btn-success)")) { row: Element -> parse(row) }
    }

    private fun parse(row: Element): SearchHit? {
        val link = row.selectFirst("a") ?: return null
        val hash = Regex("[A-Fa-f0-9]{40}").find(link.attr("href"))?.value ?: return null
        val torrent = SearchHit(toString())
        torrent.name = link.attr("title").trim()
        torrent.magnetUri = ReleaseNames.buildMagnetUriFromHash(hash.lowercase(), torrent.name)
        torrent.size = row.selectFirst("td.dn-size")?.text()?.replace(' ', ' ') ?: ""
        torrent.sizeInMB = ReleaseNames.extractTorrentSizeFromString(torrent)
        // "seeders/leechers"
        val peers = row.selectFirst("td.dn-status")?.text()?.split("/") ?: emptyList()
        torrent.seeder = peers.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
        torrent.leecher = peers.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
        return torrent
    }

    override fun getBaseUrl(): String {
        return "https://filemood.com"
    }

    override fun toString(): String {
        return "FM"
    }
}
