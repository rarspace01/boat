package boat.torrent.searchEngines

import boat.torrent.HttpUser
import boat.torrent.Torrent
import boat.torrent.TorrentHelper
import boat.torrent.TorrentSearchEngine
import boat.utilities.HttpHelper
import boat.utilities.LoggerDelegate
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class Kat internal constructor(httpHelper: HttpHelper) : HttpUser(httpHelper), TorrentSearchEngine {
    companion object {
        private val logger by LoggerDelegate()
    }

    override fun searchTorrents(searchName: String): List<Torrent> {
        try {
            return parseTorrentsOnResultPage(httpHelper.getPage(buildSearchUrl(searchName)))
        } catch (e: Exception) {
            logger.error("Error during torrent search", e)
            return emptyList()
        }
    }

    private fun buildSearchUrl(searchName: String): String {
        return String.format("%s/search/?q=%s", baseUrl, URLEncoder.encode(searchName, StandardCharsets.UTF_8))
    }

    override fun getBaseUrl(): String {
        return "https://kickass.torrentbay.st"
    }

    private fun parseTorrentsOnResultPage(pageContent: String): List<Torrent> {
        val doc = Jsoup.parse(pageContent)
        return doc.select("table.data > tbody > tr:has(a[href^=\"magnet:?xt=\"])").map { torrentElement: Element ->
            // columns: name, size, uploader, age, seeders, leechers
            val tempTorrent = Torrent(toString())
            tempTorrent.name = torrentElement.selectFirst("a.cellMainLink")?.text() ?: ""
            tempTorrent.magnetUri = torrentElement.selectFirst("a[href^=\"magnet:?xt=\"]")?.attr("href")?.trim() ?: ""
            tempTorrent.size = torrentElement.selectFirst("td:nth-child(2)")?.text()?.replace('\u00a0', ' ') ?: ""
            tempTorrent.sizeInMB = TorrentHelper.extractTorrentSizeFromString(tempTorrent)
            tempTorrent.seeder = TorrentHelper.cleanNumberString(
                torrentElement.selectFirst("td:nth-child(5)")?.text() ?: ""
            ).toIntOrNull() ?: 0
            tempTorrent.leecher = TorrentHelper.cleanNumberString(
                torrentElement.selectFirst("td:nth-child(6)")?.text() ?: ""
            ).toIntOrNull() ?: 0
            tempTorrent
        }
    }

    override fun toString(): String {
        return "K"
    }
}