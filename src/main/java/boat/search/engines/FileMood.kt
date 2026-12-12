package boat.search.engines

import boat.core.HttpUser
import boat.search.SearchHit
import boat.releases.ReleaseNames
import boat.search.TorrentSearchEngine
import boat.core.HttpHelper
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
        val name = link.attr("title").trim()
        val size = row.selectFirst("td.dn-size")?.text()?.replace(' ', ' ') ?: ""
        // "seeders/leechers"
        val peers = row.selectFirst("td.dn-status")?.text()?.split("/") ?: emptyList()
        return SearchHit(
            source = toString(),
            name = name,
            magnetUri = ReleaseNames.buildMagnetUriFromHash(hash.lowercase(), name),
            size = size,
            sizeInMB = ReleaseNames.extractTorrentSizeFromString(size),
            seeder = peers.getOrNull(0)?.trim()?.toIntOrNull() ?: 0,
            leecher = peers.getOrNull(1)?.trim()?.toIntOrNull() ?: 0,
        )
    }

    override fun getBaseUrl(): String {
        return "https://filemood.com"
    }

    override fun toString(): String {
        return "FM"
    }
}
