package boat.torrent

import boat.torrent.TorrentHelper.evaluateRating
import boat.torrent.TorrentHelper.getNormalizedTorrentString
import boat.torrent.TorrentHelper.getNormalizedTorrentStringWithSpaces
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test

internal class TorrentHelperTest {
    @Test
    fun shouldCleanTorrentName() {
        val resultString = getNormalizedTorrentString("Test.Movie.2018.HDRip.x264.AC3.mp3-GROUP.mkv")
        Assertions.assertEquals("testmovie2018", resultString)
    }

    @Test
    fun shouldTakeReleaseTagsAsTextNotAsPatterns() {
        // "5.1" is a tag, "5x1" is not
        Assertions.assertEquals("room5x12019", getNormalizedTorrentString("Room.5x1.2019.1080p.mkv"))
        Assertions.assertEquals("room2019", getNormalizedTorrentString("Room.5.1.2019.1080p.mkv"))
    }

    @Test
    fun shouldCleanTorrentNameSecondMovie() {
        val resultString = getNormalizedTorrentString("Test.Movie.2.2019.HDRip.x264.AC3.mp3.-GROUP.mkv")
        Assertions.assertEquals("testmovie22019", resultString)
    }

    @Test
    fun shouldCleanTorrentNameThirdMovie() {
        val resultString = getNormalizedTorrentString("Planet Planet (2019) [WEBRip] [1080p] [GROUP] [GROUP]")
        Assertions.assertEquals("planetplanet2019", resultString)
    }

    @Test
    fun shouldRateTorrentName() {
        // Given
        val torrent1 = Torrent("Test")
        val torrent2 = Torrent("Test")
        torrent1.name = "Test.Movie.2.2019.HDRip.x264.AC3.mp3.-GROUP.mkvs"
        torrent1.seeder = 1
        torrent1.leecher = 1
        torrent1.sizeInMB = 1000.0
        torrent2.name = "Test.Movie.2018.HDRip.x264.AC3.mp3.-GROUP.mkvs"
        torrent2.seeder = 2
        torrent2.leecher = 1
        torrent2.sizeInMB = 2000.0
        // When
        evaluateRating(torrent1, "Test Movie")
        evaluateRating(torrent2, "Test Movie")
        // Then
        Assertions.assertTrue(torrent1.searchRating < torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentNameLongVsShort() {
        // Given
        val torrent1 = Torrent("Test")
        val torrent2 = Torrent("Test")
        torrent1.name = "Planet Planet S01E01 (2019) [WEBRip] [1080p] [GROUP] [GROUP]"
        torrent1.seeder = 2
        torrent1.leecher = 1
        torrent1.sizeInMB = 2000.0
        torrent2.name = "Planet Planet (2019) [WEBRip] [1080p] [GROUP] [GROUP]"
        torrent2.seeder = 2
        torrent2.leecher = 1
        torrent2.sizeInMB = 2000.0
        // When
        evaluateRating(torrent1, "Planet Movie")
        evaluateRating(torrent2, "Planet Movie")
        // Then
        Assertions.assertTrue(torrent1.searchRating < torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentContainsMoreVsLess() {
        // Given
        val torrent1 = Torrent("Test")
        val torrent2 = Torrent("Test")
        torrent1.name = "Test Title Planet S01E01 (2019) [WEBRip] [1080p] [GROUP] [GROUP]"
        torrent1.seeder = 2
        torrent1.leecher = 1
        torrent1.sizeInMB = 2000.0
        torrent2.name = "Test Planet (2019) [WEBRip] [1080p] [GROUP] [GROUP]"
        torrent2.seeder = 2
        torrent2.leecher = 1
        torrent2.sizeInMB = 2000.0
        // When
        evaluateRating(torrent1, "Test Title")
        evaluateRating(torrent2, "Test Title")
        // Then
        Assertions.assertTrue(torrent1.searchRating > torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentContainsMoreThanSearchVsLess() {
        // Given
        val torrent1 = Torrent("Test")
        val torrent2 = Torrent("Test")
        torrent1.name = "Test Title Planet (2019) [WEBRip] [1080p] [GROUP] [GROUP]"
        torrent1.seeder = 2
        torrent1.leecher = 1
        torrent1.sizeInMB = 2000.0
        torrent2.name = "Test Title (2019) [WEBRip] [1080p] [GROUP] [GROUP]"
        torrent2.seeder = 2
        torrent2.leecher = 1
        torrent2.sizeInMB = 2000.0
        // When
        evaluateRating(torrent1, "Test Title")
        evaluateRating(torrent2, "Test Title")
        // Then
        Assertions.assertTrue(torrent1.searchRating < torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentNameShouldNotReportInfinityCloseness() {
        // Given
        val torrent1 = Torrent("Test")
        torrent1.name = "[FileTracker.pl] Poleraf Zudofi - Pipadu Eseve 2006 miniserial [720p.HDDVD.x264.AC3-ESiR][Narrator PL][Alusia]"
        torrent1.seeder = 1
        torrent1.leecher = 1
        torrent1.sizeInMB = 1000.0


        // When
        evaluateRating(torrent1, "pipadu eseve 2006")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
    }

    //
    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsIncludingYear() {
        // Given
        val torrent1 = Torrent("Test")
        torrent1.name = "Movie.Title.2020.2160p.AMZN.WEB-DL.x265.10bit.HDR10plus.DDP5.1-SAZOGER"
        torrent1.seeder = 1
        torrent1.leecher = 1
        torrent1.sizeInMB = 1000.0

        // When
        evaluateRating(torrent1, "movie title")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
        Assertions.assertTrue(torrent1.debugRating.contains("📅"))
    }

    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsIncludingYear2() {
        // Given
        val torrent1 = Torrent("Test")
        torrent1.name = "Movie.Title.2020.2160p.DSNP.WEBRip.x265.10bit.HDR.DDP5.1.Atmos-SEMANTiCS"
        torrent1.seeder = 1
        torrent1.leecher = 1
        torrent1.sizeInMB = 1000.0

        // When
        evaluateRating(torrent1, "movie title")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
        Assertions.assertTrue(torrent1.debugRating.contains("📅"))
    }

    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsWithoutYear() {
        // Given
        val torrent1 = Torrent("Test")
        torrent1.name = "Movie.Title.2160p.AMZN.WEB-DL.x265.10bit.HDR10plus.DDP5.1-SAZOGER"
        torrent1.seeder = 1
        torrent1.leecher = 1
        torrent1.sizeInMB = 1000.0

        // When
        evaluateRating(torrent1, "movie title")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
        Assertions.assertFalse(torrent1.debugRating.contains("📅"))
    }

    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsWithExtraGarbage() {
        // Given
        val torrent1 = Torrent("Test")
        torrent1.name = "The.Movie.Of.books.2014.1080p,BluRay.H264.AAC.5.1.BADASSMEDIA"
        torrent1.seeder = 1
        torrent1.leecher = 1
        torrent1.sizeInMB = 1000.0

        // When
        evaluateRating(torrent1, "the movie of books")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
        Assertions.assertFalse(torrent1.debugRating.contains("\uD83D\uDD0D:2.40"))
    }

    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsWithSpacingChallenge() {
        // Given
        val torrent1 = Torrent("Test")
        torrent1.name = "The Movie of Books (2014) 3D BrRip x264 - YIFY"
        torrent1.seeder = 1
        torrent1.leecher = 1
        torrent1.sizeInMB = 1000.0
        val torrent2 = Torrent("Test")
        torrent2.name = "The Movie of Books (2014) 3D BrRip x264-YIFY"
        torrent2.seeder = 1
        torrent2.leecher = 1
        torrent2.sizeInMB = 1000.0

        // When
        evaluateRating(torrent1, "the movie of books")
        evaluateRating(torrent2, "the movie of books")
        // Then
        Assertions.assertTrue(torrent1.searchRating == torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentEqually() {
        // Given
        val torrent1 = Torrent("Test")
        val torrent2 = Torrent("Test")
        torrent1.name = "Test Title S03E01 720p WEBRip x264-WSUSOPUCOT [eztv]"
        torrent2.name = "Test Title S03E01 1080p WEBRip x264-WSUSOPUCOT[rarbg]"
        // When
        evaluateRating(torrent1, "Test Title S03E01")
        evaluateRating(torrent2, "Test Title S03E01")
        // Then
        Assertions.assertEquals(torrent1.searchRating, torrent2.searchRating)
    }

    @Disabled
    @Test
    fun shouldCleanTorrentNameAnimeSeries() {
        val resultString = getNormalizedTorrentStringWithSpaces("Bla Blub (2004) (1080p FUNI Dual Audio WEB-DL KaiDubs)")
        Assertions.assertEquals("Pagedupu Aleti 2004", resultString)
    }

    @Test
    fun determineMovieFileType() {
        // Given
        val filesFromTorrent = listOf(TorrentFile(name = "Test.Movie.mkv"))
        // When
        val typeOfMedia = TorrentHelper.determineTypeOfMedia(filesFromTorrent)
        // THen
        assertThat(typeOfMedia).isEqualTo(TorrentType.MOVIES)
    }

    @Test
    fun shouldRemoveSpecialCharactersFromTitle() {
        assertThat(TorrentHelper.removeSpecialCharacters("Mikizac: Ipamiraruk - Fuvavod")).isEqualTo("Mikizac Ipamiraruk Fuvavod")
        assertThat(TorrentHelper.removeSpecialCharacters("Opave's Etifan")).isEqualTo("Opaves Etifan")
        assertThat(TorrentHelper.removeSpecialCharacters("Die Ärzte: Live")).isEqualTo("Die Ärzte Live")
    }

    @Test
    fun shouldExtractNameFromDnIfDnIsTheLastParameter() {
        val torrent = Torrent.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969&dn=Some%20Movie%202020")
        Assertions.assertEquals("Some Movie 2020", TorrentHelper.extractTorrentName(torrent))
    }

    @Test
    fun shouldExtractNameWithOriginalCase() {
        val torrent = Torrent.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Some.Movie.2020.1080p&tr=udp%3A%2F%2Ftracker.org%3A6969")
        Assertions.assertEquals("Some.Movie.2020.1080p", TorrentHelper.extractTorrentName(torrent))
    }

    @Test
    fun shouldNeverExtractMagnetUriAsName() {
        listOf(
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=&tr=udp%3A%2F%2Ftracker.org%3A6969",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969&dn=Name",
        ).forEach { magnetUri ->
            val name = TorrentHelper.extractTorrentName(Torrent.of(magnetUri))
            assertThat(name).describedAs(magnetUri).doesNotContain("magnet:").doesNotContain("btih").doesNotContain("?").doesNotContain("&")
        }
    }

    @Test
    fun shouldFallbackToHashIfMagnetUriHasNoName() {
        val torrent = Torrent.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969")
        Assertions.assertEquals("10e93389d579ba4538c68b8d297268a81620fae2", TorrentHelper.extractTorrentName(torrent))
    }

    @Test
    fun shouldNotUseMagnetUriAsNameEvenIfSetAsName() {
        val torrent = Torrent.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Some.Movie.2020")
        torrent.name = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"
        Assertions.assertEquals("Some.Movie.2020", TorrentHelper.extractTorrentName(torrent))
    }

    @Test
    fun shouldExtractFileNameFromDirectDownloadUrl() {
        val torrent = Torrent.of("https://example.com/files/Some.Movie.2020.mkv?token=abc")
        Assertions.assertEquals("Some.Movie.2020.mkv", TorrentHelper.extractTorrentName(torrent))
    }

    @Test
    fun shouldDetectMagnetUriLikeNames() {
        Assertions.assertTrue(TorrentHelper.isMagnetUriLike("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"))
        Assertions.assertTrue(TorrentHelper.isMagnetUriLike(" MAGNET:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"))
        Assertions.assertTrue(TorrentHelper.isMagnetUriLike("xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"))
        Assertions.assertFalse(TorrentHelper.isMagnetUriLike("Some.Movie.2020.1080p"))
        Assertions.assertFalse(TorrentHelper.isMagnetUriLike("Munufama.Felife.2020"))
        Assertions.assertFalse(TorrentHelper.isMagnetUriLike(null))
    }

    @Test
    fun shouldKeepRemoteNameIfUsable() {
        val torrent = Torrent("Premiumize")
        torrent.name = "Some.Movie.2020.1080p"
        Assertions.assertEquals("Some.Movie.2020.1080p", TorrentHelper.resolveDownloadName(torrent, "Other Name"))
    }

    @Test
    fun shouldResolveDownloadNameFromTransferNameIfRemoteNameIsMagnetUri() {
        val torrent = Torrent("Premiumize")
        torrent.name = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"
        torrent.magnetUri = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"
        Assertions.assertEquals("Some Movie 2020", TorrentHelper.resolveDownloadName(torrent, "Some Movie 2020"))
    }

    @Test
    fun shouldResolveDownloadNameFromTransferUriIfAllNamesAreMagnetUris() {
        val torrent = Torrent("Premiumize")
        torrent.name = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"
        val resolvedName = TorrentHelper.resolveDownloadName(
            torrent,
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Some.Movie.2020&tr=udp%3A%2F%2Ftracker.org%3A6969"
        )
        Assertions.assertEquals("Some.Movie.2020", resolvedName)
    }

    @Test
    fun shouldResolveDownloadNameToHashAsLastResort() {
        val torrent = Torrent("Premiumize")
        torrent.name = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"
        torrent.magnetUri = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"
        Assertions.assertEquals("10e93389d579ba4538c68b8d297268a81620fae2", TorrentHelper.resolveDownloadName(torrent))
    }

    @Test
    fun shouldExtractTorrentSizeInMB() {
        Assertions.assertEquals(1536.0, TorrentHelper.extractTorrentSizeFromString("1.5 GB"))
        Assertions.assertEquals(1536.0, TorrentHelper.extractTorrentSizeFromString("1.5 GiB"))
        Assertions.assertEquals(700.0, TorrentHelper.extractTorrentSizeFromString("700 MB"))
        Assertions.assertEquals(700.0, TorrentHelper.extractTorrentSizeFromString("700.9 MiB"))
        Assertions.assertEquals(2048.0, TorrentHelper.extractTorrentSizeFromString("<b>2</b> GB"))
        Assertions.assertEquals(1024.0 * 1024.0, TorrentHelper.extractTorrentSizeFromString("1 TB"))
        Assertions.assertEquals(1.5 * 1024.0 * 1024.0, TorrentHelper.extractTorrentSizeFromString("1.5 TiB"))
        Assertions.assertEquals(1536.0, TorrentHelper.extractTorrentSizeFromString(Torrent("Test").apply { size = "1.5 GiB" }))
    }

    @Test
    fun shouldExtractZeroTorrentSizeFromUnparsableString() {
        Assertions.assertEquals(0.0, TorrentHelper.extractTorrentSizeFromString(""))
        Assertions.assertEquals(0.0, TorrentHelper.extractTorrentSizeFromString("unknown"))
        Assertions.assertEquals(0.0, TorrentHelper.extractTorrentSizeFromString("big GB"))
    }

    @Test
    fun shouldFormatByteCountHumanReadable() {
        assertThat(TorrentHelper.humanReadableByteCountBinary(0)).isEqualTo("0 B")
        assertThat(TorrentHelper.humanReadableByteCountBinary(1023)).isEqualTo("1023 B")
        assertThat(TorrentHelper.humanReadableByteCountBinary(-1)).isEqualTo("-1 B")
        // the decimal separator depends on the default locale
        assertThat(TorrentHelper.humanReadableByteCountBinary(1024)).matches("1[.,]00 KiB")
        assertThat(TorrentHelper.humanReadableByteCountBinary(1536)).matches("1[.,]50 KiB")
        assertThat(TorrentHelper.humanReadableByteCountBinary(-1024)).matches("-1[.,]00 KiB")
        assertThat(TorrentHelper.humanReadableByteCountBinary(1024L * 1024)).matches("1[.,]00 MiB")
        assertThat(TorrentHelper.humanReadableByteCountBinary(1024L * 1024 * 1024)).matches("1[.,]00 GiB")
        assertThat(TorrentHelper.humanReadableByteCountBinary(Long.MAX_VALUE)).matches("8[.,]00 EiB")
        assertThat(TorrentHelper.humanReadableByteCountBinary(Long.MIN_VALUE)).matches("-8[.,]00 EiB")
    }

    @Test
    fun shouldFormatDuration() {
        assertThat(TorrentHelper.formatDuration(java.time.Duration.ZERO)).isEqualTo("D: 0hrs 0min 0sec")
        assertThat(TorrentHelper.formatDuration(java.time.Duration.ofSeconds(3725))).isEqualTo("D: 1hrs 2min 5sec")
        assertThat(TorrentHelper.formatDuration(java.time.Duration.ofDays(2).plusHours(3).plusMinutes(4).plusSeconds(5)))
            .isEqualTo("D: 2days 3hrs 4min 5sec")
    }

    private fun withName(name: String) = Torrent("Test").apply {
        this.name = name
        sizeInMB = 1000.0
        magnetUri = "magnet:?xt=urn:btih:abc"
    }

    @Test
    fun shouldDropBadQualityAndExplicitTorrents() {
        Assertions.assertFalse(TorrentHelper.isValidTorrent(withName("Movie.2020.HDCAM.x264")))
        Assertions.assertFalse(TorrentHelper.isValidTorrent(withName("Movie.2020.TS.x264")))
        Assertions.assertFalse(TorrentHelper.isValidTorrent(withName("Movie 2020 TELESYNC")))
        Assertions.assertTrue(TorrentHelper.isExplicitContent(withName("Some XXX title"), ""))
    }

    @Test
    fun shouldFilterExplicitContent() {
        Assertions.assertTrue(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "Some.Title.XXX.1080p" }, "Some Title"))
        Assertions.assertTrue(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "Some Porn title" }, "Some title"))
        Assertions.assertFalse(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "Movie.2020.1080p" }, "Movie"))
    }

    @Test
    fun shouldKeepTheMovieXxxWhenSearchingForIt() {
        Assertions.assertFalse(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "xXx.2002.1080p.BluRay.x264" }, "xxx 2002"))
        Assertions.assertFalse(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "XXX (2002) [1080p]" }, "xXx"))
        Assertions.assertFalse(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "xXx.State.of.the.Union.2005.720p" }, "xxx state of the union"))
        Assertions.assertFalse(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "[ETRG] xXx Return of Xpotuz Cage 2017" }, "xxx return of xpotuz cage"))
    }

    @Test
    fun shouldFilterAdultReleasesWhenSearchingForTheMovieXxx() {
        // XXX as a tag after another title
        Assertions.assertTrue(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "Some.Title.2002.XXX.1080p" }, "xxx 2002"))
        // the search only contains xxx inside another word
        Assertions.assertTrue(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "XXX.Some.Title" }, "xxxl"))
        Assertions.assertTrue(TorrentHelper.isExplicitContent(Torrent("Test").apply { name = "xXx Porn Parody" }, "xxx"))
    }

    @Test
    fun shouldDetectAiUpscales() {
        Assertions.assertTrue(TorrentHelper.isAiUpscale("Kiru Fu Hgamot 2004 4K.Ai.mkv", "Kiru Fu Hgamot 2004"))
        Assertions.assertTrue(TorrentHelper.isAiUpscale("Movie.1995.2160p.AI.Upscaled.x265", "Movie"))
        Assertions.assertTrue(TorrentHelper.isAiUpscale("Movie.1995.4K.Upscale.HEVC", "Movie"))
        Assertions.assertTrue(TorrentHelper.isAiUpscale("Movie (1995) [AI] 4K", "Movie"))
        Assertions.assertFalse(TorrentHelper.isAiUpscale("Kiru Fu Hgamot 2004 1080p BluRay x264", "Kiru Fu Hgamot 2004"))
        Assertions.assertFalse(TorrentHelper.isAiUpscale("A.I.Artificial.Intelligence.2001.1080p.BluRay", "Artificial Intelligence"))
        Assertions.assertFalse(TorrentHelper.isAiUpscale("Chain.2020.1080p.WEB", "Chain"))
        Assertions.assertFalse(TorrentHelper.isAiUpscale("Ai.Weiwei.Never.Sorry.2012.1080p", "Ai Weiwei"))
        Assertions.assertFalse(TorrentHelper.isAiUpscale("A.I.Artificial.Intelligence.4K.AI", "A.I. Artificial Intelligence"))
    }

    @Test
    fun shouldRateAiUpscalesBehindRealReleases() {
        val upscale = Torrent("Test").apply { name = "Kiru.Fu.Hgamot.2004.4K.Ai.mkv"; seeder = 50; leecher = 1; sizeInMB = 14000.0 }
        val release = Torrent("Test").apply { name = "Kiru.Fu.Hgamot.2004.1080p.BluRay.x264-GRP.mkv"; seeder = 10; leecher = 1; sizeInMB = 2000.0 }

        evaluateRating(upscale, "Kiru Fu Hgamot 2004")
        evaluateRating(release, "Kiru Fu Hgamot 2004")

        Assertions.assertTrue(upscale.searchRating < release.searchRating)
        Assertions.assertTrue(upscale.debugRating.contains("🤖"))
        Assertions.assertFalse(release.debugRating.contains("🤖"))
    }

    @Test
    fun shouldDetectFullBluRayAndDvdDiscs() {
        listOf(
            "Kiru.Fu.Hgamot.2004.COMPLETE.BLURAY-GRP", "Kiru Fu Hgamot 2004 1080p Complete Blu-ray AVC DTS-HD MA 5.1",
            "Kiru.Fu.Hgamot.2004.COMPLETE.UHD.BLURAY-GRP", "Kiru.Fu.Hgamot.2004.2160p.UHD.BluRay.BD66", "Kiru Fu Hgamot (2004) BD50",
            "Kiru.Fu.Hgamot.2004.BDMV", "Kiru Fu Hgamot 2004 Full BD", "Kiru.Fu.Hgamot.2004.1080p.BluRay.ISO", "Kiru.Fu.Hgamot.2004.BD-ISO",
            "Kiru.Fu.Hgamot.2004.DVD9-GRP", "Kiru Fu Hgamot 2004 DVD5 PAL", "Kiru.Fu.Hgamot.2004.PAL.DVDR-GRP", "Kiru.Fu.Hgamot.2004.NTSC.DVD-R",
            "Kiru Fu Hgamot 2004 VIDEO_TS", "Kiru Fu Hgamot 2004 Full DVD", "Kiru.Fu.Hgamot.2004.COMPLETE.DVD-GRP", "Kiru.Fu.Hgamot.2004.DVD.ISO",
        ).forEach { Assertions.assertTrue(TorrentHelper.isFullDisc(it), it) }
        listOf(
            "Kiru.Fu.Hgamot.2004.1080p.BluRay.x264-GRP", "Kiru.Fu.Hgamot.2004.1080p.BluRay.REMUX.AVC.DTS-HD.MA.5.1-GRP",
            "Kiru.Fu.Hgamot.2004.Complete.Series.1080p.WEB", "Isola.2004.1080p.BluRay", "Kiru.Fu.Hgamot.BD25th.Anniversary.1080p",
            "Kiru.Fu.Hgamot.2004.1080p.BDRip", "Kiru.Fu.Hgamot.2004.DVDRip.XviD-GRP", "Kiru.Fu.Hgamot.2004.DVDScr", "Kiru.Fu.Hgamot.2004.DVD.REMUX",
            "Kiru.Fu.Hgamot.2004.Complete.DVDRip", "Kiru.Fu.Hgamot.DVD.1080p.x264", "Kiru.Fu.Hgamot.2004.DVD-Rip",
        ).forEach { Assertions.assertFalse(TorrentHelper.isFullDisc(it), it) }
    }

    @Test
    fun shouldRateFullDiscsBehindReleases() {
        val disc = Torrent("Test").apply { name = "Kiru.Fu.Hgamot.2004.COMPLETE.BLURAY-GRP"; seeder = 50; leecher = 1; sizeInMB = 45000.0 }
        val release = Torrent("Test").apply { name = "Kiru.Fu.Hgamot.2004.1080p.BluRay.x264-GRP"; seeder = 10; leecher = 1; sizeInMB = 9000.0 }

        evaluateRating(disc, "Kiru Fu Hgamot 2004")
        evaluateRating(release, "Kiru Fu Hgamot 2004")

        Assertions.assertTrue(disc.searchRating < release.searchRating)
        Assertions.assertTrue(disc.debugRating.contains("💿"))
        Assertions.assertFalse(release.debugRating.contains("💿"))
    }

    @Test
    fun shouldKeepGoodTorrentsContainingBadQualityLetters() {
        Assertions.assertTrue(TorrentHelper.isValidTorrent(withName("Movie.2020.1080p.BluRay.x264")))
        Assertions.assertTrue(TorrentHelper.isValidTorrent(withName("Sika.2020.1080p.WEB")))
        Assertions.assertTrue(TorrentHelper.isValidTorrent(withName("Cuvi.2019.1080p.WEB")))
    }

    @Test
    fun shouldValidateTorrents() {
        val validTorrent = Torrent("Test").apply {
            name = "Movie.2020.1080p.BluRay"
            sizeInMB = 1000.0
            magnetUri = "magnet:?xt=urn:btih:abc"
        }
        Assertions.assertTrue(TorrentHelper.isValidTorrent(validTorrent))
        Assertions.assertFalse(TorrentHelper.isValidTorrent(validTorrent.copy(sizeInMB = 0.0)))
        Assertions.assertFalse(TorrentHelper.isValidTorrent(validTorrent.copy(magnetUri = " ")))
        Assertions.assertFalse(TorrentHelper.isValidTorrent(validTorrent.copy(name = "Movie.2020.HDCAM")))
        // explicit content is filtered with the search name by the TorrentSearchEngineService
        Assertions.assertTrue(TorrentHelper.isValidTorrent(validTorrent.copy(name = "xXx.2002.1080p.BluRay")))
    }

    @Test
    fun shouldBuildMagnetUriFromHash() {
        Assertions.assertEquals(
            "magnet:?xt=urn:btih:abc&dn=My+Movie+%281999%29&tr=http://tracker.opentrackr.org:1337/announce",
            TorrentHelper.buildMagnetUriFromHash("abc", "My Movie (1999)")
        )
    }

    @Test
    fun shouldDetermineTypeOfMediaFromFiles() {
        Assertions.assertEquals(TorrentType.TRANSFER, TorrentHelper.determineTypeOfMedia(emptyList<TorrentFile>()))
        Assertions.assertEquals(
            TorrentType.SERIES_SHOWS,
            TorrentHelper.determineTypeOfMedia(listOf(TorrentFile(name = "Show.S01E01.mkv"), TorrentFile(name = "Show.S01E02.mkv"), TorrentFile(name = "info.nfo")))
        )
        Assertions.assertEquals(
            TorrentType.MOVIES,
            TorrentHelper.determineTypeOfMedia(listOf(TorrentFile(name = "Movie.2020.1080p.mkv"), TorrentFile(name = "sample.txt")))
        )
        Assertions.assertEquals(
            TorrentType.TRANSFER,
            TorrentHelper.determineTypeOfMedia(listOf(TorrentFile(name = "Book.pdf"), TorrentFile(name = "Cover.jpg")))
        )
    }

    @Test
    fun shouldDetermineTypeOfMediaFromFileName() {
        Assertions.assertEquals(TorrentType.MOVIES, TorrentHelper.determineTypeOfMedia("Movie.2020.1080p.mkv"))
        Assertions.assertEquals(TorrentType.MOVIES, TorrentHelper.determineTypeOfMedia("movie 2020 1080p mp4"))
        Assertions.assertEquals(TorrentType.MOVIES, TorrentHelper.determineTypeOfMedia("Movie.2020.TS"))
        Assertions.assertEquals(TorrentType.SERIES_SHOWS, TorrentHelper.determineTypeOfMedia("Show.S01E01.720p.MKV"))
        Assertions.assertEquals(TorrentType.SERIES_SHOWS, TorrentHelper.determineTypeOfMedia("Show Season 1 Episode 1.avi"))
        Assertions.assertEquals(TorrentType.TRANSFER, TorrentHelper.determineTypeOfMedia("Book.pdf"))
    }

    @Test
    fun shouldNotDetermineNamesEndingLikeAnExtensionAsMedia() {
        Assertions.assertEquals(TorrentType.TRANSFER, TorrentHelper.determineTypeOfMedia("Cuvi"))
        Assertions.assertEquals(TorrentType.TRANSFER, TorrentHelper.determineTypeOfMedia("Lofupa Tekod Shorts"))
        Assertions.assertEquals(TorrentType.TRANSFER, TorrentHelper.determineTypeOfMedia("Remov"))
        Assertions.assertEquals(TorrentType.TRANSFER, TorrentHelper.determineTypeOfMedia("Notes.txt"))
    }

    @Test
    fun shouldPercentEncodeHashBytesWithoutPlusForSpace() {
        val bytes = byteArrayOf(0x41, 0x20, 0x00, 0xff.toByte(), 0x7e, 0x2b, 0x2d, 0x30)

        Assertions.assertEquals("A%20%00%FF~%2B-0", TorrentHelper.urlEncode(bytes))
        Assertions.assertEquals("", TorrentHelper.urlEncode(ByteArray(0)))
    }

    @Test
    fun shouldReadTheYearsOfTheTitlePartOfAReleaseName() {
        assertThat(TorrentHelper.releaseYears("Dobi.x.Dobi.2011.S01.1080p.WEB")).containsExactly(2011)
        assertThat(TorrentHelper.releaseYears("Dobi x Dobi (1999) S01-S03")).containsExactly(1999)
        assertThat(TorrentHelper.releaseYears("Dobi.1999-2001.Complete")).containsExactly(1999, 2001)
        // the year behind the season is the one of the season, not of the show
        assertThat(TorrentHelper.releaseYears("Dobi.S05.2019.1080p")).isEmpty()
        assertThat(TorrentHelper.releaseYears("Dobi.Season.2.2019")).isEmpty()
        // resolutions, bitrates and years which are none
        assertThat(TorrentHelper.releaseYears("Dobi.1920x1080.2000kbps.h264")).isEmpty()
        assertThat(TorrentHelper.releaseYears("Dobi.2160p.x265")).isEmpty()
        assertThat(TorrentHelper.releaseYears("Dobi 2999")).isEmpty()
        // a movie with a year in its title
        assertThat(TorrentHelper.releaseYears("Nuk.2012.2009.1080p")).containsExactly(2012, 2009)
    }

    @Test
    fun shouldMatchTheYearOfTheSelectedTitle() {
        assertThat(TorrentHelper.yearMatchOf("Dobi.2011.S01", 2011)).isEqualTo(TorrentHelper.YearMatch.MATCH)
        // the databases and the releases differ by a year
        assertThat(TorrentHelper.yearMatchOf("Dobi.2010.1080p", 2011)).isEqualTo(TorrentHelper.YearMatch.MATCH)
        assertThat(TorrentHelper.yearMatchOf("Dobi.1999.S01", 2011)).isEqualTo(TorrentHelper.YearMatch.MISMATCH)
        assertThat(TorrentHelper.yearMatchOf("Dobi.S01.1080p", 2011)).isEqualTo(TorrentHelper.YearMatch.UNKNOWN)
        assertThat(TorrentHelper.yearMatchOf("Dobi.1999.S01", null)).isEqualTo(TorrentHelper.YearMatch.UNKNOWN)
        assertThat(TorrentHelper.yearMatchOf("Nuk.2012.2009.1080p", 2009)).isEqualTo(TorrentHelper.YearMatch.MATCH)
    }

    private fun release(name: String) = Torrent("Test").apply {
        this.name = name; seeder = 10; leecher = 2; sizeInMB = 2000.0
    }

    @Test
    fun shouldRateTheReleaseOfTheSelectedYearAboveAnotherOneOfTheSameTitle() {
        val newer = release("Dobi.x.Dobi.2011.S01.1080p.WEB.x264")
        val older = release("Dobi.x.Dobi.1999.S01.1080p.WEB.x264")
        val noYear = release("Dobi.x.Dobi.S01.1080p.WEB.x264")

        listOf(newer, older, noYear).forEach { evaluateRating(it, "Dobi x Dobi S01", mediaYear = 2011) }

        assertThat(newer.searchRating).isGreaterThan(noYear.searchRating)
        assertThat(noYear.searchRating).isGreaterThan(older.searchRating)
        assertThat(older.debugRating).contains("📅❌")
        assertThat(newer.debugRating).doesNotContain("📅❌")
    }

    @Test
    fun shouldRateAsBeforeWithoutTheYearOfTheTitle() {
        val newer = release("Dobi.x.Dobi.2011.S01.1080p.WEB.x264")
        val older = release("Dobi.x.Dobi.1999.S01.1080p.WEB.x264")

        evaluateRating(newer, "Dobi x Dobi S01")
        evaluateRating(older, "Dobi x Dobi S01")

        assertThat(newer.searchRating).isEqualTo(older.searchRating)
        assertThat(older.debugRating).doesNotContain("📅❌")
    }

    @Test
    fun shouldRateTheSameWithDoubleSpacesInTheSearch() {
        fun rating(search: String) = TorrentHelper.evaluateRating(
            Torrent("E").apply { name = "Opave.2010.1080p.BluRay.x264-GRP"; sizeInMB = 4000.0; seeder = 10; leecher = 1 }, search
        ).searchRating

        assertThat(rating("Opave  Xyzzy")).isEqualTo(rating("Opave Xyzzy"))
    }

    @Test
    fun shouldReadTheReleaseTagsWithoutEmptyOnes() {
        assertThat(TorrentService(null).getReleaseTags()).isNotEmpty.noneMatch { it.isBlank() || it != it.trim() }
    }

    @Test
    fun shouldCompareTorrentsBySizeBothWays() {
        val small = Torrent("E").apply { sizeInMB = 700.0 }
        val big = Torrent("E").apply { sizeInMB = 4000.0 }
        val sameSize = Torrent("F").apply { sizeInMB = 700.0 }

        assertThat(small.compareTo(big)).isNegative
        assertThat(big.compareTo(small)).isPositive
        assertThat(small.compareTo(sameSize)).isZero
        assertThat(listOf(big, small, sameSize).sorted()).containsExactly(small, sameSize, big)
    }
}
