package boat.search.engines

import boat.core.HttpUser
import boat.search.SearchHit
import boat.core.Formatting
import boat.releases.ReleaseNames
import boat.search.TorrentSearchEngine
import boat.core.HttpHelper
import boat.core.LoggerDelegate
import org.springframework.stereotype.Component
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.function.Consumer

@Component
class LimeTorrents internal constructor(httpHelper: HttpHelper) : HttpUser(httpHelper), TorrentSearchEngine {

    companion object {
        private val hashInTorrentLinkPattern = Regex("/torrent/([A-Fa-f0-9]{40})")
        private val logger by LoggerDelegate()
    }

    override fun searchTorrents(searchName: String): List<SearchHit> {
        // only the first page (the best seeded torrents), the site is too slow to read further ones
        return parseTorrentsOnResultPage(httpHelper.getPage(buildSearchUrl(searchName)), searchName)
    }

    private fun buildSearchUrl(searchName: String): String {
        val encodedSearch = URLEncoder.encode(searchName, StandardCharsets.UTF_8)
        return String.format("%s/search/all/%s/seeds/1/", baseUrl, encodedSearch)
    }

    override fun getBaseUrl(): String {
        return "https://limetorrents.fun"
    }

    private fun parseTorrentsOnResultPage(pageContent: String, searchName: String): List<SearchHit> {
        val torrentList = ArrayList<SearchHit>()
        val doc = Jsoup.parse(pageContent)
        val torrentListOnPage = doc.select(".table2 tr:has(td)")
        if (torrentListOnPage.isEmpty()) {
            return torrentList
        }
        torrentListOnPage.forEach(Consumer { torrentElement: Element ->
            val name = torrentElement.getElementsByClass("tt-name").first()?.text() ?: ""
            // the link to the torrent file holds the hash: http://itorrents.net/torrent/<hash>.torrent?title=...
            val torrentHash = torrentElement.getElementsByClass("tt-name").first()
                ?.getElementsByAttributeValueContaining("href", "itorrents")?.first()?.attr("href")
                ?.let { hashInTorrentLinkPattern.find(it)?.groupValues?.get(1) }
            val hit = SearchHit(
                source = toString(),
                name = name,
                magnetUri = if (torrentHash != null) ReleaseNames.buildMagnetUriFromHash(torrentHash.lowercase(), name) else "",
            )
            // without its numbers the hit is still listed, the tracker can tell its seeders
            val withNumbers = try {
                val sizeInMB = ReleaseNames.extractTorrentSizeFromString(torrentElement.getElementsByClass("tdnormal")[1].text())
                hit.copy(
                    seeder = torrentElement.getElementsByClass("tdseed").first()!!.text().replace("[,.]".toRegex(), "").toInt(),
                    leecher = torrentElement.getElementsByClass("tdleech").first()!!.text().replace("[,.]".toRegex(), "").toInt(),
                    sizeInMB = sizeInMB,
                    size = Formatting.humanReadableByteCountBinary((sizeInMB * 1024.0 * 1024.0).toLong()),
                )
            } catch (exception: Exception) {
                logger.error("parsing exception", exception)
                hit
            }
            torrentList.add(withNumbers)
        })
        return torrentList
    }

    override fun toString(): String {
        return "LiT"
    }
}