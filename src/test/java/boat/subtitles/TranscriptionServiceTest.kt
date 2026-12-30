package boat.subtitles

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.Duration
import java.time.Instant

internal class TranscriptionServiceTest {

    @TempDir
    lateinit var library: File

    private val store = InMemoryTranscriptionStore()
    private var now = Instant.parse("2026-12-21T10:00:00Z")
    private var canExtractAudio = true
    private var currentLibrary: () -> File? = { library }
    private val srt = "1\n00:00:01,000 --> 00:00:02,500\nHello there.\n".toByteArray()

    /** The library is mounted: it has videos besides those of the test. */
    @BeforeEach
    fun mountLibrary() {
        video("Movies/Opave/Opave.mkv")
        video("Series-Shows/O/Opave/Opave S01E01.mkv")
    }

    private fun service() = TranscriptionService(store, { currentLibrary() }, { canExtractAudio }, { now })

    private fun video(path: String) = File(library, path).also { it.parentFile.mkdirs(); it.writeText(path.padEnd(140_000, path.last())) }

    @Test
    fun `should hand out each video once, the oldest first, and its file only to its client`() {
        val dobi = video("Series-Shows/D/Dobi/Dobi S01E01.mkv")
        val service = service()
        assertThat(service.enqueue(listOf("Series-Shows/D/Dobi/Dobi S01E01.mkv", "Movies/Kebi (2001)/Kebi.mkv"))).isEqualTo(2)
        assertThat(service.enqueue(listOf("Movies/Kebi (2001)/Kebi.mkv"))).isEqualTo(0)

        val first = service.claim("anna/pc")!!
        val second = service.claim("bert/gpu")!!

        assertThat(first.relativePath).isEqualTo("Series-Shows/D/Dobi/Dobi S01E01.mkv")
        assertThat(second.relativePath).isEqualTo("Movies/Kebi (2001)/Kebi.mkv")
        assertThat(service.video(first.id, "anna/pc")).isEqualTo(TranscriptionService.Video.Found(dobi, listOf("en")))
        assertThat(service.video(first.id, "bert/gpu")).isEqualTo(TranscriptionService.Video.NotYours)
        assertThat(service.video(second.id, "bert/gpu")).isEqualTo(TranscriptionService.Video.Gone)
        assertThat(service.claim("anna/pc")).isNull()
        assertThat(service.clientsSeen().map { it.client }).containsExactlyInAnyOrder("anna/pc", "bert/gpu")
    }

    @Test
    fun `should add the language of another rejected subtitle to a video which waits`() {
        video("Movies/Kebi/Kebi.mkv")
        val service = service()

        assertThat(service.enqueueRejected(mapOf("Movies/Kebi/Kebi.mkv" to listOf("en")))).isEqualTo(1)
        assertThat(service.enqueueRejected(mapOf("Movies/Kebi/Kebi.mkv" to listOf("de")))).isEqualTo(0)

        val claim = service.claim("anna/pc")!!
        assertThat(claim.languages).containsExactly("en", "de")
        assertThat(service.untried(mapOf("Movies/Kebi/Kebi.mkv" to listOf("en")))).isEmpty()
        service.skip(claim.id, "anna/pc", "fr")
        assertThat(service.untried(mapOf("Movies/Kebi/Kebi.mkv" to listOf("en")))).isEmpty()
        assertThat(service.untried(mapOf("Movies/Kebi/Kebi.mkv" to listOf("fr")))).hasSize(1)
    }

    @Test
    fun `should hand nothing out without ffmpeg`() {
        canExtractAudio = false
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))

        assertThat(service.isConfigured).isFalse()
        assertThat(service.notConfiguredReason).isEqualTo("ffmpeg is not installed")
        assertThat(service.claim("anna/pc")).isNull()
        assertThat(service.count(TranscriptionState.QUEUED)).isEqualTo(1)
    }

    @Test
    fun `should write the subtitle next to the video in the language heard`() {
        val video = video("Movies/Kebi/Kebi.mkv")
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))
        val claim = service.claim("anna/pc")!!

        assertThat(service.complete(claim.id, "bert/gpu", srt, "en")).isEqualTo(TranscriptionService.Result.NotYours)
        assertThat(service.complete(claim.id, "anna/pc", srt, "eng")).isEqualTo(TranscriptionService.Result.Written("Kebi.en.srt"))

        assertThat(File(video.parentFile, "Kebi.en.srt").readBytes()).isEqualTo(srt)
        assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.state).isEqualTo(TranscriptionState.DONE)
        // done stays done, it isn't queued again
        assertThat(service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))).isEqualTo(0)
    }

    @Test
    fun `should never replace a subtitle and reject what is no subtitle`() {
        val video = video("Movies/Kebi/Kebi.mkv")
        video("Movies/Arapef/Arapef.mkv")
        File(video.parentFile, "Kebi.en.srt").writeText("mine")
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv"))

        val kebi = service.claim("anna/pc")!!
        assertThat(service.complete(kebi.id, "anna/pc", srt, "en")).isEqualTo(TranscriptionService.Result.Rejected("Kebi.en.srt is there already"))
        assertThat(File(video.parentFile, "Kebi.en.srt").readText()).isEqualTo("mine")

        val arapef = service.claim("anna/pc")!!
        assertThat(service.complete(arapef.id, "anna/pc", "".toByteArray(), "en")).isEqualTo(TranscriptionService.Result.Rejected("no speech in the transcript"))
        assertThat(service.failed().map { it.relativePath }).containsExactly("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv")
    }

    @Test
    fun `should keep the video for its client while the library isn't mounted`() {
        val kebi = video("Movies/Kebi/Kebi.mkv")
        val mounted = library
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv"))
        val claim = service.claim("anna/pc")!!

        // the folder isn't there, the mount point is empty, the mounts are the folders in it
        val missing: File? = null
        val empty = File(mounted, "empty").also { it.mkdirs() }
        val emptyMovies = File(mounted, "emptyMovies").also { File(it, "Movies").mkdirs() }
        for (notMounted in listOf(missing, empty, emptyMovies)) {
            currentLibrary = { notMounted }
            now = now.plus(Duration.ofMinutes(8))

            assertThat(service.video(claim.id, "anna/pc")).isInstanceOf(TranscriptionService.Video.Unavailable::class.java)
            assertThat(service.complete(claim.id, "anna/pc", srt, "en")).isInstanceOf(TranscriptionService.Result.Unavailable::class.java)
            assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.state).isEqualTo(TranscriptionState.WORKING)
        }
        currentLibrary = { empty }
        assertThat(service.claim("bert/gpu")).isNull()
        assertThat(service.notConfiguredReason).contains("may not be mounted yet")

        currentLibrary = { mounted }
        assertThat(service.complete(claim.id, "anna/pc", srt, "en")).isEqualTo(TranscriptionService.Result.Written("Kebi.en.srt"))
        assertThat(File(kebi.parentFile, "Kebi.en.srt")).exists()
    }

    @Test
    fun `should tell in which languages a video waits or is worked on`() {
        val path = "Movies/Kebi/Kebi.mkv"
        val service = service()
        assertThat(service.isUnderway(path, "en")).isFalse()

        service.enqueue(listOf(path), listOf("en"))
        assertThat(service.isUnderway(path, "en")).isTrue()
        assertThat(service.isUnderway(path, "de")).isFalse()

        val claim = service.claim("anna/pc")!!
        assertThat(service.isUnderway(path, "en")).isTrue()

        service.skip(claim.id, "anna/pc", "ja")
        assertThat(service.isUnderway(path, "en")).isFalse()
    }

    @Test
    fun `should fail a video which is gone from the library`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))
        val claim = service.claim("anna/pc")!!

        assertThat(service.complete(claim.id, "anna/pc", srt, "en")).isEqualTo(TranscriptionService.Result.Rejected("the video is gone"))
        assertThat(service.failed()).hasSize(1)
    }

    @Test
    fun `should reject an unknown language`() {
        video("Movies/Kebi/Kebi.mkv")
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))
        val claim = service.claim("anna/pc")!!

        assertThat(service.complete(claim.id, "anna/pc", srt, "../x")).isInstanceOf(TranscriptionService.Result.Rejected::class.java)
        assertThat(library.walk().filter { it.name.endsWith(".srt") }.toList()).isEmpty()
    }

    @Test
    fun `should give the video of a silent client to the next one and fail it after three tries`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))

        val first = service.claim("anna/pc")!!
        now = now.plus(Duration.ofMinutes(9))
        assertThat(service.heartbeat(first.id, "anna/pc")).isTrue()
        now = now.plus(Duration.ofMinutes(9))
        assertThat(service.claim("bert/gpu")).isNull()

        now = now.plus(Duration.ofMinutes(11))
        val second = service.claim("bert/gpu")!!
        assertThat(second.id).isEqualTo(first.id)
        assertThat(service.heartbeat(first.id, "anna/pc")).isFalse()

        assertThat(service.fail(second.id, "bert/gpu", "ffmpeg: 404")).isTrue()
        assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.state).isEqualTo(TranscriptionState.QUEUED)
        service.fail(service.claim("bert/gpu")!!.id, "bert/gpu", "ffmpeg: 404")

        assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.state).isEqualTo(TranscriptionState.FAILED)
        assertThat(service.retryFailed()).isEqualTo(1)
        assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.attempts).isEqualTo(0)
    }

    @Test
    fun `should queue the video of a silent client again without another client asking`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))
        val claim = service.claim("anna/pc")!!

        now = now.plus(Duration.ofMinutes(9))
        service.requeueAbandoned()
        assertThat(service.working().map { it.id }).containsExactly(claim.id)

        now = now.plus(Duration.ofMinutes(2))
        service.requeueAbandoned()

        val record = service.status("Movies/Kebi/Kebi.mkv")!!
        assertThat(record.state).isEqualTo(TranscriptionState.QUEUED)
        assertThat(record.client).isNull()
        assertThat(record.error).isEqualTo("anna/pc stopped answering")
        assertThat(service.working()).isEmpty()
        assertThat(service.clientsWork()).isEmpty()
        assertThat(service.heartbeat(claim.id, "anna/pc")).isFalse()
    }

    /** The next [minutes], in each of which the client does [work]. */
    private fun TranscriptionService.eachMinute(minutes: Int, work: () -> Unit) = repeat(minutes) {
        now = now.plus(Duration.ofMinutes(1))
        work()
        requeueAbandoned()
    }

    @Test
    fun `should queue the video of a client again which came back without it`() {
        for (isBoatRestarted in listOf(false, true)) {
            val path = "Movies/Kebi/Kebi$isBoatRestarted.mkv"
            var service = service()
            service.enqueue(listOf(path, "Movies/Arapef/Arapef$isBoatRestarted.mkv"))
            val crashed = service.claim("anna/pc")!!
            if (isBoatRestarted) service = service()
            now = now.plusSeconds(20)
            // it was started again and works on the next one
            val next = service.claim("anna/pc")!!

            service.eachMinute(2) { assertThat(service.heartbeat(next.id, "anna/pc")).isTrue() }
            assertThat(service.working().map { it.id }).containsExactly(crashed.id, next.id)
            service.eachMinute(2) { assertThat(service.heartbeat(next.id, "anna/pc")).isTrue() }

            assertThat(service.working().map { it.id }).containsExactly(next.id)
            assertThat(service.status(path)!!.state).isEqualTo(TranscriptionState.QUEUED)
            service.complete(next.id, "anna/pc", srt, "en")
            service.skip(service.claim("anna/pc")!!.id, "anna/pc", null)
        }
    }

    @Test
    fun `should leave both videos to a client which fetches the next one ahead, also after it was cut off`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv"))
        val current = service.claim("anna/pc")!!
        val next = service.claim("anna/pc")!!
        val both = { listOf(current, next).forEach { assertThat(service.heartbeat(it.id, "anna/pc")).isTrue() } }
        service.eachMinute(15, both)

        // back after 8 minutes, the heartbeat of the other one comes a little later
        now = now.plus(Duration.ofMinutes(8))
        service.heartbeat(next.id, "anna/pc")
        service.requeueAbandoned()

        service.eachMinute(5, both)
        assertThat(service.working()).hasSize(2)
    }

    @Test
    fun `should keep the queue over a restart, a client working gets its time to answer`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv"))
        val claim = service.claim("anna/pc")!!
        now = now.plus(Duration.ofMinutes(30))

        val restarted = service()

        assertThat(restarted.count(TranscriptionState.QUEUED)).isEqualTo(1)
        assertThat(restarted.working().map { it.id }).containsExactly(claim.id)
        assertThat(restarted.heartbeat(claim.id, "anna/pc")).isTrue()
        assertThat(restarted.claim("bert/gpu")!!.relativePath).isEqualTo("Movies/Arapef/Arapef.mkv")
    }

    @Test
    fun `should go on in memory when MongoDB fails`() {
        store.failing = true
        val service = service()

        assertThat(service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))).isEqualTo(1)
        assertThat(service.claim("anna/pc")).isNotNull()
    }

    @Test
    fun `should clear what waits or failed and keep what is worked on`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv"))
        service.claim("anna/pc")

        assertThat(service.clear()).isEqualTo(1)
        assertThat(store.records.values.map { it.state }).containsExactly(TranscriptionState.WORKING)
    }

    @Test
    fun `should skip a video speaking another language and queue it again only in that language`() {
        video("Movies/Kebi/Kebi.mkv")
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))
        val claim = service.claim("anna/pc")!!
        assertThat(claim.languages).containsExactly("en")

        assertThat(service.skip(claim.id, "bert/gpu", "ja")).isFalse()
        assertThat(service.skip(claim.id, "anna/pc", "jpn")).isTrue()

        val skipped = service.status("Movies/Kebi/Kebi.mkv")!!
        assertThat(skipped.state).isEqualTo(TranscriptionState.SKIPPED)
        assertThat(skipped.language).isEqualTo("ja")
        assertThat(skipped.error).isEqualTo("speaks Japanese, not English")
        assertThat(service.skippedLanguages()).containsExactly("ja" to 1)
        assertThat(service.claim("anna/pc")).isNull()
        assertThat(service.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("en"))).isEqualTo(0)
        assertThat(service.retryFailed()).isEqualTo(0)

        assertThat(service.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("ja"))).isEqualTo(1)
        val again = service.claim("anna/pc")!!
        assertThat(again.languages).containsExactly("ja")
        assertThat(service.complete(again.id, "anna/pc", srt, "ja")).isEqualTo(TranscriptionService.Result.Written("Kebi.ja.srt"))
    }

    @Test
    fun `should skip a video without speech for good`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("en", "de"))
        val claim = service.claim("anna/pc")!!
        assertThat(claim.languages).containsExactly("en", "de")

        assertThat(service.skip(claim.id, "anna/pc", null)).isTrue()

        assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.error).isEqualTo("no speech found")
        assertThat(service.skippedLanguages()).containsExactly("" to 1)
        assertThat(service.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("ja"))).isEqualTo(0)
    }

    @Test
    fun `should fail a video without an audio track at the first try`() {
        val path = "Movies/Kebi/Kebi.mkv"
        val service = service()
        service.enqueue(listOf(path))
        val claim = service.claim("anna/pc")!!

        assertThat(service.failForGood(claim.id, "bert/gpu", TranscriptionService.NO_AUDIO)).isFalse()
        assertThat(service.failForGood(claim.id, "anna/pc", TranscriptionService.NO_AUDIO)).isTrue()

        assertThat(service.failed().map { it.relativePath to it.error }).containsExactly(path to "the video has no audio track")
        assertThat(service.claim("anna/pc")).isNull()
        // it may be replaced by one with sound
        assertThat(service.retryFailed()).isEqualTo(1)
    }

    @Test
    fun `should keep the reason of a client not sure which language a video speaks`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))
        val claim = service.claim("anna/pc")!!

        assertThat(service.skip(claim.id, "anna/pc", null, "not sure which language it speaks (en 40 %, ja 35 %)")).isTrue()

        assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.error).isEqualTo("not sure which language it speaks (en 40 %, ja 35 %)")
        assertThat(service.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("ja"))).isEqualTo(0)
    }

    @Test
    fun `should listen once more to the videos skipped with an unsure language`() {
        val languages = SpokenLanguages(InMemorySpokenLanguageStore(), { it.run() })
        fun service() = TranscriptionService(store, { library }, { true }, { now }, spokenLanguages = languages)
        val service = service()
        fun skip(name: String, language: String?, reason: String? = null, probability: Double? = null) {
            video("Movies/$name/$name.mkv")
            service.enqueue(listOf("Movies/$name/$name.mkv"), listOf("ja"), followSpoken = true)
            val claim = service.claim("anna/pc")!!
            service.video(claim.id, "anna/pc")
            service.skip(claim.id, "anna/pc", language, reason, probability)
        }
        skip("Kebi", null, "not sure which language it speaks (ko 45 %, ja 40 %)")
        skip("Dobi", "ko", probability = 0.59)
        skip("Kolu", "ko", probability = 0.95)
        skip("Arapef", null, "no speech found")
        skip("Gone", "ko", probability = 0.6)
        File(library, "Movies/Gone/Gone.mkv").delete()
        skip("Subbed", "ko", probability = 0.6)
        File(library, "Movies/Subbed/Subbed.ja.srt").writeText("x")
        // skipped without a client: its language is known
        video("Movies/Kolu/Kolu.mkv").copyTo(File(library, "Movies/Kolu/Copy.mkv"))
        service.enqueue(listOf("Movies/Kolu/Copy.mkv"), listOf("ja"))
        assertThat(service.claim("anna/pc")).isNull()

        // also after a restart
        val restarted = service()
        assertThat(restarted.unsure().map { File(it.relativePath).name }).containsExactlyInAnyOrder("Kebi.mkv", "Dobi.mkv", "Gone.mkv", "Subbed.mkv")
        assertThat(restarted.enqueueUnsure()).isEqualTo(2)

        val again = restarted.claim("anna/pc")!!
        assertThat(again.languages).containsExactly("ja")
        assertThat(restarted.status(again.relativePath)!!.followSpoken).isTrue()
        restarted.skip(again.id, "anna/pc", "ko", probability = 0.6)
        assertThat(restarted.complete(restarted.claim("anna/pc")!!.id, "anna/pc", srt, "ja")).isInstanceOf(TranscriptionService.Result.Written::class.java)
        // not a third time
        assertThat(restarted.unsure().map { File(it.relativePath).name }).containsExactlyInAnyOrder("Gone.mkv", "Subbed.mkv")
        assertThat(restarted.enqueueUnsure()).isEqualTo(0)
    }

    @Test
    fun `should not write the subtitle of a client which transcribed another language`() {
        video("Movies/Kebi/Kebi.mkv")
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"))
        val claim = service.claim("anna/pc")!!

        assertThat(service.complete(claim.id, "anna/pc", srt, "ja"))
            .isEqualTo(TranscriptionService.Result.Skipped("speaks Japanese, not English"))

        assertThat(library.walk().filter { it.name.endsWith(".srt") }.toList()).isEmpty()
        assertThat(service.status("Movies/Kebi/Kebi.mkv")!!.state).isEqualTo(TranscriptionState.SKIPPED)
    }

    @Test
    fun `should take the languages of the settings for a video queued without any`() {
        store.insert(listOf(TranscriptionRecord("old", "Movies/Kebi/Kebi.mkv", 1)))
        val service = TranscriptionService(store, { library }, { canExtractAudio }, { now }, { listOf("de", "en") })

        assertThat(service.claim("anna/pc")!!.languages).containsExactly("de", "en")
    }

    @Test
    fun `should count the videos which wait, those of silent clients too, without taking one`() {
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv"))
        service.claim("anna/pc")

        assertThat(service.waiting()).isEqualTo(1)
        assertThat(service.waiting()).isEqualTo(1)

        now = now.plus(TranscriptionService.LEASE).plusSeconds(1)
        assertThat(service.waiting()).isEqualTo(2)

        canExtractAudio = false
        assertThat(service.waiting()).isZero()
    }

    @Test
    fun `should list the next videos and the last finished ones, the latest first`() {
        video("Movies/Kebi/Kebi.mkv")
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv", "Movies/Dobi/Dobi.mkv"))
        val kebi = service.claim("anna/pc")!!
        service.complete(kebi.id, "anna/pc", srt, "en")
        now = now.plusSeconds(60)
        service.skip(service.claim("anna/pc")!!.id, "anna/pc", "ja")

        assertThat(service.firstQueued(5).map { it.relativePath }).containsExactly("Movies/Dobi/Dobi.mkv")
        assertThat(service.lastFinished(TranscriptionState.DONE, 5).map { it.fileName }).containsExactly("Kebi.en.srt")
        assertThat(service.lastFinished(TranscriptionState.SKIPPED, 5).map { it.relativePath }).containsExactly("Movies/Arapef/Arapef.mkv")
    }

    @Test
    fun `should tell per client what it works on, how many it transcribed and how long one took`() {
        video("Movies/Kebi/Kebi.mkv")
        video("Movies/Arapef/Arapef.mkv")
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv", "Movies/Arapef/Arapef.mkv", "Movies/Dobi/Dobi.mkv"))
        val kebi = service.claim("anna/pc")!!
        now = now.plusSeconds(600)
        service.complete(kebi.id, "anna/pc", srt, "en")
        val arapef = service.claim("anna/pc")!!
        now = now.plusSeconds(1200)
        service.complete(arapef.id, "anna/pc", srt, "en")
        service.claim("bert/gpu")

        val work = service.clientsWork()

        assertThat(work.map { it.client }).containsExactly("anna/pc", "bert/gpu")
        assertThat(work[0].transcribed).isEqualTo(2)
        assertThat(work[0].averagePerVideo).isEqualTo(Duration.ofMinutes(15))
        assertThat(work[0].working).isEmpty()
        assertThat(work[1].working.map { it.relativePath }).containsExactly("Movies/Dobi/Dobi.mkv")
        assertThat(work[1].averagePerVideo).isNull()
    }

    @Test
    fun `should keep a language only if the client is sure and skip the video by it after it was renamed`() {
        val tagged = mutableListOf<String>()
        val languages = SpokenLanguages(InMemorySpokenLanguageStore(), { it.run() }, label = { file, language, _, _ -> tagged += "${file.name} $language"; null })
        val service = TranscriptionService(store, { currentLibrary() }, { canExtractAudio }, { now }, spokenLanguages = languages)
        val videos = listOf("Dobi", "Kebi", "Arapef", "Osugol").map { "Movies/$it/$it.mkv" }
        videos.forEachIndexed { index, path -> video(path).writeBytes(ByteArray(200_000) { (it % (index + 2)).toByte() }) }
        service.enqueue(videos)

        service.skip(service.claim("anna/pc")!!.id, "anna/pc", "ja", probability = 0.95)
        service.skip(service.claim("anna/pc")!!.id, "anna/pc", "ja", probability = 0.6)
        // an older client doesn't tell
        service.skip(service.claim("anna/pc")!!.id, "anna/pc", "ja")
        service.complete(service.claim("anna/pc")!!.id, "anna/pc", srt, "en", 0.9)
        service.writeLanguages()
        assertThat(tagged).containsExactly("Dobi.mkv ja", "Osugol.mkv en")

        File(library, videos[0]).renameTo(File(library, "Movies/Dobi/Dobi (2001).mkv"))
        File(library, videos[1]).renameTo(File(library, "Movies/Kebi/Kebi (2001).mkv"))
        service.enqueue(listOf("Movies/Dobi/Dobi (2001).mkv", "Movies/Kebi/Kebi (2001).mkv"), listOf("de"))

        assertThat(service.claim("anna/pc")!!.relativePath).isEqualTo("Movies/Kebi/Kebi (2001).mkv")
        val known = service.status("Movies/Dobi/Dobi (2001).mkv")!!
        assertThat(known.state).isEqualTo(TranscriptionState.SKIPPED)
        assertThat(known.error).isEqualTo("speaks Japanese, not German")
        // in the language it speaks it is handed out
        assertThat(service.enqueue(listOf("Movies/Dobi/Dobi (2001).mkv"), listOf("ja"))).isEqualTo(1)
        assertThat(service.claim("bert/gpu")!!.relativePath).isEqualTo("Movies/Dobi/Dobi (2001).mkv")
    }

    @Test
    fun `should tell the other language only of a video queued to follow it`() {
        val service = service()
        val other = mutableListOf<String>()
        service.onOtherLanguage = { path, language, done -> other += "$path $language"; done() }
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("ja"))
        service.enqueue(listOf("Movies/Dobi/Dobi.mkv"), listOf("ja"), followSpoken = true)

        repeat(2) { service.skip(service.claim("anna/pc")!!.id, "anna/pc", "de", probability = 0.9) }
        assertThat(other).containsExactly("Movies/Dobi/Dobi.mkv de")

        // no speech: nothing to follow
        service.enqueue(listOf("Movies/Opave/Opave.mkv"), listOf("ja"), followSpoken = true)
        service.skip(service.claim("anna/pc")!!.id, "anna/pc", null)
        assertThat(other).hasSize(1)
    }

    @Test
    fun `should tell what it wrote`() {
        val written = mutableListOf<String>()
        val service = TranscriptionService(store, { currentLibrary() }, { canExtractAudio }, { now }, onWritten = { video, subtitle, language -> written += "$video $subtitle $language" })
        service.enqueue(listOf("Movies/Opave/Opave.mkv"))

        service.complete(service.claim("anna/pc")!!.id, "anna/pc", srt, "en")

        assertThat(written).containsExactly("Movies/Opave/Opave.mkv Opave.en.srt en")
    }

    @Test
    fun `should find the mkv a queued avi became`() {
        val avi = File(library, "Movies/Kebi/Old.avi").apply { parentFile.mkdirs(); writeText("video") }
        val service = service()
        service.enqueue(listOf("Movies/Kebi/Old.avi"))
        val mkv = File(library, "Movies/Kebi/Old.mkv")
        avi.renameTo(mkv)

        val job = service.claim("anna/pc")!!
        assertThat(service.complete(job.id, "anna/pc", srt, "en")).isEqualTo(TranscriptionService.Result.Written("Old.en.srt"))
    }

    @Test
    fun `should work off the language heard after a restart, but not twice`() {
        val video = video("Movies/Dobi/Dobi.mkv")
        val lost = mutableListOf<Runnable>()
        fun languages(executor: java.util.concurrent.Executor, tagged: MutableList<String>) =
            SpokenLanguages(InMemorySpokenLanguageStore(), executor, label = { file, language, _, _ -> tagged += "${file.name} $language"; null })
        val before = TranscriptionService(store, { library }, { true }, { now }, spokenLanguages = languages({ lost += it }, mutableListOf()))
        before.enqueue(listOf("Movies/Dobi/Dobi.mkv"), listOf("ja"), followSpoken = true)
        before.skip(before.claim("anna/pc")!!.id, "anna/pc", "de", probability = 0.95)
        assertThat(lost).hasSize(1)

        repeat(2) { restart ->
            val tagged = mutableListOf<String>()
            val other = mutableListOf<String>()
            var mounted: File? = null
            val service = TranscriptionService(store, { mounted }, { true }, { now }, spokenLanguages = languages({ it.run() }, tagged))
            service.onOtherLanguage = { path, language, done -> other += "$path $language"; done() }
            service.workOffUnfinished()
            service.writeLanguages()
            assertThat(tagged + other).isEmpty()

            mounted = library
            repeat(2) { service.workOffUnfinished(); service.writeLanguages() }
            assertThat(tagged).hasSize(1 - restart)
            assertThat(other).hasSize(1 - restart)
        }
        assertThat(store.records().single().toWrite).isNull()
        assertThat(store.records().single().isToFollow).isFalse()
        assertThat(video).exists()
    }

    @Test
    fun `should take the same subtitle again if boat was stopped after it wrote it`() {
        val video = video("Movies/Dobi/Dobi.mkv")
        val service = service()
        service.enqueue(listOf("Movies/Dobi/Dobi.mkv"))
        File(video.parentFile, "Dobi.en.srt").writeBytes(srt)

        assertThat(service.complete(service.claim("anna/pc")!!.id, "anna/pc", srt, "en")).isEqualTo(TranscriptionService.Result.Written("Dobi.en.srt"))
        assertThat(service.status("Movies/Dobi/Dobi.mkv")!!.state).isEqualTo(TranscriptionState.DONE)
    }

    @Test
    fun `should write the language by itself only into a video which gets no subtitle`() {
        val videos = listOf("First", "Embedding", "Downloading", "Done").map { "Movies/$it/$it.mkv" }.onEach(::video)
        val written = mutableListOf<String>()
        val order = mutableListOf<String>()
        val waiting = mutableSetOf(videos[1])
        var takes = true
        val languages = SpokenLanguages(InMemorySpokenLanguageStore().apply { onSave = { order += "language" } }, { it.run() }, label = { file, _, _, _ -> written += file.name; null })
        val service = TranscriptionService(
            store, { library }, { true }, { now }, spokenLanguages = languages, onWritten = { _, _, _ -> order += "subtitle" }, isEmbedding = { it in waiting }, takesSubtitles = { takes },
        )
        service.isToBeDownloaded = { it == videos[2] }
        videos.forEach { service.enqueue(listOf(it)); service.complete(service.claim("anna/pc")!!.id, "anna/pc", srt, "en", 0.95) }
        // known before the subtitle is put into the video, so it is written with it
        assertThat(order.take(2)).containsExactly("language", "subtitle")
        service.writeLanguages()
        assertThat(written).containsExactly("First.mkv", "Done.mkv")

        waiting.clear()
        repeat(2) { service.writeLanguages() }
        assertThat(written).containsExactly("First.mkv", "Done.mkv", "Embedding.mkv")

        // no subtitles are put into the videos any more
        takes = false
        service.writeLanguages()
        assertThat(written).hasSize(4)
        assertThat(store.records().mapNotNull { it.toWrite }).isEmpty()

        // one which waits for a client in the language it speaks waits with it
        takes = true
        video("Movies/Kebi/Kebi.mkv")
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("ja"))
        service.skip(service.claim("anna/pc")!!.id, "anna/pc", "de", probability = 0.95)
        service.enqueue(listOf("Movies/Kebi/Kebi.mkv"), listOf("de"))
        service.writeLanguages()
        assertThat(written).hasSize(4)
        service.failForGood(service.claim("anna/pc")!!.id, "anna/pc", "no")
        service.writeLanguages()
        assertThat(written.last()).isEqualTo("Kebi.mkv")
    }

    @Test
    fun `should keep a language for the file it was heard in, not for one which replaced it`() {
        val video = video("Movies/Dobi/Dobi.mkv")
        val heard = OpenSubtitlesHash.of(video)!!
        val size = video.length()
        val spokenStore = InMemorySpokenLanguageStore()
        fun service(languages: SpokenLanguages) = TranscriptionService(store, { library }, { true }, { now }, spokenLanguages = languages)
        val before = service(SpokenLanguages(spokenStore, { it.run() }))
        before.enqueue(listOf("Movies/Dobi/Dobi.mkv"), listOf("ja"))
        val id = before.claim("anna/pc")!!.id
        before.video(id, "anna/pc")

        // a better version came while the client worked on it, and boat was restarted
        video.writeText("better".padEnd(150_000, 'b'))
        val languages = SpokenLanguages(spokenStore, { it.run() })
        service(languages).skip(id, "anna/pc", "de", probability = 0.95, model = "small")

        assertThat(spokenStore.records.values).containsExactly(SpokenLanguageRecord(heard, "de", heard, size, "small"))
        assertThat(languages.of(video)).isNull()
        val old = File(library, "Movies/Dobi/Old.mkv").apply { writeText("Movies/Dobi/Dobi.mkv".padEnd(140_000, 'v')) }
        assertThat(languages.of(old)).isEqualTo("de")
    }
}
