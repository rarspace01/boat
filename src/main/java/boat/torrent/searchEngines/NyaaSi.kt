package boat.torrent.searchEngines

import boat.torrent.HttpUser
import boat.torrent.SearchHit
import boat.torrent.Formatting
import boat.torrent.ReleaseNames
import boat.torrent.TorrentSearchEngine
import boat.utilities.HttpHelper
import org.springframework.stereotype.Component
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.function.Consumer
import java.util.stream.Collectors

@Component
class NyaaSi internal constructor(httpHelper: HttpHelper) : HttpUser(httpHelper), TorrentSearchEngine {

    override fun searchTorrents(searchName: String): List<SearchHit> {
        // only the first page (the best seeded torrents), every further one takes as long again
        return parseTorrentsOnResultPage(httpHelper.getPage(buildSearchUrl(searchName)), searchName)
    }

    private fun buildSearchUrl(searchName: String): String {
        return String.format(
            "%s/?f=0&c=0_0&q=%s&s=seeders&o=desc&p=1", baseUrl,
            URLEncoder.encode(searchName, StandardCharsets.UTF_8)
        )
    }

    override fun getBaseUrl(): String {
        return "https://nyaa.si"
    }

    private fun parseTorrentsOnResultPage(pageContent: String, searchName: String): List<SearchHit> {
        val torrentList = ArrayList<SearchHit>()
        try {
            val doc = Jsoup.parse(pageContent)
            val torrentListOnPage = doc.select(".torrent-list > tbody > tr")
            if (torrentListOnPage.isNotEmpty()) {
                torrentList += SearchHits.parseEach(this, torrentListOnPage) { torrent ->
                    val tempTorrent = SearchHit(toString())
                    val attributesOnTableRecord = torrent.attributes()
                    if (torrent.childNodeSize() > 0) {
                        torrent.children().forEach(Consumer { element: Element ->
                            if (element.getElementsByTag("a").isNotEmpty()
                                && getTorrentTitle(element).isNotEmpty()
                            ) {
                                //extract name
                                tempTorrent.name = getTorrentTitle(element)
                            }
                            if (attributesOnTableRecord.size() > 0 && "success" == attributesOnTableRecord["class"]) {
                                tempTorrent.isVerified = true
                            }
                            if (elementContainsMagnetUri(element)) {
                                //extract magneturi
                                tempTorrent.magnetUri = getMagnetUri(element)
                            }
                            if (element.text().contains("MiB") || element.text().contains("GiB")) {
                                tempTorrent.size = Formatting.cleanNumberString(element.text().trim { it <= ' ' })
                                tempTorrent.sizeInMB = ReleaseNames.extractTorrentSizeFromString(tempTorrent)
                            }
                        })
                    }
                    val index = torrent.children().size - 3
                    if (index > 0) {
                        tempTorrent.seeder = Formatting.cleanNumberString(torrent.children()[index].text()).toInt()
                        tempTorrent.leecher = Formatting.cleanNumberString(torrent.children()[index + 1].text()).toInt()
                    }

                    tempTorrent
                }
            }
        } catch (exception: Exception) {
            SearchHits.logUnreadablePage(this, pageContent, exception)
        }
        return torrentList
    }

    private fun getMagnetUri(metaElement: Element): String {
        return metaElement.getElementsByTag("a").stream()
            .filter { element: Element -> element.attributes()["href"].contains("magnet") }
            .map { element: Element -> element.attributes()["href"].trim { it <= ' ' } }.collect(Collectors.joining(""))
    }

    private fun elementContainsMagnetUri(metaElement: Element): Boolean {
        return metaElement.getElementsByTag("a").stream().anyMatch { element: Element -> element.attributes()["href"].contains("magnet") }
    }

    private fun getTorrentTitle(metaElement: Element): String {
        val elementsByTag = metaElement.getElementsByTag("a")
        return elementsByTag.stream()
            .filter { element: Element -> !element.attributes()["href"].contains("magnet") }
            .filter { element: Element -> !element.attributes()["href"].contains("comment") }
            .filter { element: Element -> element.attributes()["href"].contains("/view/") }
            .filter { element: Element -> element.text().trim { it <= ' ' }.isNotEmpty() }
            .map { element: Element -> element.text().trim { it <= ' ' } }.collect(Collectors.joining())
    }

    override fun toString(): String {
        return "N"
    }
}