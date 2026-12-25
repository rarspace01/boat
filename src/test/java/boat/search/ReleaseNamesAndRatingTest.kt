package boat.search

import boat.releases.MagnetUris
import boat.releases.TorrentType
import boat.releases.ReleaseNames
import boat.search.TorrentRating.evaluateRating
import boat.releases.ReleaseNames.getNormalizedTorrentString
import boat.releases.ReleaseNames.getNormalizedTorrentStringWithSpaces
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import boat.core.Formatting
import boat.core.TorrentFile

internal class ReleaseNamesAndRatingTest {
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
        var torrent1 = SearchHit("Test", name = "Test.Movie.2.2019.HDRip.x264.AC3.mp3.-GROUP.mkvs", seeder = 1, leecher = 1, sizeInMB = 1000.0)
        var torrent2 = SearchHit("Test", name = "Test.Movie.2018.HDRip.x264.AC3.mp3.-GROUP.mkvs", seeder = 2, leecher = 1, sizeInMB = 2000.0)
        // When
        torrent1 = evaluateRating(torrent1, "Test Movie")
        torrent2 = evaluateRating(torrent2, "Test Movie")
        // Then
        Assertions.assertTrue(torrent1.searchRating < torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentNameLongVsShort() {
        // Given
        var torrent1 = SearchHit("Test", name = "Planet Planet S01E01 (2019) [WEBRip] [1080p] [GROUP] [GROUP]", seeder = 2, leecher = 1, sizeInMB = 2000.0)
        var torrent2 = SearchHit("Test", name = "Planet Planet (2019) [WEBRip] [1080p] [GROUP] [GROUP]", seeder = 2, leecher = 1, sizeInMB = 2000.0)
        // When
        torrent1 = evaluateRating(torrent1, "Planet Movie")
        torrent2 = evaluateRating(torrent2, "Planet Movie")
        // Then
        Assertions.assertTrue(torrent1.searchRating < torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentContainsMoreVsLess() {
        // Given
        var torrent1 = SearchHit("Test", name = "Test Title Planet S01E01 (2019) [WEBRip] [1080p] [GROUP] [GROUP]", seeder = 2, leecher = 1, sizeInMB = 2000.0)
        var torrent2 = SearchHit("Test", name = "Test Planet (2019) [WEBRip] [1080p] [GROUP] [GROUP]", seeder = 2, leecher = 1, sizeInMB = 2000.0)
        // When
        torrent1 = evaluateRating(torrent1, "Test Title")
        torrent2 = evaluateRating(torrent2, "Test Title")
        // Then
        Assertions.assertTrue(torrent1.searchRating > torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentContainsMoreThanSearchVsLess() {
        // Given
        var torrent1 = SearchHit("Test", name = "Test Title Planet (2019) [WEBRip] [1080p] [GROUP] [GROUP]", seeder = 2, leecher = 1, sizeInMB = 2000.0)
        var torrent2 = SearchHit("Test", name = "Test Title (2019) [WEBRip] [1080p] [GROUP] [GROUP]", seeder = 2, leecher = 1, sizeInMB = 2000.0)
        // When
        torrent1 = evaluateRating(torrent1, "Test Title")
        torrent2 = evaluateRating(torrent2, "Test Title")
        // Then
        Assertions.assertTrue(torrent1.searchRating < torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentNameShouldNotReportInfinityCloseness() {
        // Given
        var torrent1 = SearchHit("Test", name = "[FileTracker.pl] Poleraf Zudofi - Pipadu Eseve 2006 miniserial [720p.HDDVD.x264.AC3-ESiR][Narrator PL][Alusia]", seeder = 1, leecher = 1, sizeInMB = 1000.0)


        // When
        torrent1 = evaluateRating(torrent1, "pipadu eseve 2006")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
    }

    //
    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsIncludingYear() {
        // Given
        var torrent1 = SearchHit("Test", name = "Movie.Title.2020.2160p.AMZN.WEB-DL.x265.10bit.HDR10plus.DDP5.1-SAZOGER", seeder = 1, leecher = 1, sizeInMB = 1000.0)

        // When
        torrent1 = evaluateRating(torrent1, "movie title")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
        Assertions.assertTrue(torrent1.debugRating.contains("📅"))
    }

    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsIncludingYear2() {
        // Given
        var torrent1 = SearchHit("Test", name = "Movie.Title.2020.2160p.DSNP.WEBRip.x265.10bit.HDR.DDP5.1.Atmos-SEMANTiCS", seeder = 1, leecher = 1, sizeInMB = 1000.0)

        // When
        torrent1 = evaluateRating(torrent1, "movie title")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
        Assertions.assertTrue(torrent1.debugRating.contains("📅"))
    }

    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsWithoutYear() {
        // Given
        var torrent1 = SearchHit("Test", name = "Movie.Title.2160p.AMZN.WEB-DL.x265.10bit.HDR10plus.DDP5.1-SAZOGER", seeder = 1, leecher = 1, sizeInMB = 1000.0)

        // When
        torrent1 = evaluateRating(torrent1, "movie title")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
        Assertions.assertFalse(torrent1.debugRating.contains("📅"))
    }

    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsWithExtraGarbage() {
        // Given
        var torrent1 = SearchHit("Test", name = "The.Movie.Of.books.2014.1080p,BluRay.H264.AAC.5.1.BADASSMEDIA", seeder = 1, leecher = 1, sizeInMB = 1000.0)

        // When
        torrent1 = evaluateRating(torrent1, "the movie of books")
        // Then
        Assertions.assertTrue(torrent1.searchRating > 0)
        Assertions.assertFalse(torrent1.debugRating.contains("\uD83D\uDD0D:2.40"))
    }

    @Test
    fun shouldRateTorrentNameShouldDetectAllWordsWithSpacingChallenge() {
        // Given
        var torrent1 = SearchHit("Test", name = "The Movie of Books (2014) 3D BrRip x264 - YIFY", seeder = 1, leecher = 1, sizeInMB = 1000.0)
        var torrent2 = SearchHit("Test", name = "The Movie of Books (2014) 3D BrRip x264-YIFY", seeder = 1, leecher = 1, sizeInMB = 1000.0)

        // When
        torrent1 = evaluateRating(torrent1, "the movie of books")
        torrent2 = evaluateRating(torrent2, "the movie of books")
        // Then
        Assertions.assertTrue(torrent1.searchRating == torrent2.searchRating)
    }

    @Test
    fun shouldRateTorrentEqually() {
        // Given
        var torrent1 = SearchHit("Test", name = "Test Title S03E01 720p WEBRip x264-WSUSOPUCOT [eztv]")
        var torrent2 = SearchHit("Test", name = "Test Title S03E01 1080p WEBRip x264-WSUSOPUCOT[rarbg]")
        // When
        torrent1 = evaluateRating(torrent1, "Test Title S03E01")
        torrent2 = evaluateRating(torrent2, "Test Title S03E01")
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
        val typeOfMedia = ReleaseNames.determineTypeOfMedia(filesFromTorrent)
        // THen
        assertThat(typeOfMedia).isEqualTo(TorrentType.MOVIES)
    }

    @Test
    fun shouldRemoveSpecialCharactersFromTitle() {
        assertThat(ReleaseNames.removeSpecialCharacters("Mikizac: Ipamiraruk - Fuvavod")).isEqualTo("Mikizac Ipamiraruk Fuvavod")
        assertThat(ReleaseNames.removeSpecialCharacters("Opave's Etifan")).isEqualTo("Opaves Etifan")
        assertThat(ReleaseNames.removeSpecialCharacters("Die Ärzte: Live")).isEqualTo("Die Ärzte Live")
    }

    @Test
    fun shouldExtractNameFromDnIfDnIsTheLastParameter() {
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969&dn=Some%20Movie%202020")
        Assertions.assertEquals("Some Movie 2020", torrent.releaseName)
    }

    @Test
    fun shouldExtractNameWithOriginalCase() {
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Some.Movie.2020.1080p&tr=udp%3A%2F%2Ftracker.org%3A6969")
        Assertions.assertEquals("Some.Movie.2020.1080p", torrent.releaseName)
    }

    @Test
    fun shouldNeverExtractMagnetUriAsName() {
        listOf(
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=&tr=udp%3A%2F%2Ftracker.org%3A6969",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969&dn=Name",
        ).forEach { magnetUri ->
            val name = SearchHit.of(magnetUri).releaseName
            assertThat(name).describedAs(magnetUri).doesNotContain("magnet:").doesNotContain("btih").doesNotContain("?").doesNotContain("&")
        }
    }

    @Test
    fun shouldFallbackToHashIfMagnetUriHasNoName() {
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&tr=udp%3A%2F%2Ftracker.org%3A6969")
        Assertions.assertEquals("10e93389d579ba4538c68b8d297268a81620fae2", torrent.releaseName)
    }

    @Test
    fun shouldNotUseMagnetUriAsNameEvenIfSetAsName() {
        val torrent = SearchHit.of("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Some.Movie.2020")
            .copy(name = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2")
        Assertions.assertEquals("Some.Movie.2020", torrent.releaseName)
    }

    @Test
    fun shouldExtractFileNameFromDirectDownloadUrl() {
        val torrent = SearchHit.of("https://example.com/files/Some.Movie.2020.mkv?token=abc")
        Assertions.assertEquals("Some.Movie.2020.mkv", torrent.releaseName)
    }

    @Test
    fun shouldDetectMagnetUriLikeNames() {
        Assertions.assertTrue(ReleaseNames.isMagnetUriLike("magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"))
        Assertions.assertTrue(ReleaseNames.isMagnetUriLike(" MAGNET:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"))
        Assertions.assertTrue(ReleaseNames.isMagnetUriLike("xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"))
        Assertions.assertFalse(ReleaseNames.isMagnetUriLike("Some.Movie.2020.1080p"))
        Assertions.assertFalse(ReleaseNames.isMagnetUriLike("Munufama.Felife.2020"))
        Assertions.assertFalse(ReleaseNames.isMagnetUriLike(null))
    }

    @Test
    fun shouldKeepRemoteNameIfUsable() {
        Assertions.assertEquals("Some.Movie.2020.1080p", ReleaseNames.resolveDownloadName("Some.Movie.2020.1080p", "", "Other Name"))
    }

    @Test
    fun shouldResolveDownloadNameFromTransferNameIfRemoteNameIsMagnetUri() {
        val magnet = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"
        Assertions.assertEquals("Some Movie 2020", ReleaseNames.resolveDownloadName(magnet, magnet, "Some Movie 2020"))
    }

    @Test
    fun shouldResolveDownloadNameFromTransferUriIfAllNamesAreMagnetUris() {
        val resolvedName = ReleaseNames.resolveDownloadName(
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2",
            "",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2",
            "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2&dn=Some.Movie.2020&tr=udp%3A%2F%2Ftracker.org%3A6969"
        )
        Assertions.assertEquals("Some.Movie.2020", resolvedName)
    }

    @Test
    fun shouldResolveDownloadNameToHashAsLastResort() {
        val magnet = "magnet:?xt=urn:btih:10e93389d579ba4538c68b8d297268a81620fae2"
        Assertions.assertEquals("10e93389d579ba4538c68b8d297268a81620fae2", ReleaseNames.resolveDownloadName(magnet, magnet))
    }

    @Test
    fun shouldExtractTorrentSizeInMB() {
        Assertions.assertEquals(1536.0, ReleaseNames.extractTorrentSizeFromString("1.5 GB"))
        Assertions.assertEquals(1536.0, ReleaseNames.extractTorrentSizeFromString("1.5 GiB"))
        Assertions.assertEquals(700.0, ReleaseNames.extractTorrentSizeFromString("700 MB"))
        Assertions.assertEquals(700.0, ReleaseNames.extractTorrentSizeFromString("700.9 MiB"))
        Assertions.assertEquals(2048.0, ReleaseNames.extractTorrentSizeFromString("<b>2</b> GB"))
        Assertions.assertEquals(1024.0 * 1024.0, ReleaseNames.extractTorrentSizeFromString("1 TB"))
        Assertions.assertEquals(1.5 * 1024.0 * 1024.0, ReleaseNames.extractTorrentSizeFromString("1.5 TiB"))
    }

    @Test
    fun shouldExtractZeroTorrentSizeFromUnparsableString() {
        Assertions.assertEquals(0.0, ReleaseNames.extractTorrentSizeFromString(""))
        Assertions.assertEquals(0.0, ReleaseNames.extractTorrentSizeFromString("unknown"))
        Assertions.assertEquals(0.0, ReleaseNames.extractTorrentSizeFromString("big GB"))
    }

    @Test
    fun shouldFormatByteCountHumanReadable() {
        assertThat(Formatting.humanReadableByteCountBinary(0)).isEqualTo("0 B")
        assertThat(Formatting.humanReadableByteCountBinary(1023)).isEqualTo("1023 B")
        assertThat(Formatting.humanReadableByteCountBinary(-1)).isEqualTo("-1 B")
        // the decimal separator depends on the default locale
        assertThat(Formatting.humanReadableByteCountBinary(1024)).matches("1[.,]00 KiB")
        assertThat(Formatting.humanReadableByteCountBinary(1536)).matches("1[.,]50 KiB")
        assertThat(Formatting.humanReadableByteCountBinary(-1024)).matches("-1[.,]00 KiB")
        assertThat(Formatting.humanReadableByteCountBinary(1024L * 1024)).matches("1[.,]00 MiB")
        assertThat(Formatting.humanReadableByteCountBinary(1024L * 1024 * 1024)).matches("1[.,]00 GiB")
        assertThat(Formatting.humanReadableByteCountBinary(Long.MAX_VALUE)).matches("8[.,]00 EiB")
        assertThat(Formatting.humanReadableByteCountBinary(Long.MIN_VALUE)).matches("-8[.,]00 EiB")
    }

    @Test
    fun shouldFormatDuration() {
        assertThat(Formatting.formatDuration(java.time.Duration.ZERO)).isEqualTo("D: 0hrs 0min 0sec")
        assertThat(Formatting.formatDuration(java.time.Duration.ofSeconds(3725))).isEqualTo("D: 1hrs 2min 5sec")
        assertThat(Formatting.formatDuration(java.time.Duration.ofDays(2).plusHours(3).plusMinutes(4).plusSeconds(5)))
            .isEqualTo("D: 2days 3hrs 4min 5sec")
    }

    private fun withName(name: String) = SearchHit("Test", name = name, sizeInMB = 1000.0, magnetUri = "magnet:?xt=urn:btih:abc")

    @Test
    fun shouldDropBadQualityAndExplicitTorrents() {
        Assertions.assertFalse(TorrentRating.isValidTorrent(withName("Movie.2020.HDCAM.x264")))
        Assertions.assertFalse(TorrentRating.isValidTorrent(withName("Movie.2020.TS.x264")))
        Assertions.assertFalse(TorrentRating.isValidTorrent(withName("Movie 2020 TELESYNC")))
        Assertions.assertTrue(TorrentRating.isExplicitContent(withName("Some XXX title"), ""))
    }

    @Test
    fun shouldFilterExplicitContent() {
        Assertions.assertTrue(TorrentRating.isExplicitContent(SearchHit("Test", name = "Some.Title.XXX.1080p"), "Some Title"))
        Assertions.assertTrue(TorrentRating.isExplicitContent(SearchHit("Test", name = "Some Porn title"), "Some title"))
        Assertions.assertFalse(TorrentRating.isExplicitContent(SearchHit("Test", name = "Movie.2020.1080p"), "Movie"))
    }

    @Test
    fun shouldFilterExplicitContentWithoutTheXxxTag() {
        fun isExplicit(name: String, search: String) = TorrentRating.isExplicitContent(SearchHit("Test", name = name), search)

        Assertions.assertTrue(isExplicit("Slut Kevus #3 2017 WEB-DL 2160p Dobi Scenes", "Dobi 2016"))
        Assertions.assertTrue(isExplicit("Kevus 3 (Evil Angel) 2017 WEB-DL 2160p", "Kevus"))
        Assertions.assertTrue(isExplicit("Kevus.EvilAngel.2017.1080p", "Kevus"))
        // only whole words, and not what is searched itself
        Assertions.assertFalse(isExplicit("Slutzk.Kevus.2017.1080p", "Kevus"))
        Assertions.assertFalse(isExplicit("Evil.Angels.2017.1080p", "Kevus"))
        Assertions.assertFalse(isExplicit("Evil.Angel.2017.1080p", "Evil Angel 2017"))
    }

    @Test
    fun shouldKeepTheMovieXxxWhenSearchingForIt() {
        Assertions.assertFalse(TorrentRating.isExplicitContent(SearchHit("Test", name = "xXx.2002.1080p.BluRay.x264"), "xxx 2002"))
        Assertions.assertFalse(TorrentRating.isExplicitContent(SearchHit("Test", name = "XXX (2002) [1080p]"), "xXx"))
        Assertions.assertFalse(TorrentRating.isExplicitContent(SearchHit("Test", name = "xXx.State.of.the.Union.2005.720p"), "xxx state of the union"))
        Assertions.assertFalse(TorrentRating.isExplicitContent(SearchHit("Test", name = "[ETRG] xXx Return of Xpotuz Cage 2017"), "xxx return of xpotuz cage"))
    }

    @Test
    fun shouldFilterAdultReleasesWhenSearchingForTheMovieXxx() {
        // XXX as a tag after another title
        Assertions.assertTrue(TorrentRating.isExplicitContent(SearchHit("Test", name = "Some.Title.2002.XXX.1080p"), "xxx 2002"))
        // the search only contains xxx inside another word
        Assertions.assertTrue(TorrentRating.isExplicitContent(SearchHit("Test", name = "XXX.Some.Title"), "xxxl"))
        Assertions.assertTrue(TorrentRating.isExplicitContent(SearchHit("Test", name = "xXx Porn Parody"), "xxx"))
    }

    @Test
    fun shouldDetectAiUpscales() {
        Assertions.assertTrue(TorrentRating.isAiUpscale("Kiru Fu Hgamot 2004 4K.Ai.mkv", "Kiru Fu Hgamot 2004"))
        Assertions.assertTrue(TorrentRating.isAiUpscale("Movie.1995.2160p.AI.Upscaled.x265", "Movie"))
        Assertions.assertTrue(TorrentRating.isAiUpscale("Movie.1995.4K.Upscale.HEVC", "Movie"))
        Assertions.assertTrue(TorrentRating.isAiUpscale("Movie (1995) [AI] 4K", "Movie"))
        Assertions.assertFalse(TorrentRating.isAiUpscale("Kiru Fu Hgamot 2004 1080p BluRay x264", "Kiru Fu Hgamot 2004"))
        Assertions.assertFalse(TorrentRating.isAiUpscale("A.I.Artificial.Intelligence.2001.1080p.BluRay", "Artificial Intelligence"))
        Assertions.assertFalse(TorrentRating.isAiUpscale("Chain.2020.1080p.WEB", "Chain"))
        Assertions.assertFalse(TorrentRating.isAiUpscale("Ai.Weiwei.Never.Sorry.2012.1080p", "Ai Weiwei"))
        Assertions.assertFalse(TorrentRating.isAiUpscale("A.I.Artificial.Intelligence.4K.AI", "A.I. Artificial Intelligence"))
    }

    @Test
    fun shouldRateAiUpscalesBehindRealReleases() {
        var upscale = SearchHit("Test", name = "Kiru.Fu.Hgamot.2004.4K.Ai.mkv", seeder = 50, leecher = 1, sizeInMB = 14000.0)
        var release = SearchHit("Test", name = "Kiru.Fu.Hgamot.2004.1080p.BluRay.x264-GRP.mkv", seeder = 10, leecher = 1, sizeInMB = 2000.0)

        upscale = evaluateRating(upscale, "Kiru Fu Hgamot 2004")
        release = evaluateRating(release, "Kiru Fu Hgamot 2004")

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
        ).forEach { Assertions.assertTrue(TorrentRating.isFullDisc(it), it) }
        listOf(
            "Kiru.Fu.Hgamot.2004.1080p.BluRay.x264-GRP", "Kiru.Fu.Hgamot.2004.1080p.BluRay.REMUX.AVC.DTS-HD.MA.5.1-GRP",
            "Kiru.Fu.Hgamot.2004.Complete.Series.1080p.WEB", "Isola.2004.1080p.BluRay", "Kiru.Fu.Hgamot.BD25th.Anniversary.1080p",
            "Kiru.Fu.Hgamot.2004.1080p.BDRip", "Kiru.Fu.Hgamot.2004.DVDRip.XviD-GRP", "Kiru.Fu.Hgamot.2004.DVDScr", "Kiru.Fu.Hgamot.2004.DVD.REMUX",
            "Kiru.Fu.Hgamot.2004.Complete.DVDRip", "Kiru.Fu.Hgamot.DVD.1080p.x264", "Kiru.Fu.Hgamot.2004.DVD-Rip",
        ).forEach { Assertions.assertFalse(TorrentRating.isFullDisc(it), it) }
    }

    @Test
    fun shouldRateFullDiscsBehindReleases() {
        var disc = SearchHit("Test", name = "Kiru.Fu.Hgamot.2004.COMPLETE.BLURAY-GRP", seeder = 50, leecher = 1, sizeInMB = 45000.0)
        var release = SearchHit("Test", name = "Kiru.Fu.Hgamot.2004.1080p.BluRay.x264-GRP", seeder = 10, leecher = 1, sizeInMB = 9000.0)

        disc = evaluateRating(disc, "Kiru Fu Hgamot 2004")
        release = evaluateRating(release, "Kiru Fu Hgamot 2004")

        Assertions.assertTrue(disc.searchRating < release.searchRating)
        Assertions.assertTrue(disc.debugRating.contains("💿"))
        Assertions.assertFalse(release.debugRating.contains("💿"))
    }

    @Test
    fun shouldDropFilmedReleases() {
        listOf(
            "Movie.2025.CAM.x264", "Movie 2025 CAM", "Movie.2025.CAM", "Movie.2025.CAM-GRP",
            "Movie 2025 [CAM]", "Movie (2025) (CAM) 1080p", "Movie.2025.1080p.CAM-Rip", "Movie 2025 CAM Rip",
            "Movie.CAM.x264", "Movie 1080p CAM", "Movie.2025.HD-CAM.x264", "Movie.2025.HD.CAM-GRP",
            "Movie 2025 HD CAM", "Movie_2025_CAM_x264", "Movie.2025.CAMHD.x264", "Movie.2025.CAMV2.x264",
            "Movie.2025.HQ-CAM", "Movie.2025.NEWHDCAM.x264", "Movie.2025.HDCAMRip", "Movie.2025.TS.x264",
            "Movie 2025 TS x264", "Movie 2025 1080p TS", "Movie.2025.TS-GRP", "Movie.2025.1080p.TS",
            "Movie 2025 (TS)", "[TS] Movie 2025", "Movie.2025.HDTS", "Movie.2025.HD.TS-GRP",
            "Movie.2025.TS-Rip", "Movie.2025.HDTSRip", "Movie.2025.HQTS.x264", "Movie.2025.TELE-SYNC",
            "Movie.2025.TELECINE", "Movie.2025.TC.x264", "Movie 2025 TC 1080p", "Movie 2025 HDTC 1080p",
            "Movie.2025.HD-TC.x264", "Movie.2025.TCRip", "Movie.2025.PDVD", "Movie.2025.PreDVD",
            "Movie.2025.PreDVDRip", "Movie.2025.PRE-DVD", "Movie.2025.WORKPRINT", "Movie.2025.WP.x264",
            "Movie.2025.German.MD.TS.x264", "Movie.2025.HDCAM.ts",
        ).forEach { Assertions.assertFalse(TorrentRating.isValidTorrent(withName(it)), it) }
    }

    /** The [tags] behind the year or the resolution, in every way the releases separate them, at the end or not. */
    private fun namesWith(tags: List<String>): List<String> = tags.flatMap { tag ->
        listOf(tag, tag.lowercase(), tag.uppercase()).distinct().flatMap {
            listOf(
                "Movie.2025.$it.x264-GRP", "Movie 2025 $it x264", "Movie_2025_${it}_x264", "Movie-2025-$it-x264", "Movie 2025 $it",
                "Movie (2025) ($it) 1080p", "Movie (2025) [$it] [1080p]", "Movie.2025.$it-GRP", "Movie.2025.1080p.$it.AAC", "Movie 1080p $it AAC",
                "Movie.2025.German.$it.720p.x265", "www.site.org - Movie 2025 $it x264", "1917.2025.$it.x264", "Movie.2025.$it.mkv",
            )
        }
    }

    @Test
    fun shouldDropEveryFilmedTagWithEverySeparator() {
        val compounds = listOf("HD" to "CAM", "HQ" to "CAM", "HD" to "TS", "HQ" to "TS", "HD" to "TC", "CAM" to "Rip", "TS" to "Rip", "TC" to "Rip", "Tele" to "Sync", "Tele" to "Cine", "Pre" to "DVD")
            .flatMap { (first, second) -> listOf("", ".", " ", "-", "_").map { first + it + second } }
        val tags = listOf("CAM", "CAMHD", "CAMV2", "TS", "TSV2", "TSCAM", "TC", "WP", "WORKPRINT", "PDVD", "PDVDRip", "PreDVDRip", "HDCAMRip", "HDTSRip", "HDTSv2") + compounds

        // "hd.ts" at the end is a file extension
        assertThat(namesWith(tags).filterNot { it.endsWith(".ts") }.filterNot { TorrentRating.isFilmed(it) }).isEmpty()
    }

    @Test
    fun shouldTakeAShortTagWhichIsNotInTheSearchedTitleAsFilmed() {
        val names = listOf("CAM", "TS", "TC", "WP", "CAMV2").flatMap { tag ->
            listOf(
                "Movie $tag", "Movie.$tag", "Movie-$tag", "Movie_$tag", "Movie.$tag-GRP", "Movie $tag 2025", "Movie.$tag.2025.x264", "$tag Movie 2025",
                "Movie ${tag.lowercase()}", "Movie $tag German AAC", "www.site.org - Movie $tag",
            )
        }
        for (search in listOf("Movie", "Movie 2025", "movie")) assertThat(names.filterNot { TorrentRating.isFilmed(it, search) }).isEmpty()
        assertThat(TorrentRating.isValidTorrent(withName("Movie CAM"), "Movie")).isFalse()

        // the title has the word: only behind the year it is the tag
        for (word in listOf("Cam", "TS", "TC", "WP")) {
            for (search in listOf("The $word 2018", "the ${word.lowercase()}", "The: $word!")) {
                assertThat(TorrentRating.isFilmed("The $word 2018 1080p", search)).isFalse()
                assertThat(TorrentRating.isFilmed("The $word", search)).isFalse()
                assertThat(TorrentRating.isFilmed("The $word 2018 $word x264", search)).isTrue()
            }
            assertThat(TorrentRating.isFilmed("Show.S01E03.The $word 1080p", "Show S01")).isFalse()
        }
        // only a whole word of the search is the one of the title
        assertThat(TorrentRating.isFilmed("Camera CAM", "Camera")).isTrue()
        for (name in listOf("www.site.cam - Movie 2025 1080p", "[www.site.tc] Movie", "Movie VIDEO_TS", "Movie.ts", "Movie BluRay TC", "Camp Movie 1080p", "Movie 1080p WEB")) {
            assertThat(TorrentRating.isFilmed(name, "Movie")).describedAs(name).isFalse()
        }
    }

    @Test
    fun shouldTakeAShortEarlyTagWhichIsNotInTheSearchedTitleAsEarly() {
        for (tag in listOf("SCR", "SCREENER", "R5", "PPVRip", "PPV-Rip", "HC", "LiNE", "LD", "MD", "AC3MD", "AC3.LD")) {
            val names = listOf("Movie $tag", "Movie.$tag.x264", "Movie-$tag", "Movie_$tag", "Movie $tag 2025", "Movie ${tag.lowercase()} German", "www.site.org - Movie $tag")
            assertThat(names.filterNot { TorrentRating.isEarlyRelease(it, "Movie 2025") }).isEmpty()
        }
        for (word in listOf("Screener", "Line", "MD", "R5", "HC")) {
            assertThat(TorrentRating.isEarlyRelease("The $word 2018 1080p", "The $word 2018")).isFalse()
            assertThat(TorrentRating.isEarlyRelease("The $word", "the ${word.lowercase()}")).isFalse()
            assertThat(TorrentRating.isEarlyRelease("The $word 2018 DVDSCR", "The $word")).isTrue()
            assertThat(TorrentRating.isEarlyRelease("The $word 2018 $word x264", "The $word")).isTrue()
            assertThat(TorrentRating.isEarlyRelease("Show S01E03 The $word 1080p", "Show S01")).isFalse()
        }
        assertThat(evaluateRating(SearchHit("Test", name = "Movie LiNE", seeder = 5, sizeInMB = 900.0), "Movie").debugRating).contains("📼")
        assertThat(evaluateRating(SearchHit("Test", name = "The Line", seeder = 5, sizeInMB = 900.0), "The Line").debugRating).doesNotContain("📼")
    }

    @Test
    fun shouldKeepAMovieWhoseTitleIsALongTag() {
        for (title in listOf("Workprint", "Telecine", "Telesync", "Tele Sync", "HDCAM", "PreDVD", "HD TS")) {
            assertThat(TorrentRating.isFilmed("$title 2018 1080p WEB", "$title 2018")).describedAs(title).isFalse()
            assertThat(TorrentRating.isFilmed("$title 2018 HDCAM", title)).describedAs(title).isTrue()
            assertThat(TorrentRating.isFilmed("Movie $title", "Movie")).describedAs(title).isTrue()
        }
        assertThat(TorrentRating.isFilmed("The Cam x264", "The Cam")).isFalse()
        assertThat(TorrentRating.isFilmed("www.site.org Movie.CAM.x264", "Movie")).isTrue()
    }

    @Test
    fun shouldRateDownEveryEarlyReleaseTagWithEverySeparator() {
        val tags = listOf(
            "SCR", "SCREENER", "DVDSCR", "DVD-SCR", "DVD.SCREENER", "DVDSCREENER", "BDSCR", "BRSCR", "WEBSCR", "WEB-SCREENER", "HDSCR", "R5", "PPVRip", "PPV-Rip", "HC",
            "LiNE", "LD", "MD", "AC3LD", "AC3MD", "AC3.MD",
        )

        assertThat(namesWith(tags).filterNot { TorrentRating.isEarlyRelease(it) }).isEmpty()
        // they are kept
        assertThat(namesWith(tags).filter { TorrentRating.isFilmed(it) }).isEmpty()
    }

    @Test
    fun shouldTakeRegularReleasesAsNeitherFilmedNorEarly() {
        val sources = listOf(
            "BluRay", "Blu-ray", "BDRip", "BRRip", "BDRemux", "REMUX", "WEB", "WEB-DL", "WEBDL", "WEBRip", "WEB-Rip", "HDRip", "HDTV", "HDTVRip", "DVDRip", "DVD-Rip", "DVD9",
            "BluRay.TC", "WEB-DL.DTS-HD.MA.5.1", "BluRay.DTS", "BluRay.DTS-HD", "UHD.BluRay.TrueHD.Atmos", "AMZN.WEB-DL.DDP5.1", "PROPER.REPACK.WEB", "German.DL.BluRay", "PPV.WEB",
        )
        val titles = listOf("The Cam", "Cam", "TS", "The TC", "The Line", "Screener", "Camera", "Online", "Tcam", "Artscam")
        val names = namesWith(sources) + titles.flatMap { listOf("$it 2020 1080p WEB x264", "[Grp] $it (2020) 1080p BluRay", "${it.replace(' ', '.')}.2020.1080p.BluRay.x264-GRP") }

        assertThat(names.filter { TorrentRating.isFilmed(it) }).isEmpty()
        assertThat(names.filter { TorrentRating.isEarlyRelease(it) }).isEmpty()
    }

    @Test
    fun shouldNotTakeTheTitlesOfEpisodesAsTags() {
        // not "TS", which is taken as the tag between dots wherever it is
        val names = listOf("Cam", "TC", "WP", "Line", "MD", "HC", "R5", "Screener").flatMap {
            listOf("Show.2019.S01E03.The.$it.1080p.WEB", "Show 2019 S01 E03 The $it 1080p", "Show.2019.1080p.S02.$it.WEB")
        }

        assertThat(names.filter { TorrentRating.isFilmed(it) || TorrentRating.isEarlyRelease(it) }).isEmpty()
        // but the tags which are no word of a title
        assertThat(TorrentRating.isFilmed("Show.2019.S01E03.HDCAM.x264")).isTrue()
    }

    @Test
    fun shouldKeepReleasesWhichOnlyLookFilmed() {
        listOf(
            "Cam.2018.1080p.WEB", "[Grp] Cam 2018 1080p WEB", "www.site.org - Cam 2018 1080p", "Camp.Kevus.2020.1080p",
            "HD.Camp.2020.1080p.WEB", "Movie.2020.1080p.BluRay.DTS-HD TSG", "Movie.2020.DTS-HDTSG", "Movie.2020.1080i.HDTV.ts",
            "Movie.2020.1080i.HDTV.TS", "Movie.2020.HD.ts", "Movie.2020.1080pDVDRip.x264", "Movie.2020.1080p.BluRay.TC.x264",
            "Movie 2004 VIDEO_TS", "Show.2019.S01E03.The.Cam.1080p.WEB", "Movie.2025.DVDSCR.x264",
        ).forEach { Assertions.assertTrue(TorrentRating.isValidTorrent(withName(it)), it) }
    }

    @Test
    fun shouldDetectEarlyReleases() {
        listOf(
            "Movie.2025.DVDSCR.x264", "Movie.DVDScr", "Movie.2025.SCREENER", "Movie.2025.WEBSCREENER",
            "Movie.2025.WEB-SCR", "Movie.2025.SCR.x264", "Movie.2025.BDSCR", "Movie.2025.R5.x264",
            "Movie.2025.PPVRip", "Movie.2025.HC.HDRip", "Movie.2025.LiNE.DUBBED.1080p.WEB", "Movie.2025.German.AC3MD.1080p.WEB",
            "Movie.2025.German.LD.1080p.WEB",
        ).forEach { Assertions.assertTrue(TorrentRating.isEarlyRelease(it), it) }
        listOf(
            "The.Line.2020.1080p.WEB", "The Screener 2020 1080p", "MD.2020.1080p.WEB", "Movie.2020.1080p.BluRay.x264",
            "Show.2019.S01E03.The.Line.1080p.WEB", "Movie.2020.Online.1080p",
        ).forEach { Assertions.assertFalse(TorrentRating.isEarlyRelease(it), it) }
    }

    @Test
    fun shouldRateScreenersBehindReleases() {
        val screener = evaluateRating(
            SearchHit("Test", name = "Kiru.Fu.Hgamot.2004.1080p.DVDSCR.x264-GRP", seeder = 50, leecher = 1, sizeInMB = 9000.0), "Kiru Fu Hgamot 2004"
        )
        val release = evaluateRating(
            SearchHit("Test", name = "Kiru.Fu.Hgamot.2004.1080p.BluRay.x264-GRP", seeder = 10, leecher = 1, sizeInMB = 2000.0), "Kiru Fu Hgamot 2004"
        )

        Assertions.assertTrue(screener.searchRating < release.searchRating)
        Assertions.assertTrue(screener.debugRating.contains("📼"))
        Assertions.assertFalse(release.debugRating.contains("📼"))
    }

    @Test
    fun shouldKeepGoodTorrentsContainingBadQualityLetters() {
        Assertions.assertTrue(TorrentRating.isValidTorrent(withName("Movie.2020.1080p.BluRay.x264")))
        Assertions.assertTrue(TorrentRating.isValidTorrent(withName("Sika.2020.1080p.WEB")))
        Assertions.assertTrue(TorrentRating.isValidTorrent(withName("Cuvi.2019.1080p.WEB")))
    }

    @Test
    fun shouldValidateTorrents() {
        val validTorrent = SearchHit("Test", name = "Movie.2020.1080p.BluRay", sizeInMB = 1000.0, magnetUri = "magnet:?xt=urn:btih:abc")
        Assertions.assertTrue(TorrentRating.isValidTorrent(validTorrent))
        Assertions.assertFalse(TorrentRating.isValidTorrent(validTorrent.copy(sizeInMB = 0.0)))
        Assertions.assertFalse(TorrentRating.isValidTorrent(validTorrent.copy(magnetUri = " ")))
        Assertions.assertFalse(TorrentRating.isValidTorrent(validTorrent.copy(name = "Movie.2020.HDCAM")))
        // explicit content is filtered with the search name by the TorrentSearchEngineService
        Assertions.assertTrue(TorrentRating.isValidTorrent(validTorrent.copy(name = "xXx.2002.1080p.BluRay")))
    }

    @Test
    fun shouldBuildMagnetUriFromHash() {
        Assertions.assertEquals(
            "magnet:?xt=urn:btih:abc&dn=My+Movie+%281999%29&tr=http://tracker.opentrackr.org:1337/announce",
            ReleaseNames.buildMagnetUriFromHash("abc", "My Movie (1999)")
        )
    }

    @Test
    fun shouldDetermineTypeOfMediaFromFiles() {
        Assertions.assertEquals(TorrentType.TRANSFER, ReleaseNames.determineTypeOfMedia(emptyList<TorrentFile>()))
        Assertions.assertEquals(
            TorrentType.SERIES_SHOWS,
            ReleaseNames.determineTypeOfMedia(listOf(TorrentFile(name = "Show.S01E01.mkv"), TorrentFile(name = "Show.S01E02.mkv"), TorrentFile(name = "info.nfo")))
        )
        Assertions.assertEquals(
            TorrentType.MOVIES,
            ReleaseNames.determineTypeOfMedia(listOf(TorrentFile(name = "Movie.2020.1080p.mkv"), TorrentFile(name = "sample.txt")))
        )
        Assertions.assertEquals(
            TorrentType.TRANSFER,
            ReleaseNames.determineTypeOfMedia(listOf(TorrentFile(name = "Book.pdf"), TorrentFile(name = "Cover.jpg")))
        )
    }

    @Test
    fun shouldDetermineTypeOfMediaFromFileName() {
        Assertions.assertEquals(TorrentType.MOVIES, ReleaseNames.determineTypeOfMedia("Movie.2020.1080p.mkv"))
        Assertions.assertEquals(TorrentType.MOVIES, ReleaseNames.determineTypeOfMedia("movie 2020 1080p mp4"))
        Assertions.assertEquals(TorrentType.MOVIES, ReleaseNames.determineTypeOfMedia("Movie.2020.TS"))
        Assertions.assertEquals(TorrentType.SERIES_SHOWS, ReleaseNames.determineTypeOfMedia("Show.S01E01.720p.MKV"))
        Assertions.assertEquals(TorrentType.SERIES_SHOWS, ReleaseNames.determineTypeOfMedia("Show Season 1 Episode 1.avi"))
        Assertions.assertEquals(TorrentType.TRANSFER, ReleaseNames.determineTypeOfMedia("Book.pdf"))
    }

    @Test
    fun shouldNotDetermineNamesEndingLikeAnExtensionAsMedia() {
        Assertions.assertEquals(TorrentType.TRANSFER, ReleaseNames.determineTypeOfMedia("Cuvi"))
        Assertions.assertEquals(TorrentType.TRANSFER, ReleaseNames.determineTypeOfMedia("Lofupa Tekod Shorts"))
        Assertions.assertEquals(TorrentType.TRANSFER, ReleaseNames.determineTypeOfMedia("Remov"))
        Assertions.assertEquals(TorrentType.TRANSFER, ReleaseNames.determineTypeOfMedia("Notes.txt"))
    }

    @Test
    fun shouldPercentEncodeHashBytesWithoutPlusForSpace() {
        val bytes = byteArrayOf(0x41, 0x20, 0x00, 0xff.toByte(), 0x7e, 0x2b, 0x2d, 0x30)

        Assertions.assertEquals("A%20%00%FF~%2B-0", Formatting.urlEncode(bytes))
        Assertions.assertEquals("", Formatting.urlEncode(ByteArray(0)))
    }

    @Test
    fun shouldReadTheYearsOfTheTitlePartOfAReleaseName() {
        assertThat(TorrentRating.releaseYears("Dobi.x.Dobi.2011.S01.1080p.WEB")).containsExactly(2011)
        assertThat(TorrentRating.releaseYears("Dobi x Dobi (1999) S01-S03")).containsExactly(1999)
        assertThat(TorrentRating.releaseYears("Dobi.1999-2001.Complete")).containsExactly(1999, 2001)
        // the year behind the season is the one of the season, not of the show
        assertThat(TorrentRating.releaseYears("Dobi.S05.2019.1080p")).isEmpty()
        assertThat(TorrentRating.releaseYears("Dobi.Season.2.2019")).isEmpty()
        // resolutions, bitrates and years which are none
        assertThat(TorrentRating.releaseYears("Dobi.1920x1080.2000kbps.h264")).isEmpty()
        assertThat(TorrentRating.releaseYears("Dobi.2160p.x265")).isEmpty()
        assertThat(TorrentRating.releaseYears("Dobi 2999")).isEmpty()
        // a movie with a year in its title
        assertThat(TorrentRating.releaseYears("Nuk.2012.2009.1080p")).containsExactly(2012, 2009)
    }

    @Test
    fun shouldMatchTheYearOfTheSelectedTitle() {
        assertThat(TorrentRating.yearMatchOf("Dobi.2011.S01", 2011)).isEqualTo(TorrentRating.YearMatch.MATCH)
        // the databases and the releases differ by a year
        assertThat(TorrentRating.yearMatchOf("Dobi.2010.1080p", 2011)).isEqualTo(TorrentRating.YearMatch.MATCH)
        assertThat(TorrentRating.yearMatchOf("Dobi.1999.S01", 2011)).isEqualTo(TorrentRating.YearMatch.MISMATCH)
        assertThat(TorrentRating.yearMatchOf("Dobi.S01.1080p", 2011)).isEqualTo(TorrentRating.YearMatch.UNKNOWN)
        assertThat(TorrentRating.yearMatchOf("Dobi.1999.S01", null)).isEqualTo(TorrentRating.YearMatch.UNKNOWN)
        assertThat(TorrentRating.yearMatchOf("Nuk.2012.2009.1080p", 2009)).isEqualTo(TorrentRating.YearMatch.MATCH)
    }

    private fun release(name: String) = SearchHit("Test", name = name, seeder = 10, leecher = 2, sizeInMB = 2000.0)

    @Test
    fun shouldRateTheReleaseOfTheSelectedYearAboveAnotherOneOfTheSameTitle() {
        val (newer, older, noYear) = listOf(
            release("Dobi.x.Dobi.2011.S01.1080p.WEB.x264"),
            release("Dobi.x.Dobi.1999.S01.1080p.WEB.x264"),
            release("Dobi.x.Dobi.S01.1080p.WEB.x264"),
        ).map { evaluateRating(it, "Dobi x Dobi S01", mediaYear = 2011) }

        assertThat(newer.searchRating).isGreaterThan(noYear.searchRating)
        assertThat(noYear.searchRating).isGreaterThan(older.searchRating)
        assertThat(older.debugRating).contains("📅❌")
        assertThat(newer.debugRating).doesNotContain("📅❌")
    }

    @Test
    fun shouldRateAsBeforeWithoutTheYearOfTheTitle() {
        var newer = release("Dobi.x.Dobi.2011.S01.1080p.WEB.x264")
        var older = release("Dobi.x.Dobi.1999.S01.1080p.WEB.x264")

        newer = evaluateRating(newer, "Dobi x Dobi S01")
        older = evaluateRating(older, "Dobi x Dobi S01")

        assertThat(newer.searchRating).isEqualTo(older.searchRating)
        assertThat(older.debugRating).doesNotContain("📅❌")
    }

    @Test
    fun shouldRateTheSameWithDoubleSpacesInTheSearch() {
        fun rating(search: String) = TorrentRating.evaluateRating(
            SearchHit("E", name = "Opave.2010.1080p.BluRay.x264-GRP", sizeInMB = 4000.0, seeder = 10, leecher = 1), search
        ).searchRating

        assertThat(rating("Opave  Xyzzy")).isEqualTo(rating("Opave Xyzzy"))
    }

}
