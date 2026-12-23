package boat.subtitles

import boat.core.HttpHelper
import boat.reencode.ProbeCache
import boat.reencode.ReencodeAnalysisService
import boat.reencode.StreamProbeResult
import com.mongodb.client.MongoClients
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.data.mongodb.core.MongoTemplate
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executor

internal class SubtitleLookupServiceTest {

    @TempDir
    lateinit var base: File

    private val match = """{"data":[{"attributes":{"language":"en","moviehash_match":true,"files":[{"file_id":7}]}}]}"""
    private val none = """{"data":[]}"""

    /** The answers of OpenSubtitles in turn, the last one again and again. */
    private var answers = listOf(HttpHelper.PageResponse(200, match))
    private val asked = mutableListOf<String>()
    private var now = Instant.parse("2026-12-20T12:00:00Z")

    private val openSubtitles = FakeOpenSubtitlesTransport.client(FakeOpenSubtitlesTransport({ request ->
        asked += request.url
        answers.getOrElse(asked.size - 1) { answers.last() }
    }))

    private val cache = SubtitleLookupCache(null)

    // runs right away instead of on a thread of its own, the hash is the name of the file
    private fun service(
        hash: (File) -> String? = { it.nameWithoutExtension },
        executor: Executor = Executor { it.run() },
        query: (String) -> SubtitleQuery? = { null },
        providers: List<SubtitleProvider> = emptyList(),
        client: OpenSubtitles = openSubtitles,
    ) = SubtitleLookupService(client, cache, executor, { now }, hash, query, providers = providers)

    private fun video(path: String) = File(base, path).apply { parentFile.mkdirs(); writeText("x") }.let { path }

    private fun done(service: SubtitleLookupService) = service.state as SubtitleLookupService.State.Done

    @Test
    fun `should look the videos up and only ask again for what changed or after a while`() {
        val first = video("Series-Shows/D/Dobi/e01.mkv")
        val second = video("Series-Shows/D/Dobi/e02.mkv")
        val service = service()

        assertThat(service.lookup(base, listOf(first, second, "Series-Shows/D/Dobi/gone.mkv"), listOf("en"))).isTrue()

        assertThat(asked).hasSize(2).allMatch { "moviehash_match=only" in it }
        assertThat(done(service).done).isEqualTo(3)
        assertThat(service.result(first, 1)?.matches?.map { it.fileId }).containsExactly(7L)

        service.lookup(base, listOf(first, second), listOf("en"))
        assertThat(asked).hasSize(2)
        assertThat(done(service).fromCache).isEqualTo(2)

        // another language, and a month later
        service.lookup(base, listOf(first), listOf("de"))
        now = now.plus(Duration.ofDays(31))
        service.lookup(base, listOf(second), listOf("en"))
        assertThat(asked).hasSize(4)
    }

    @Test
    fun `should look a video boat wrote its language into up by the hash and size it was released with`() {
        val path = video("Series-Shows/D/Dobi/tagged.mkv")
        val provider = object : SubtitleProvider {
            var searched: Pair<String, Long>? = null
            override val name = "test"
            override fun fetch(url: String): Fetched = Fetched.Failed("not asked")
            override fun searchByHash(hash: String, size: Long, languages: Collection<String>): SubtitleSearch {
                searched = hash to size
                return SubtitleSearch.Found(emptyList())
            }
        }
        val service = SubtitleLookupService(openSubtitles, cache, { it.run() }, { now }, { it.nameWithoutExtension }, providers = listOf(provider),
            original = { _, hash -> if (hash == "tagged") SpokenLanguages.Original("released", 4711) else null })

        service.lookup(base, listOf(path), listOf("de"))

        assertThat(asked.single()).contains("moviehash=released")
        assertThat(provider.searched).isEqualTo("released" to 4711L)
        assertThat(service.result(path, 1)).isNotNull()
    }

    @Test
    fun `should look several videos up at a time and tell how long hashing and asking took`() {
        val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
        val client = FakeOpenSubtitlesTransport.client(FakeOpenSubtitlesTransport({ request -> sent += request.url; HttpHelper.PageResponse(200, match) }))
        val videos = (1..20).map { video("Series-Shows/D/Dobi/e$it.mkv") }
        // the mount takes a while for each hash
        val slowHash: (File) -> String? = { Thread.sleep(100); it.nameWithoutExtension }
        val service = SubtitleLookupService(client, cache, { it.run() }, { now }, slowHash, { null }, workers = 4)

        val start = System.nanoTime()
        service.lookup(base, videos, listOf("en"))

        // one at a time it would take 2 s
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500))
        assertThat(sent).hasSize(20)
        assertThat(videos).allMatch { service.result(it, 1) != null }
        assertThat(done(service).done).isEqualTo(20)
        assertThat(done(service).hashMillis).isBetween(100L, 1000L)
        assertThat(done(service).searchMillis).isNotNull()
    }

    @Test
    fun `should ask for the hash matches and the subtitles of the episode with one request`() {
        val combined = """{"total_count":3,"data":[
            {"attributes":{"language":"en","moviehash_match":true,"files":[{"file_id":7}]}},
            {"attributes":{"language":"de","moviehash_match":false,"release":"Dobi.S01E01.WEB","files":[{"file_id":8}]}},
            {"attributes":{"language":"en","moviehash_match":false,"files":[{"file_id":9}]}}]}"""
        answers = listOf(HttpHelper.PageResponse(200, combined))
        val path = video("Series-Shows/D/Dobi {tvdb-1}/Season 1/Dobi.S01E01.mkv")
        val service = service(query = { SubtitleQueries.of(it) { "tt0000042" } })

        service.lookup(base, listOf(path), listOf("en", "de"))

        assertThat(asked).containsExactly(
            "https://api.opensubtitles.com/api/v1/subtitles?episode_number=1&languages=de,en&moviehash=dobi.s01e01&parent_imdb_id=42&season_number=1")
        // English has a hash match, its other subtitles aren't needed
        assertThat(service.result(path, 1)?.matches?.map { it.fileId to it.hashMatch }).containsExactly(7L to true, 8L to false)
    }

    @Test
    fun `should ask by the hash alone too when the answer was cut and a language has no hash match`() {
        val cutAnswer = """{"total_count":300,"data":[{"attributes":{"language":"en","moviehash_match":false,"files":[{"file_id":9}]}}]}"""
        answers = listOf(HttpHelper.PageResponse(200, cutAnswer), HttpHelper.PageResponse(200, match))
        val path = video("Movies/Kebi (2001) {tmdb-5}/Kebi.mkv")
        val service = service(query = { SubtitleQueries.of(it) { null } })

        service.lookup(base, listOf(path), listOf("en"))

        assertThat(asked).hasSize(2)
        assertThat(asked[0]).contains("moviehash=kebi", "tmdb_id=5").doesNotContain("moviehash_match")
        assertThat(asked[1]).contains("moviehash_match=only")
        assertThat(service.result(path, 1)?.matches?.map { it.fileId to it.hashMatch }).containsExactly(7L to true)
    }

    @Test
    fun `should look a video up again when the second search fails`() {
        val cutAnswer = """{"total_count":300,"data":[]}"""
        answers = listOf(HttpHelper.PageResponse(200, cutAnswer), HttpHelper.PageResponse(500, ""))
        val path = video("Movies/Kebi (2001) {tmdb-5}/Kebi.mkv")
        val service = service(query = { SubtitleQueries.of(it) { null } })

        service.lookup(base, listOf(path), listOf("en"))

        assertThat(done(service).failed).isEqualTo(1)
        assertThat(service.result(path, 1)).isNull()
    }

    @Test
    fun `should keep only the best few subtitles found by id`() {
        val releases = (1..12).joinToString(",") { """{"attributes":{"language":"de","download_count":$it,"release":"Dobi.S01E01.HDTV-X$it","files":[{"file_id":$it}]}}""" } +
                """,{"attributes":{"language":"de","download_count":0,"release":"Dobi.S01E01.1080p.WEB.h264-GRP","files":[{"file_id":99}]}}"""
        answers = listOf(HttpHelper.PageResponse(200, """{"total_count":13,"data":[$releases]}"""))
        val path = video("Series-Shows/D/Dobi {tmdb-1}/Season 1/Dobi.S01E01.1080p.WEB.h264-GRP.mkv")
        val service = service(query = { SubtitleQueries.of(it) { null } })

        service.lookup(base, listOf(path), listOf("de"))

        // the release of the video first, then the ones downloaded most
        assertThat(service.result(path, 1)?.matches?.map { it.fileId }).containsExactly(99L, 12L, 11L, 10L, 9L)
    }

    @Test
    fun `should not ask for a file which can't be hashed`() {
        val small = video("Movies/A/small.mkv")
        val service = service(hash = { null })

        service.lookup(base, listOf(small), listOf("en"))

        assertThat(asked).isEmpty()
        assertThat(service.result(small, 1)?.hash).isNull()
    }

    @Test
    fun `should go on after OpenSubtitles asked to slow down once`() {
        answers = listOf(HttpHelper.PageResponse(429, "", retryAfterSeconds = 3), HttpHelper.PageResponse(200, none))
        val service = service()

        service.lookup(base, listOf(video("Series-Shows/D/Dobi/e01.mkv"), video("Series-Shows/D/Dobi/e02.mkv")), listOf("en"))

        assertThat(asked).hasSize(3)
        assertThat(done(service).problem).isNull()
    }

    @Test
    fun `should stop when OpenSubtitles keeps refusing and keep what was found`() {
        answers = listOf(HttpHelper.PageResponse(200, match), HttpHelper.PageResponse(429, ""))
        val videos = listOf(video("Series-Shows/D/Dobi/e01.mkv"), video("Series-Shows/D/Dobi/e02.mkv"), video("Series-Shows/D/Dobi/e03.mkv"))
        val service = service()

        service.lookup(base, videos, listOf("en"))

        assertThat(done(service).problem).contains("refused more requests")
        assertThat(service.result(videos[0], 1)).isNotNull()
        assertThat(service.result(videos[1], 1)).isNull()
    }

    @Test
    fun `should stop at a refused key and keep what was found`() {
        answers = listOf(HttpHelper.PageResponse(200, match), HttpHelper.PageResponse(401, ""))
        val videos = listOf(video("Series-Shows/D/Dobi/e01.mkv"), video("Series-Shows/D/Dobi/e02.mkv"), video("Series-Shows/D/Dobi/e03.mkv"))
        val service = service()

        service.lookup(base, videos, listOf("en"))

        assertThat(asked).hasSize(2)
        assertThat(done(service).problem).contains("refused the api key", "OPENSUBTITLES_APIKEY")
        assertThat(service.result(videos[0], 1)).isNotNull()
    }

    @Test
    fun `should give up when OpenSubtitles doesn't answer again and again, without keeping the failures`() {
        answers = listOf(HttpHelper.PageResponse(0, ""))
        val videos = (1..12).map { video("Series-Shows/D/Dobi/e$it.mkv") }
        val service = service()

        service.lookup(base, videos, listOf("en"))

        assertThat(asked).hasSize(10)
        assertThat(done(service).failed).isEqualTo(10)
        assertThat(done(service).problem).contains("OpenSubtitles didn't answer 10 times")
        assertThat(service.result(videos[0], 1)).isNull()
    }

    @Test
    fun `should not start twice and stop when asked`() {
        val waiting = mutableListOf<Runnable>()
        val videos = listOf(video("Series-Shows/D/Dobi/e01.mkv"), video("Series-Shows/D/Dobi/e02.mkv"))
        val service = service(executor = { waiting += it })

        assertThat(service.lookup(base, videos, listOf("en"))).isTrue()
        assertThat(service.lookup(base, videos, listOf("en"))).isFalse()
        assertThat(service.stop()).isTrue()
        waiting.single().run()

        assertThat(asked).isEmpty()
        assertThat(done(service).stopped).isTrue()
        assertThat(service.lookup(base, emptyList(), listOf("en"))).isFalse()
    }

    private val episode = SubtitleQuery.EpisodeByTvdb(123, 1, 2, "tt0000042")

    @Test
    fun `should ask the other providers for the languages without a hash match, by the hash first and then by id`() {
        // OpenSubtitles has a hash match in English only
        answers = listOf(HttpHelper.PageResponse(200, match))
        val bsPlayer = FakeSubtitleProvider("bsplayer")
        bsPlayer.byHash = { languages -> SubtitleSearch.Found(listOf(bsPlayer.match("de", "1", hashMatch = true)).filter { it.language in languages }) }
        val subvault = FakeSubtitleProvider("subvault")
        subvault.byId = { _, languages -> SubtitleSearch.Found(languages.map { subvault.match(it, "s-$it", hashMatch = false, release = "WEB-GRP") }) }
        val path = video("Series-Shows/D/Dobi {tvdb-123}/Dobi.S01E02.WEB-GRP.mkv")

        service(query = { episode }, providers = listOf(bsPlayer, subvault)).lookup(base, listOf(path), listOf("en", "de", "fr"))

        assertThat(bsPlayer.asked).containsExactly("hash:de,fr", "id:fr")
        // asked with BSPlayer, it doesn't know of its hash match in German
        assertThat(subvault.asked).containsExactly("hash:de,fr", "id:fr")
        val lookup = cache.get(path)!!
        assertThat(lookup.matches.map { "${it.language}:${it.provider}:${it.hashMatch}" }).containsExactly(
            "en:null:true", "de:bsplayer:true", "fr:subvault:false",
        )
        assertThat(lookup.providers).containsExactly("bsplayer", "subvault")
    }

    @Test
    fun `should not ask the other providers when OpenSubtitles has hash matches in all languages`() {
        val other = FakeSubtitleProvider("bsplayer")
        val path = video("Series-Shows/D/Dobi/e01.mkv")

        service(providers = listOf(other)).lookup(base, listOf(path), listOf("en"))

        assertThat(other.asked).isEmpty()
        assertThat(cache.get(path)!!.providers).containsExactly("bsplayer")
    }

    @Test
    fun `should keep what was found when another provider fails and ask it again next time`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        val other = FakeSubtitleProvider("bsplayer", byHash = { SubtitleSearch.Failed("down") })
        val path = video("Series-Shows/D/Dobi/e01.mkv")
        val service = service(providers = listOf(other))

        service.lookup(base, listOf(path), listOf("en"))

        assertThat(done(service).failed).isZero()
        assertThat(cache.get(path)!!.providers).isEmpty()
        service.lookup(base, listOf(path), listOf("en"))
        assertThat(other.asked).hasSize(2)
        assertThat(done(service).fromCache).isZero()

        other.byHash = { SubtitleSearch.Found(emptyList()) }
        service.lookup(base, listOf(path), listOf("en"))
        service.lookup(base, listOf(path), listOf("en"))
        assertThat(other.asked).hasSize(3)
        assertThat(done(service).fromCache).isEqualTo(1)
    }

    @Test
    fun `should look up without the api key of OpenSubtitles with the other providers only`() {
        val noKey = FakeOpenSubtitlesTransport.client(FakeOpenSubtitlesTransport({ request -> asked += request.url; HttpHelper.PageResponse(200, none) }), key = null)
        val other = FakeSubtitleProvider("bsplayer")
        other.byHash = { languages -> SubtitleSearch.Found(languages.map { other.match(it, "1", hashMatch = true) }) }
        val path = video("Series-Shows/D/Dobi/e01.mkv")

        assertThat(service(client = noKey).isConfigured).isFalse()
        val service = service(client = noKey, providers = listOf(other))
        assertThat(service.isConfigured).isTrue()
        assertThat(service.usesOpenSubtitles).isFalse()
        service.lookup(base, listOf(path), listOf("en"))

        assertThat(asked).isEmpty()
        assertThat(cache.get(path)!!.matches.single().provider).isEqualTo("bsplayer")
    }

    @Test
    fun `should count a video as failed without OpenSubtitles when no provider answered`() {
        val noKey = FakeOpenSubtitlesTransport.client(FakeOpenSubtitlesTransport({ HttpHelper.PageResponse(200, none) }), key = null)
        val other = FakeSubtitleProvider("bsplayer", byHash = { SubtitleSearch.Failed("down") })
        val path = video("Series-Shows/D/Dobi/e01.mkv")
        val service = service(client = noKey, providers = listOf(other))

        service.lookup(base, listOf(path), listOf("en"))

        assertThat(done(service).failed).isEqualTo(1)
        assertThat(service.result(path, 1)).isNull()
    }

    @Test
    fun `should keep a subtitle of a file of the same size as found by id, and keep only the best candidates`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        val subtis = FakeSubtitleProvider("subtis")
        subtis.byHash = { SubtitleSearch.Found(listOf(subtis.match("es", "1", hashMatch = false, release = "Kebi.WEB"))) }
        val subDl = FakeSubtitleProvider("subdl")
        subDl.byId = { _, languages -> SubtitleSearch.Found(languages.flatMap { l -> (1..6).map { subDl.match(l, "$l$it", hashMatch = false) } }) }
        val subvault = FakeSubtitleProvider("subvault")
        val path = video("Movies/K/Kebi (2001) {tmdb-5}/Kebi.mkv")

        service(query = { SubtitleQuery.Movie(5) }, providers = listOf(subtis, subDl, subvault)).lookup(base, listOf(path), listOf("es", "en"))

        assertThat(subDl.asked).containsExactly("hash:es,en", "id:es,en")
        // asked with SubDL, it doesn't know SubDL gave enough of both
        assertThat(subvault.asked).containsExactly("hash:es,en", "id:es,en")
        val matches = cache.get(path)!!.matches
        assertThat(matches.filter { it.provider == "subtis" }.single().hashMatch).isFalse()
        assertThat(matches.count { it.language == "en" }).isEqualTo(SubtitleLookupService.MAX_ID_MATCHES)
    }

    @Test
    fun `should not ask a provider again in the same lookup after it refused, and again in the next`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        val subDl = FakeSubtitleProvider("subdl", byId = { _, _ -> SubtitleSearch.Refused(403) })
        val videos = (1..3).map { video("Movies/K/Kebi $it {tmdb-$it}/Kebi.mkv") }
        val service = service(query = { SubtitleQuery.Movie(1) }, providers = listOf(subDl))

        service.lookup(base, videos, listOf("en"))

        assertThat(subDl.asked.filter { it.startsWith("id") }).hasSize(1)
        assertThat(done(service).failed).isZero()
        assertThat(done(service).problem).isNull()
        assertThat(cache.get(videos[2])!!.providers).isEmpty()

        service.lookup(base, videos, listOf("en"))
        assertThat(subDl.asked.filter { it.startsWith("id") }).hasSize(2)
    }

    @Test
    fun `should ask the providers of a step at the same time`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        // each answers only once the other was asked too: one after the other, the first would wait in vain
        val bothAsked = java.util.concurrent.CountDownLatch(2)
        fun waiting(name: String) = FakeSubtitleProvider(name).also { provider ->
            provider.byHash = {
                bothAsked.countDown()
                if (bothAsked.await(5, java.util.concurrent.TimeUnit.SECONDS)) SubtitleSearch.Found(listOf(provider.match("en", name, hashMatch = true)))
                else SubtitleSearch.Failed("asked one after the other")
            }
        }
        val bsPlayer = waiting("bsplayer")
        val subtis = waiting("subtis")
        val path = video("Movies/K/Kebi (2001) {tmdb-5}/Kebi.mkv")

        service(query = { SubtitleQuery.Movie(5) }, providers = listOf(bsPlayer, subtis)).lookup(base, listOf(path), listOf("en"))

        val lookup = cache.get(path)!!
        // in the order of the providers, whichever answered first
        assertThat(lookup.matches.map { it.provider }).containsExactly("bsplayer", "subtis")
        assertThat(lookup.providers).containsExactly("bsplayer", "subtis")
    }

    @Test
    fun `should give a provider which fails too often a break, and ask it again after it`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        val bsPlayer = FakeSubtitleProvider("bsplayer", byHash = { SubtitleSearch.Failed("no answer from BSPlayer") })
        val subvault = FakeSubtitleProvider("subvault")
        val videos = (1..5).map { video("Movies/K/Kebi $it/Kebi.mkv") }
        val service = service(providers = listOf(bsPlayer, subvault))

        service.lookup(base, videos, listOf("en"))

        // each that doesn't answer costs a video its timeout: after three it is left out
        assertThat(bsPlayer.asked).hasSize(3)
        assertThat(subvault.asked).hasSize(videos.size)
        assertThat(cache.get(videos[4])!!.providers).containsExactly("subvault")
        assertThat(done(service).failed).isZero()
        assertThat(done(service).sourceMillis.keys).containsExactly(SubtitleLookupService.OPENSUBTITLES, "bsplayer", "subvault")

        now = now.plus(SubtitleProviders.PROVIDER_BREAK).plusSeconds(1)
        bsPlayer.byHash = { SubtitleSearch.Found(emptyList()) }
        service.lookup(base, videos, listOf("en"))

        // the break is over, it answers the first and is asked for the others too
        assertThat(bsPlayer.asked).hasSize(3 + videos.size)
        assertThat(cache.get(videos[4])!!.providers).containsExactly("bsplayer", "subvault")
    }

    @Test
    fun `should make the break twice as long each time a provider fails again after one`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        val bsPlayer = FakeSubtitleProvider("bsplayer", byHash = { SubtitleSearch.Failed("no answer from BSPlayer") })
        val videos = (1..4).map { video("Movies/K/Kebi $it/Kebi.mkv") }
        val service = service(providers = listOf(bsPlayer))
        val start = now
        fun lookUpAfter(minutes: Long): Int {
            val before = bsPlayer.asked.size
            now = start.plus(java.time.Duration.ofMinutes(minutes)).plusSeconds(1)
            service.lookup(base, videos, listOf("en"))
            return bsPlayer.asked.size - before
        }

        assertThat(lookUpAfter(0)).isEqualTo(3)
        assertThat(lookUpAfter(9)).isZero()
        // one try after 10 minutes, it fails: 20 minutes more
        assertThat(lookUpAfter(11)).isEqualTo(1)
        assertThat(lookUpAfter(30)).isZero()
        assertThat(lookUpAfter(32)).isEqualTo(1)
    }

    @Test
    fun `should not give a provider which fails once in a while a break`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        var searches = 0
        val bsPlayer = FakeSubtitleProvider("bsplayer", byHash = { if (searches++ % 3 == 0) SubtitleSearch.Failed("no answer") else SubtitleSearch.Found(emptyList()) })
        val videos = (1..9).map { video("Movies/K/Kebi $it/Kebi.mkv") }

        service(providers = listOf(bsPlayer)).lookup(base, videos, listOf("en"))

        assertThat(bsPlayer.asked).hasSize(videos.size)
    }

    @Test
    fun `should end the breaks of the providers when a day begins (UTC)`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        val bsPlayer = FakeSubtitleProvider("bsplayer", byHash = { SubtitleSearch.Failed("no answer from BSPlayer") })
        val videos = (1..4).map { video("Movies/K/Kebi $it/Kebi.mkv") }
        val service = service(providers = listOf(bsPlayer))
        now = Instant.parse("2026-12-20T23:58:00Z")

        service.lookup(base, videos, listOf("en"))
        assertThat(bsPlayer.asked).hasSize(3)

        // 3 minutes later the break of 10 would still go on, but it is another day
        now = Instant.parse("2026-12-21T00:01:00Z")
        bsPlayer.byHash = { SubtitleSearch.Found(emptyList()) }
        service.lookup(base, videos, listOf("en"))

        assertThat(bsPlayer.asked).hasSize(3 + videos.size)
    }

    @Test
    fun `should only ask for the languages the cache doesn't tell and keep the others`() {
        val path = video("Series-Shows/D/Dobi/e01.mkv")
        val hashed = mutableListOf<String>()
        val service = service(hash = { hashed += it.name; "h" })
        service.lookup(base, listOf(path), listOf("en"))
        answers = listOf(HttpHelper.PageResponse(200, none))
        now = now.plus(Duration.ofDays(20))

        service.lookup(base, listOf(path), listOf("en", "ja"))

        assertThat(asked).hasSize(2)
        assertThat(asked.last()).contains("languages=ja&")
        assertThat(hashed).hasSize(1)
        assertThat(service.result(path, 1)?.languages).containsExactlyInAnyOrder("en", "ja")
        assertThat(service.result(path, 1)?.matches?.map { it.fileId }).containsExactly(7L)
        service.lookup(base, listOf(path), listOf("ja"))
        assertThat(asked).hasSize(2)

        // each language is as old as its own answer
        now = now.plus(Duration.ofDays(11))
        assertThat(cache.get(path)!!.let { it.isValid(it.size, it.modified, listOf("en"), now) }).isFalse()
        now = now.minus(Duration.ofDays(5))
        assertThat(cache.get(path)!!.let { it.isValid(it.size, it.modified, listOf("ja"), now) }).isTrue()
        assertThat(cache.get(path)!!.let { it.isValid(it.size, it.modified, listOf("en"), now) }).isTrue()
    }

    @Test
    fun `should keep what was found when boat changes the video`() {
        val avi = video("Movies/Kebi/Kebi.avi")
        val mkv = File(base, "Movies/Kebi/Kebi.mkv")
        val spoken = SpokenLanguages(InMemorySpokenLanguageStore(), { it.run() }, { it.name })
        val settings = boat.core.BoatSettings.of(boat.core.BoatSettings.RCLONE_DIR to base.path, boat.core.BoatSettings.CACHE_DIR to base.path)
        val analysis = ReencodeAnalysisService({ StreamProbeResult.Unreadable("not read") }, { 1 }, ProbeCache(null), { it.run() })
        val service = SubtitleLookupService(openSubtitles, settings, io.mockk.mockk(relaxed = true), OtherSubtitleProviders(emptyList()), spoken, analysis,
            MongoTemplate(MongoClients.create(boat.app.InMemoryMongo.uri), "boat-subtitle-lookup-test"))
        val file = File(base, avi).apply { writeBytes(ByteArray(200_000) { it.toByte() }) }
        assertThat(service.lookupNow(base, avi, listOf("en"))).isTrue()

        spoken.replace(file) { file.renameTo(mkv); mkv.appendText("subtitle"); mkv }

        assertThat(service.result("Movies/Kebi/Kebi.mkv", mkv.length())?.matches?.map { it.fileId }).containsExactly(7L)
        assertThat(service.knownHash("Movies/Kebi/Kebi.mkv", mkv)).isEqualTo("Kebi.mkv")
        assertThat(service.result(avi, 200_000)).isNull()
        val before = asked.size
        assertThat(service.lookupNow(base, "Movies/Kebi/Kebi.mkv", listOf("en"))).isTrue()
        assertThat(asked).hasSize(before)

        // a whole run over the library forgets the videos which are gone, of the folders it read
        assertThat(service.lookupNow(base, video("Series-Shows/D/Dobi/e01.mkv"), listOf("en"))).isTrue()
        val size = mkv.length()
        analysis.analyse(base, includeMovies = true)
        assertThat(service.result("Movies/Kebi/Kebi.mkv", size)).isNotNull
        mkv.delete()
        analysis.analyse(base, includeMovies = false)
        assertThat(service.result("Movies/Kebi/Kebi.mkv", size)).isNotNull
        analysis.analyse(base, includeMovies = true)
        assertThat(service.result("Movies/Kebi/Kebi.mkv", size)).isNull()
        assertThat(service.result("Series-Shows/D/Dobi/e01.mkv", 1)).isNotNull
    }

    @Test
    fun `should only ask the providers again which didn't answer, and keep what the others had`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        val bsPlayer = FakeSubtitleProvider("bsplayer", byHash = { SubtitleSearch.Failed("down") })
        val subvault = FakeSubtitleProvider("subvault")
        subvault.byId = { _, languages -> SubtitleSearch.Found(languages.map { subvault.match(it, "s-$it", hashMatch = false) }) }
        val path = video("Series-Shows/D/Dobi {tvdb-123}/Dobi.S01E02.mkv")
        val service = service(query = { episode }, providers = listOf(bsPlayer, subvault))
        service.lookup(base, listOf(path), listOf("en", "de"))
        val openSubtitlesAsked = asked.size
        val subvaultAsked = subvault.asked.size
        val first = cache.get(path)!!
        now = now.plus(Duration.ofDays(1))

        // still down: nothing changes
        service.lookup(base, listOf(path), listOf("en", "de"))
        assertThat(cache.get(path)).isEqualTo(first)

        bsPlayer.byHash = { SubtitleSearch.Found(listOf(bsPlayer.match("de", "1", hashMatch = true))) }
        service.lookup(base, listOf(path), listOf("en", "de"))
        val lookup = cache.get(path)!!
        assertThat(lookup.matches.map { "${it.language}:${it.provider}:${it.hashMatch}" }).containsExactlyInAnyOrder("de:bsplayer:true", "en:subvault:false")

        service.lookup(base, listOf(path), listOf("en", "de"))
        assertThat(done(service).fromCache).isEqualTo(1)
        assertThat(asked).hasSize(openSubtitlesAsked)
        assertThat(subvault.asked).hasSize(subvaultAsked)
        // it counts from the first search, a new one asks everybody
        now = now.plus(SubtitleLookupCache.FOUND_AGAIN_AFTER).minus(Duration.ofHours(1))
        service.lookup(base, listOf(path), listOf("en"))
        assertThat(asked.size).isGreaterThan(openSubtitlesAsked)
        assertThat(subvault.asked.size).isGreaterThan(subvaultAsked)
    }

    @Test
    fun `should search in a new language and ask a failed provider for the old one`() {
        answers = listOf(HttpHelper.PageResponse(200, none))
        val bsPlayer = FakeSubtitleProvider("bsplayer", byHash = { SubtitleSearch.Failed("down") })
        val subvault = FakeSubtitleProvider("subvault")
        val path = video("Series-Shows/D/Dobi/e01.mkv")
        val service = service(providers = listOf(bsPlayer, subvault))
        service.lookup(base, listOf(path), listOf("en"))
        bsPlayer.byHash = { SubtitleSearch.Found(emptyList()) }
        bsPlayer.asked.clear()
        subvault.asked.clear()

        service.lookup(base, listOf(path), listOf("en", "de"))

        assertThat(bsPlayer.asked).containsExactly("hash:en", "hash:de")
        assertThat(subvault.asked).containsExactly("hash:de")
        service.lookup(base, listOf(path), listOf("en", "de"))
        assertThat(done(service).fromCache).isEqualTo(1)
    }
}
