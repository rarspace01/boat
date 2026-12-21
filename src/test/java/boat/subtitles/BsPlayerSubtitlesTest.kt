package boat.subtitles

import boat.core.HttpHelper
import boat.hoster.TestHosters
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import java.util.zip.GZIPOutputStream

internal class BsPlayerSubtitlesTest {

    private fun envelope(body: String) =
        """<?xml version="1.0" encoding="UTF-8"?><SOAP-ENV:Envelope xmlns:SOAP-ENV="http://schemas.xmlsoap.org/soap/envelope/" """ +
                """xmlns:ns1="http://api.bsplayer-subtitles.com/v1.php" xmlns:xsd="http://www.w3.org/2001/XMLSchema" """ +
                """xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><SOAP-ENV:Body>$body</SOAP-ENV:Body></SOAP-ENV:Envelope>"""

    private fun login(handle: String) = envelope(
        """<ns1:logInResponse><return xsi:type="ns1:SubtitlesResult"><result xsi:type="xsd:string">200</result>""" +
                """<status xsi:type="xsd:string">OK</status><data xsi:type="xsd:string">$handle</data></return></ns1:logInResponse>"""
    )

    private fun search(code: String, vararg items: String) = envelope(
        """<ns1:searchSubtitlesResponse><return xsi:type="ns1:SearchResult"><result xsi:type="ns1:SubtitlesResult">""" +
                """<result xsi:type="xsd:string">$code</result><status xsi:type="xsd:string">x</status><data>0</data></result>""" +
                """<data>${items.joinToString("")}</data></return></ns1:searchSubtitlesResponse>"""
    )

    private fun item(id: Int, language: String, link: String = "http://s1.api.bsplayer-subtitles.com/download.php?id=$id") =
        """<item><subID>$id</subID><subDownloadLink>$link</subDownloadLink><subLang>$language</subLang>""" +
                """<subName>Dobi.S01E02.720p.WEB-GRP.srt</subName><subFormat>srt</subFormat><movieName>Dobi</movieName>""" +
                """<season>1</season><episode>2</episode></item>"""

    private val notFound = search("402", "<item><subID>0</subID><subDownloadLink/><subLang/></item>")

    private var searchAnswers = mutableListOf(search("200", item(1, "eng"), item(2, "ger"), item(3, "fre")))
    private var now = Instant.parse("2026-12-20T12:00:00Z")

    private var logins = 0

    private val transport: FakeProviderTransport = FakeProviderTransport({ request ->
        val body = request.body.orEmpty()
        when {
            "<ns1:logIn>" in body -> HttpHelper.PageResponse(200, login("h${logins++}"))
            "<ns1:searchSubtitles>" in body -> HttpHelper.PageResponse(200, if (searchAnswers.size > 1) searchAnswers.removeAt(0) else searchAnswers.first())
            else -> HttpHelper.PageResponse(500, "")
        }
    }, { url -> fileAnswer(url) })

    private var fileAnswer: (String) -> HttpHelper.BinaryResponse? = { HttpHelper.BinaryResponse(200, gzip("1\n00:00:01,000 --> 00:00:02,000\nHallo\n")) }

    private fun transportLogins(): Int = transport.sent.count { "<ns1:logIn>" in it.body.orEmpty() }

    private val bsPlayer = BsPlayerSubtitles(transport, TestHosters.noRateLimit("bsplayer-test"), { now })

    private fun gzip(text: String): ByteArray = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }.toByteArray()

    private fun searches() = transport.sent.filter { "<ns1:searchSubtitles>" in it.body.orEmpty() }

    @Test
    fun `should find the hash matches in the languages asked for`() {
        val search = bsPlayer.searchByHash("8E245D9679D31E12", 12_909_756, listOf("en", "de", "xx")) as SubtitleSearch.Found

        assertThat(search.matches.map { it.language }).containsExactly("en", "de")
        assertThat(search.matches).allMatch { it.hashMatch && it.provider == "bsplayer" && it.fileId == null && it.downloadable }
        assertThat(search.matches.first().url).isEqualTo("http://s1.api.bsplayer-subtitles.com/download.php?id=1")
        assertThat(search.matches.first().release).isEqualTo("Dobi.S01E02.720p.WEB-GRP")
        assertThat(search.matches.first().feature).isEqualTo("Dobi S01E02")
        val sent = searches().single()
        assertThat(sent.url).isEqualTo("http://s1.api.bsplayer-subtitles.com/v1.php")
        assertThat(sent.headers["SOAPAction"]).isEqualTo("\"http://api.bsplayer-subtitles.com/v1.php#searchSubtitles\"")
        // its own codes, the hash in lower case, and the session it handed out
        assertThat(sent.body).contains("<handle>h0</handle>", "<movieHash>8e245d9679d31e12</movieHash>", "<movieSize>12909756</movieSize>",
            "<languageId>eng,ger</languageId>")
    }

    @Test
    fun `should keep the session for a while and take a new one when it isn't valid anymore`() {
        searchAnswers = mutableListOf(notFound, notFound, search("401"), notFound)

        assertThat((bsPlayer.searchByHash("a", 100, listOf("en")) as SubtitleSearch.Found).matches).isEmpty()
        bsPlayer.searchByHash("b", 100, listOf("en"))
        assertThat(transportLogins()).isEqualTo(1)

        // refused: logged in again and asked again
        assertThat(bsPlayer.searchByHash("c", 100, listOf("en"))).isInstanceOf(SubtitleSearch.Found::class.java)
        assertThat(transportLogins()).isEqualTo(2)

        now = now.plus(Duration.ofMinutes(11))
        bsPlayer.searchByHash("d", 100, listOf("en"))
        assertThat(transportLogins()).isEqualTo(3)
    }

    @Test
    fun `should ask the next server in the next search when one doesn't answer`() {
        val down = FakeProviderTransport({ request ->
            if ("s1." in request.url) HttpHelper.PageResponse(0, "") else HttpHelper.PageResponse(200, if ("logIn" in request.body.orEmpty()) login("x") else notFound)
        })
        val client = BsPlayerSubtitles(down, TestHosters.noRateLimit("bsplayer-test-down"), { now })

        assertThat(client.searchByHash("a", 100, listOf("en"))).isInstanceOf(SubtitleSearch.Failed::class.java)
        assertThat(client.searchByHash("a", 100, listOf("en"))).isInstanceOf(SubtitleSearch.Found::class.java)
        assertThat(down.sent.map { it.url.substringAfter("//").substringBefore('.') }).containsExactly("s1", "s2", "s2")
    }

    @Test
    fun `should try one server for a session, the next search the one after it`() {
        val down = FakeProviderTransport({ HttpHelper.PageResponse(0, "") })
        val client = BsPlayerSubtitles(down, TestHosters.noRateLimit("bsplayer-test-all-down"), { now })

        assertThat(client.searchByHash("a", 100, listOf("en"))).isInstanceOf(SubtitleSearch.Failed::class.java)
        assertThat(client.searchByHash("a", 100, listOf("en"))).isInstanceOf(SubtitleSearch.Failed::class.java)

        // each server that doesn't answer costs its timeout: not all eight for every search, they are one machine
        assertThat(down.sent.map { it.url.substringAfter("//").substringBefore('.') }).containsExactly("s1", "s2")
    }

    @Test
    fun `should not ask for languages it has no subtitles in`() {
        assertThat((bsPlayer.searchByHash("a", 100, listOf("xx")) as SubtitleSearch.Found).matches).isEmpty()
        assertThat(transport.sent).isEmpty()
        assertThat(BsPlayerSubtitles.code("de")).isEqualTo("ger")
        assertThat(BsPlayerSubtitles.code("cs")).isEqualTo("cze")
    }

    @Test
    fun `should leave out the links to other hosts and read no answer with a doctype`() {
        searchAnswers = mutableListOf(search("200", item(1, "eng", link = "http://example.com/x.srt")))
        assertThat((bsPlayer.searchByHash("a", 100, listOf("en")) as SubtitleSearch.Found).matches).isEmpty()

        val withEntity = """<?xml version="1.0"?><!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]>""" + login("&e;").substringAfter("?>")
        assertThat(BsPlayerSubtitles.parseLogin(withEntity)).isNull()
        assertThat(BsPlayerSubtitles.parseSearch("not xml")).isNull()
    }

    @Test
    fun `should unpack the subtitle and fetch only from BSPlayer`() {
        val fetched = bsPlayer.fetch("http://s1.api.bsplayer-subtitles.com/download.php?id=1") as Fetched.File
        assertThat(String(fetched.bytes)).contains("Hallo")

        fileAnswer = { HttpHelper.BinaryResponse(200, "500".toByteArray()) }
        assertThat(bsPlayer.fetch("http://s1.api.bsplayer-subtitles.com/download.php?id=2")).isEqualTo(Fetched.Gone)
        fileAnswer = { HttpHelper.BinaryResponse(200, "plain".toByteArray()) }
        assertThat(String((bsPlayer.fetch("http://s2.api.bsplayer-subtitles.com/d?id=3") as Fetched.File).bytes)).isEqualTo("plain")

        assertThat(bsPlayer.fetch("http://bsplayer-subtitles.com.example.org/x")).isInstanceOf(Fetched.Failed::class.java)
        assertThat(transport.fetched).hasSize(3)
    }
}
