package boat.web.admin

import boat.web.admin.AdminController.Companion.cacheStatistics
import boat.web.admin.AdminController.Companion.caches
import boat.web.admin.AdminController.Companion.searchCache
import boat.web.admin.AdminController.Companion.searchEngineTimes
import boat.web.admin.AdminController.Companion.userStatistics
import boat.web.html.html
import boat.media.MediaCache

import boat.library.CloudFileService
import boat.releases.TorrentType
import boat.media.MediaItem
import boat.media.MediaProxyService
import boat.media.MediaType
import boat.security.User
import boat.security.UserRepository
import boat.security.CachedAuthenticationProvider
import boat.rename.DuplicateCleanupService
import boat.rename.DuplicateCleaner
import boat.rename.RenameRunService
import boat.search.TorrentSearchEngineService
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.slot
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.crypto.password.PasswordEncoder
import boat.rename.ContentRenamer

import boat.core.BoatSettings
import boat.library.LibraryIndex

internal class AdminControllerTest {

    private val userRepository: UserRepository = mockk(relaxed = true)
    private val passwordEncoder: PasswordEncoder = mockk()
    private val provider: CachedAuthenticationProvider = mockk(relaxed = true)
    private val mediaProxyService: MediaProxyService = mockk()
    private val cloudFileService: CloudFileService = mockk<CloudFileService>()
    private val libraryIndex: LibraryIndex = spyk(LibraryIndex(cloudFileService, BoatSettings { null }))
    private val torrentSearchEngineService: TorrentSearchEngineService = mockk { every { responseTimes } returns null }
    private val contentRenamer: ContentRenamer = mockk()
    private val duplicateCleanup: DuplicateCleanupService = mockk(relaxed = true) {
        every { state } returns DuplicateCleanupService.State.Idle
    }
    private val renameRun: RenameRunService = mockk(relaxed = true) {
        every { state } returns RenameRunService.State.Idle
    }
    private val queueService: boat.queue.QueueService = mockk(relaxed = true)
    private var libraryRoot: String? = "remote:Library"
    private val settings = BoatSettings { key -> libraryRoot.takeIf { key == BoatSettings.RCLONE_DIR } }
    private val controller = AdminController(userRepository, passwordEncoder, provider, mediaProxyService, libraryIndex, torrentSearchEngineService)
    private val fileBrowser = FileBrowserController(cloudFileService, libraryIndex, contentRenamer, settings)
    private val libraryCleanup = LibraryCleanupController(cloudFileService, libraryIndex, mediaProxyService, queueService, settings)
    private val duplicateController = DuplicateController(cloudFileService, libraryIndex, duplicateCleanup, settings)
    private val renameRunController = RenameRunController(libraryIndex, renameRun, settings)

    init {
        every { mediaProxyService.cacheStatistics() } returns MediaCache.Statistics(0, 100, 0, 0, null)
        every { passwordEncoder.encode(any()) } answers { "{bcrypt}hash-of-" + firstArg<String>() }
    }

    private fun location(response: org.springframework.http.ResponseEntity<Void>): String {
        assertThat(response.statusCode).isEqualTo(HttpStatus.SEE_OTHER)
        return response.headers.getFirst(HttpHeaders.LOCATION)!!
    }

    @Test
    fun shouldListTheCachesWithTheirTtl() {
        assertThat(html { caches() }).contains("torrents at the hosters: 10.0 s", "free space: 10 min 00 s")
        assertThat(controller.admin(null)).contains("<h3>Caches</h3>", "logins: 10 min 00 s")
    }

    @Test
    fun shouldBeLaidOutLikeTheOtherPages() {
        assertThat(controller.admin("Added user dobi")).contains(
            "<a href=\"./progress\">Progress</a>", "<a href=\"./admin\" aria-current=\"page\">Admin</a>",
            "<div class=\"banner\" role=\"status\">Added user dobi</div>",
        ).doesNotContain("Back to progress")
    }

    @Test
    fun shouldShowTheResponseTimesOfTheSearchEngines() {
        assertThat(html { searchEngineTimes(null) }).contains("not measured yet")

        val times = TorrentSearchEngineService.ResponseTimes(
            java.time.Instant.parse("2026-01-02T03:04:00Z"), listOf(TorrentSearchEngineService.ResponseTime("Knaben", 870))
        )

        assertThat(html { searchEngineTimes(times) }).contains("2026-01-02 03:04 UTC", "Knaben: 870 ms")
    }

    @Test
    fun shouldAddAUserWithAnEncodedPasswordAndTheUserRole() {
        every { userRepository.findByUsername("anna") } returns null
        val saved = slot<User>()
        every { userRepository.save(capture(saved)) } answers { firstArg() }

        val response = controller.addUser(" anna ", "longenough")

        assertThat(saved.captured.username).isEqualTo("anna")
        assertThat(saved.captured.password).isEqualTo("{bcrypt}hash-of-longenough")
        assertThat(saved.captured.roles).containsExactly("USER")
        assertThat(location(response)).startsWith("../admin?message=added+user")
    }

    @Test
    fun shouldNotAddAnExistingUser() {
        every { userRepository.findByUsername("anna") } returns User(username = "anna", password = "x")

        val response = controller.addUser("anna", "longenough")

        assertThat(location(response)).contains("already+exists")
        verify(exactly = 0) { userRepository.save(any()) }
    }

    @Test
    fun shouldRejectUsernamesWhichBreakTheHtpasswdFileAndShortPasswords() {
        assertThat(location(controller.addUser("a:b", "longenough"))).contains("invalid+username")
        assertThat(location(controller.addUser("", "longenough"))).contains("invalid+username")
        assertThat(location(controller.addUser("anna", "short"))).contains("at+least")

        verify(exactly = 0) { userRepository.save(any()) }
    }

    @Test
    fun shouldResetThePasswordAndForgetTheCachedLogins() {
        every { userRepository.findByUsername("anna") } returns User(username = "anna", password = "old")
        val saved = slot<User>()
        every { userRepository.save(capture(saved)) } answers { firstArg() }

        val response = controller.resetPassword("anna", "newpassword")

        assertThat(saved.captured.password).isEqualTo("{bcrypt}hash-of-newpassword")
        assertThat(location(response)).contains("reset+the+password")
        verify { provider.clearAuthenticationCache() }
    }

    @Test
    fun shouldNotResetThePasswordOfAnUnknownUser() {
        every { userRepository.findByUsername("nobody") } returns null

        assertThat(location(controller.resetPassword("nobody", "newpassword"))).contains("not+found")
        verify(exactly = 0) { userRepository.save(any()) }
    }

    private fun auth(name: String) = UsernamePasswordAuthenticationToken(name, "p", listOf(SimpleGrantedAuthority("ROLE_ADMIN")))

    @Test
    fun shouldDeleteAUserAndForgetTheCachedLogins() {
        val anna = User(username = "anna", password = "x")
        every { userRepository.findByUsername("anna") } returns anna

        val response = controller.deleteUser("anna", auth("root"))

        assertThat(location(response)).contains("deleted+user")
        verify { userRepository.delete(anna) }
        verify { provider.clearAuthenticationCache() }
    }

    @Test
    fun shouldNotLetAnAdminDeleteThemselves() {
        assertThat(location(controller.deleteUser("root", auth("root")))).contains("delete+yourself")
        verify(exactly = 0) { userRepository.delete(any()) }
    }

    @Test
    fun shouldNotDeleteTheLastAdmin() {
        val admin = User(username = "boss", password = "x", roles = listOf("USER", "ADMIN"))
        every { userRepository.findByUsername("boss") } returns admin
        every { userRepository.findAll() } returns listOf(admin, User(username = "anna", password = "x"))

        assertThat(location(controller.deleteUser("boss", auth("root")))).contains("last+admin")
        verify(exactly = 0) { userRepository.delete(any()) }
    }

    @Test
    fun shouldDeleteAnAdminIfThereIsAnother() {
        val admin = User(username = "boss", password = "x", roles = listOf("ADMIN"))
        every { userRepository.findByUsername("boss") } returns admin
        every { userRepository.findAll() } returns listOf(admin, User(username = "root", password = "x", roles = listOf("ADMIN")))

        assertThat(location(controller.deleteUser("boss", auth("root")))).contains("deleted+user")
        verify { userRepository.delete(admin) }
    }

    @Test
    fun shouldNotDeleteAnUnknownUser() {
        every { userRepository.findByUsername("nobody") } returns null

        assertThat(location(controller.deleteUser("nobody", auth("root")))).contains("not+found")
    }

    @Test
    fun shouldClearTheMediaCache() {
        every { mediaProxyService.clearCache() } returns 3

        assertThat(location(controller.clearMediaCache())).contains("removed+3+entries")
    }

    @Test
    fun shouldEscapeUsernamesOnThePage() {
        every { userRepository.findAll() } returns listOf(User(username = "<b>x</b>", password = "p"))

        val html = controller.admin(null)

        assertThat(html).contains("&lt;b&gt;x&lt;/b&gt;").doesNotContain("<b>x</b>")
    }

    @Test
    fun shouldShowTheLastLoginOfTheUsers() {
        every { userRepository.findAll() } returns listOf(
            User(username = "anna", password = "p", lastLogin = java.time.Instant.parse("2026-01-02T03:04:05Z")),
            User(username = "bob", password = "p"),
        )

        val html = controller.admin(null)

        assertThat(html).contains("last login: 2026-01-02 03:04 UTC", "last login: unknown")
    }

    @Test
    fun shouldShowTheMediaCacheStatistics() {
        every { userRepository.findAll() } returns emptyList()
        every { mediaProxyService.cacheStatistics() } returns
            MediaCache.Statistics(5, 100, 2, 17, java.time.Instant.parse("2026-01-02T03:04:05Z").toEpochMilli())

        val html = controller.admin(null)

        assertThat(html).contains("entries: 5 of 100 (2 expired)", "media items: 17", "oldest entry: 2026-01-02 03:04 UTC")
        assertThat(html).contains("<h3>Search cache</h3>not built yet since the start")
    }

    @Test
    fun shouldShowAnEmptyMediaCache() {
        assertThat(html { cacheStatistics(MediaCache.Statistics(0, 100, 0, 0, null)) })
            .contains("entries: 0 of 100", "oldest entry: none")
    }

    @Test
    fun shouldShowHowLongTheSearchCacheTookToBuild() {
        val now = java.time.Instant.parse("2026-02-01T12:00:00Z")
        val last = LibraryIndex.Refresh(java.time.Instant.parse("2026-02-01T06:02:15Z"), java.time.Duration.ofSeconds(135), 56)

        assertThat(html { searchCache(last, null, now) })
            .contains("last build: 2026-02-01 06:02 UTC, took 2 min 15 s for 56 folders (2.4 s per folder)")
            .doesNotContain("building since")
        assertThat(html { searchCache(null, java.time.Instant.parse("2026-02-01T11:58:00Z"), now) })
            .contains("not built yet since the start", "building since 2026-02-01 11:58 UTC (2 min 00 s)")
    }

    @Test
    fun shouldWriteDurationsReadably() {
        assertThat(AdminPages.durationText(java.time.Duration.ofMillis(850))).isEqualTo("850 ms")
        assertThat(AdminPages.durationText(java.time.Duration.ofMillis(12_340))).isEqualTo("12.3 s")
        assertThat(AdminPages.durationText(java.time.Duration.ofSeconds(245))).isEqualTo("4 min 05 s")
        assertThat(AdminPages.durationText(java.time.Duration.ofMinutes(62))).isEqualTo("1 h 02 min")
    }

    @Test
    fun shouldCountTheUsersByRoleAndLastLogin() {
        val now = java.time.Instant.parse("2026-02-01T12:00:00Z")
        val users = listOf(
            User(username = "a", password = "p", roles = listOf("USER", "ADMIN"), lastLogin = now.minusSeconds(3600)),
            User(username = "b", password = "p", lastLogin = now.minusSeconds(3 * 24 * 3600)),
            User(username = "c", password = "p", lastLogin = now.minusSeconds(20 * 24 * 3600)),
            User(username = "d", password = "p", lastLogin = now.minusSeconds(90 * 24 * 3600)),
            User(username = "e", password = "p"),
        )

        val html = html { userStatistics(users, now) }

        assertThat(html).contains("admins: 1", "within 24 hours: 1, 7 days: 2, 30 days: 3", "no login known: 1")
    }

    @Test
    fun shouldRecognizeAdmins() {
        fun auth(role: String) = UsernamePasswordAuthenticationToken("u", "p", listOf(SimpleGrantedAuthority(role)))

        assertThat(AdminController.isAdmin(auth("ROLE_ADMIN"))).isTrue
        assertThat(AdminController.isAdmin(auth("ROLE_USER"))).isFalse
        assertThat(AdminController.isAdmin(null)).isFalse
    }

    @Test
    fun shouldListTheFoldersAndFilesOfTheLibrary() {
        every { cloudFileService.listDirectory("remote:Library/Movies/A") } returns listOf(
            CloudFileService.RemoteEntry("Some Folder", true, -1, "2026-01-02T03:04:05Z"),
            CloudFileService.RemoteEntry("Some Movie (2001).mkv", false, 2048, "2026-01-02T03:04:05Z"),
        )

        val html = fileBrowser.files("/Movies/A/", null)

        assertThat(html).contains(
            "<a href=\"./files?path=Movies\">Movies</a> / <b>A</b>",
            "<a href=\"./files?path=Movies%2FA%2FSome+Folder\">Some Folder/</a>",
            "Some Movie (2001).mkv",
            "<input type=\"hidden\" name=\"path\" value=\"Movies/A/Some Movie (2001).mkv\">",
            "onsubmit=\"${AdminPages.CONFIRM_DELETE_FILE_SCRIPT}\"",
            "2026-01-02 03:04",
        )
    }

    @Test
    fun shouldEscapeFileNamesInTheBrowser() {
        every { cloudFileService.listDirectory("remote:Library") } returns listOf(CloudFileService.RemoteEntry("<b>\"x\".mkv", false, 1, null))

        assertThat(fileBrowser.files(null, null)).contains("&lt;b&gt;&quot;x&quot;.mkv").doesNotContain("<b>\"x\"")
    }

    @Test
    fun shouldNotLeaveTheLibrary() {
        assertThat(fileBrowser.files("Movies/../..", null)).contains("invalid path")
        assertThat(location(fileBrowser.deleteFile("../secret", null))).contains("message=invalid+path")
        verify(exactly = 0) { cloudFileService.listDirectory(any()) }
        verify(exactly = 0) { cloudFileService.deleteFile(any()) }
    }

    @Test
    fun shouldTellIfTheLibraryIsNotSet() {
        libraryRoot = null

        assertThat(fileBrowser.files("Movies", null)).contains("RCLONEDIR is not set")
        assertThat(location(fileBrowser.deleteFile("Movies/A/a.mkv", null))).contains("RCLONEDIR")
    }

    @Test
    fun shouldTellIfAFolderCantBeListed() {
        every { cloudFileService.listDirectory(any()) } returns null

        assertThat(fileBrowser.files("Movies", null)).contains("can't be listed")
    }

    @Test
    fun shouldDeleteAFileAndForgetTheCachedListingOfItsLetterFolder() {
        every { cloudFileService.deleteFile("remote:Library/Movies/A/Some Movie/a.mkv") } returns null

        val response = fileBrowser.deleteFile("Movies/A/Some Movie/a.mkv", auth("root"))

        assertThat(location(response)).isEqualTo("./files?path=Movies%2FA%2FSome+Movie&message=deleted+%5BMovies%2FA%2FSome+Movie%2Fa.mkv%5D")
        verify { libraryIndex.forget("remote:Library/Movies/A/") }
    }

    @Test
    fun shouldForgetTheListingUnderTheKeyTheListingsAreCachedWith() {
        // a root of only the remote: the listings are keyed "remote:/Movies/A/" (LibraryIndex.letterFolder)
        libraryRoot = "remote:"
        every { cloudFileService.deleteFile("remote:Movies/A/Some Movie/a.mkv") } returns null

        fileBrowser.deleteFile("Movies/A/Some Movie/a.mkv", auth("root"))

        verify { libraryIndex.forget(LibraryIndex.letterFolder("remote:", "Movies", "A")) }
        verify { libraryIndex.forget("remote:/Movies/A/") }
    }

    @Test
    fun shouldTellWhyAFileCouldNotBeDeleted() {
        every { cloudFileService.deleteFile(any()) } returns "is a directory"

        assertThat(location(fileBrowser.deleteFile("Movies/A", auth("root")))).contains("could+not+delete", "is+a+directory")
        verify(exactly = 0) { libraryIndex.forget(any()) }
    }

    private fun givenFileInLetterFolder() {
        every { cloudFileService.listDirectory("remote:Library/Movies/A") } returns listOf(
            CloudFileService.RemoteEntry("a.mkv", false, 1, null),
        )
    }

    @Test
    fun shouldOfferToRenameAFileToTheSuggestedName() {
        givenFileInLetterFolder()
        every { contentRenamer.suggestRename("Movies/A/a.mkv", listOf("a.mkv")) } returns ContentRenamer.RenameSuggestion(
            "Movies/S/Some \"Title\" (2001) {tmdb-1}.mkv", MediaItem("Some \"Title\"", year = 2001, type = MediaType.Movie, id = "{tmdb-1}"), isUnsure = true
        )

        val html = fileBrowser.reidentify("Movies/A/a.mkv")

        assertThat(html).contains(
            "https://www.themoviedb.org/movie/1",
            "unsure, the title differs",
            "action=\"./renameFile\"",
            "name=\"target\" value=\"Movies/S/Some &quot;Title&quot; (2001) {tmdb-1}.mkv\"",
        )
        verify(exactly = 0) { cloudFileService.moveFile(any(), any()) }
    }

    @Test
    fun shouldOfferNoRenameWithoutASuggestionOrForTheSameName() {
        givenFileInLetterFolder()
        every { contentRenamer.suggestRename(any(), any()) } returns ContentRenamer.RenameSuggestion(null, problem = "nothing found for [a]")
        assertThat(fileBrowser.reidentify("Movies/A/a.mkv")).contains("nothing found for [a]").doesNotContain("renameFile")

        every { contentRenamer.suggestRename(any(), any()) } returns ContentRenamer.RenameSuggestion("Movies/A/a.mkv")
        assertThat(fileBrowser.reidentify("Movies/A/a.mkv")).contains("already has the suggested name").doesNotContain("renameFile")

        assertThat(fileBrowser.reidentify("Movies/A/gone.mkv")).contains("the file doesn't exist")
        assertThat(fileBrowser.reidentify("../a.mkv")).contains("invalid path")
    }

    @Test
    fun shouldRenameAFileAndForgetTheCachedListings() {
        every { cloudFileService.exists("remote:Library/Movies/S/b.mkv") } returns false
        every { cloudFileService.moveFile("remote:Library/Movies/A/a.mkv", "remote:Library/Movies/S/b.mkv") } returns null

        val response = fileBrowser.renameFile("Movies/A/a.mkv", "Movies/S/b.mkv", auth("root"))

        assertThat(location(response)).startsWith("./files?path=Movies%2FS&message=renamed")
        verify { libraryIndex.forget("remote:Library/Movies/A/") }
        verify { libraryIndex.forget("remote:Library/Movies/S/") }
    }

    @Test
    fun shouldNeverOverwriteOnRename() {
        every { cloudFileService.exists(any()) } returns true
        assertThat(location(fileBrowser.renameFile("Movies/A/a.mkv", "Movies/A/b.mkv", null))).contains("already+exists")

        every { cloudFileService.exists(any()) } returns null
        assertThat(location(fileBrowser.renameFile("Movies/A/a.mkv", "Movies/A/b.mkv", null))).contains("can%27t+check")

        assertThat(location(fileBrowser.renameFile("Movies/A/a.mkv", "../b.mkv", null))).contains("invalid+path")
        verify(exactly = 0) { cloudFileService.moveFile(any(), any()) }
    }

    @Test
    fun shouldBuildTheRemotePathsOfTheLibrary() {
        assertThat(AdminPages.remotePath("remote:Library", "")).isEqualTo("remote:Library")
        assertThat(AdminPages.remotePath("remote:Library", "Movies/A")).isEqualTo("remote:Library/Movies/A")
        assertThat(AdminPages.remotePath("remote:", "Movies")).isEqualTo("remote:Movies")
        assertThat(AdminPages.normalizeLibraryPath("//Movies//A/")).isEqualTo("Movies/A")
        assertThat(AdminPages.normalizeLibraryPath("Movies/./A")).isNull()
        assertThat(AdminPages.normalizeLibraryPath("Movies/\u0000")).isNull()
        assertThat(AdminPages.parentPath("Movies/A")).isEqualTo("Movies")
        assertThat(AdminPages.parentPath("Movies")).isEqualTo("")
    }

    private fun folder(name: String) = CloudFileService.RemoteEntry(name, true, -1, null)

    private fun missingIdsPage(): String {
        val response = org.springframework.mock.web.MockHttpServletResponse()
        fileBrowser.missingIds(response)
        return response.contentAsString
    }

    @Test
    fun shouldListTheMovieFilesSeriesFoldersAndLooseFilesWithoutAnId() {
        every { cloudFileService.listDirectory("remote:Library/Movies") } returns listOf(folder("A"))
        every { cloudFileService.listFilesRecursively("remote:Library/Movies/A") } returns listOf(
            "Arapef (2009) {tmdb-1}.mkv", "Arapef Pack {tvdb-2}/extra.mkv", "Arapef.<2009>.mkv"
        )
        every { cloudFileService.listDirectory("remote:Library/Series-Shows") } returns listOf(
            folder("I"), folder("Opave Show"), CloudFileService.RemoteEntry("stray.mkv", false, 1, null)
        )
        every { cloudFileService.listDirectory("remote:Library/Series-Shows/I") } returns listOf(
            folder("Ivakisaka"), folder("Ivakisaka Two {tvdb-3}"), CloudFileService.RemoteEntry("loose.mkv", false, 1, null),
            CloudFileService.RemoteEntry("matched {tmdb-4}.mkv", false, 1, null)
        )

        val page = missingIdsPage()

        assertThat(page).contains("A/Arapef.&lt;2009&gt;.mkv", "<b>1 file(s)</b>", "I/Ivakisaka/", "Opave Show/", "I/loose.mkv", "stray.mkv",
            "<b>2 folder(s), 2 loose file(s)</b>", "Done.")
        assertThat(page).doesNotContain("{tmdb-1}", "extra.mkv", "{tvdb-3}", "{tmdb-4}")
        // the files can be deleted from the list, in a new tab so the list stays, the show folders can't
        fun deleteForm(path: String) = "target=\"_blank\"><input type=\"hidden\" name=\"path\" value=\"$path\">"
        assertThat(page).contains(
            deleteForm("Movies/A/Arapef.&lt;2009&gt;.mkv"), deleteForm("Series-Shows/I/loose.mkv"), deleteForm("Series-Shows/stray.mkv")
        )
        assertThat(page.split("action=\"./deleteFile\"")).hasSize(4)
    }

    @Test
    fun shouldTellWhichFoldersCouldNotBeCheckedForIds() {
        every { cloudFileService.listDirectory("remote:Library/Movies") } returns listOf(folder("A"))
        every { cloudFileService.listFilesRecursively("remote:Library/Movies/A") } returns null
        every { cloudFileService.listDirectory("remote:Library/Series-Shows") } returns null

        val page = missingIdsPage()

        assertThat(page).contains("A can't be listed", "1 folder(s) not checked", "Series-Shows can't be listed")
    }

    @Test
    fun shouldListMoviesAndEpisodesWhichAreThereMoreThanOnce() {
        val movies = "remote:Library/Movies/A/"
        val series = "remote:Library/Series-Shows/I/"
        val broken = "remote:Library/Movies/B/"
        every { libraryIndex.letterFolders(listOf(TorrentType.MOVIES, TorrentType.SERIES_SHOWS)) } returns listOf(movies, series, broken)
        every { cloudFileService.getFilesInPath(movies) } returns listOf(
            "${movies}Arapef (2009) {tmdb-1}.1080p.mkv", "${movies}Arapef (2009) {tmdb-1}.720p.mp4",
            "${movies}Arapef (2009) {tmdb-1}.en.srt", "${movies}Opave (2010) {tmdb-2}.mkv"
        )
        val show = "${series}Ivakisaka {tvdb-3}/Season 1/"
        every { cloudFileService.getFilesInPath(series) } returns listOf(
            "${show}Ivakisaka.S01E01.mkv", "${show}Etifan.S01E01.mp4", "${show}Ivakisaka.S01E02.mkv"
        )
        every { cloudFileService.getFilesInPath(broken) } returns null
        val response = org.springframework.mock.web.MockHttpServletResponse()

        duplicateController.duplicates(response)

        // the library is a remote here, so it can't be cleaned up
        assertThat(response.contentAsString).contains("<button type=\"submit\" disabled=\"disabled\">Analyse for cleanup</button>")
        duplicateController.analyseDuplicates()
        verify(exactly = 0) { duplicateCleanup.analyse(any()) }

        assertThat(response.contentAsString).contains(
            "movie {tmdb-1} pt0", "Movies/A/Arapef (2009) {tmdb-1}.720p.mp4", "series {tvdb-3} S01E01",
            "different titles", "Movies/B/ can't be listed", "<b>2 duplicate(s), 4 files</b>"
        )
        assertThat(response.contentAsString).doesNotContain(".srt", "Opave", "S01E02")
    }

    @Test
    fun shouldOfferToDeleteEachFileOfAnUndecidedGroupWithItsRuntime(@org.junit.jupiter.api.io.TempDir library: java.io.File) {
        libraryRoot = library.path
        val season = java.io.File(library, "Series-Shows/S/Show {tvdb-1}/Season 4").also { it.mkdirs() }
        val files = listOf("Show.S04E14.mkv", "Show.S04E14.mp4").map { java.io.File(season, it).also { file -> file.writeText("x") } }
        val versions = files.mapIndexed { index, file ->
            DuplicateCleaner.Version(file, boat.rename.VideoInfo("h264", 1920, 1080, 1_000_000, if (index == 0) 2520.0 else 2515.0))
        }
        val group = DuplicateCleaner.UnsureGroup("series {tvdb-1} S04E14", files, "the episode numbering is probably shifted", versions, officialSeconds = 2520.0)
        every { duplicateCleanup.state } returns DuplicateCleanupService.State.Analysed("id", emptyList(), listOf(group), java.io.File("library"))

        val page = duplicateController.duplicateCleanupPage()

        assertThat(page).contains("Series-Shows/S/Show {tvdb-1}/Season 4/Show.S04E14.mp4 (1080p, h264, 1.0 Mbit/s, 0:41:55")
        assertThat(page).contains("official runtime: 0:42:00")
        // the delete button stays with the end of its line, the size and the button are not separated by a break
        assertThat(page).containsPattern("""GB\)(</b>)?\u00A0<form""")
        assertThat(page).contains("\u00A0GB)")
        assertThat(page).contains("0:41:55, ")
        assertThat(page.substringAfter("Show.S04E14.mp4")).contains("differs most from the official runtime")
        assertThat(page.substringAfter("Show.S04E14.mkv").substringBefore("Show.S04E14.mp4")).doesNotContain("differs most")
        assertThat(page).contains("""<input type="hidden" name="path" value="Series-Shows/S/Show {tvdb-1}/Season 4/Show.S04E14.mkv">""")
        assertThat(page).contains("""<input type="hidden" name="path" value="Series-Shows/S/Show {tvdb-1}/Season 4/Show.S04E14.mp4">""")
    }

    @Test
    fun shouldNotStartARenameRunOnARemoteLibrary() {
        assertThat(renameRunPage()).contains("<button type=\"submit\" disabled=\"disabled\">Preview</button>", "needs RCLONEDIR to be a local folder")

        assertThat(location(renameRunController.previewRename(true))).isEqualTo("./renameRun")
        verify(exactly = 0) { renameRun.preview(any(), any(), any()) }
    }

    @Test
    fun shouldShowThePreviewOfTheRenameRunAndRenameTheSelectedFiles(@org.junit.jupiter.api.io.TempDir library: java.io.File) {
        libraryRoot = library.path
        val result = ContentRenamer.RunResult().apply {
            moves += ContentRenamer.Move(java.io.File(library, "Movies/A/Arapef.2009.mkv"), java.io.File(library, "Movies/A/Arapef (2009) {tmdb-1}.mkv"))
            collisions += ContentRenamer.Move(java.io.File(library, "Movies/O/Opave.mkv"), java.io.File(library, "Movies/O/Opave (2010) {tmdb-2}.mkv"))
            unidentified += java.io.File(library, "Movies/X/Xyzzy.mkv")
        }
        every { renameRun.state } returns RenameRunService.State.Previewed("run-1", library, result, false)

        assertThat(renameRunPage()).contains(
            "1 file(s) to rename, 1 not renamed as the target exists, nothing found for 1, checked the files without an id",
            "name=\"move\" value=\"0\" checked=\"checked\"> Movies/A/Arapef.2009.mkv", "→ Movies/A/Arapef (2009) {tmdb-1}.mkv",
            "Movies/O/Opave.mkv<br>→ Movies/O/Opave (2010) {tmdb-2}.mkv <i>(not renamed, the target exists)</i>",
            "Movies/X/Xyzzy.mkv <i>(nothing found)</i>", "Rename the selected files", "name=\"id\" value=\"run-1\"",
            "name=\"includeTransfer\" value=\"true\"",
            // rename all posts a form of its own with only the id, not every file
            "<form action=\"./renameAllFiles\" method=\"post\" id=\"renameAll\"", "<button type=\"submit\" form=\"renameAll\">Rename all 1 files</button>"
        )

        assertThat(location(renameRunController.previewRename(null))).isEqualTo("./renameRun")
        verify { renameRun.preview(library, false, false) }
        assertThat(location(renameRunController.previewRename(true, true))).isEqualTo("./renameRun")
        verify { renameRun.preview(library, true, true) }
        assertThat(location(renameRunController.renameFiles("run-1", listOf(0), null))).isEqualTo("./renameRun")
        verify { renameRun.rename("run-1", setOf(0), any()) }
        assertThat(location(renameRunController.renameAllFiles("run-1", null))).isEqualTo("./renameRun")
        verify { renameRun.renameAll("run-1", any()) }
    }

    private fun renameRunPage(): String {
        val response = org.springframework.mock.web.MockHttpServletResponse()
        renameRunController.renameRunPage(response)
        return response.contentAsString
    }

    @Test
    fun shouldWriteTheFilesOfARunningPreviewAsTheyAreFound(@org.junit.jupiter.api.io.TempDir library: java.io.File) {
        libraryRoot = library.path
        renameRunController.renameProgressPollMillis = 0
        val result = ContentRenamer.RunResult()
        val preview = RenameRunService.State.Previewed("run-2", library, result, true)
        val running = RenameRunService.State.Running("identifying the files", java.time.Instant.parse("2026-02-01T12:00:00Z"), preview)
        var looks = 0
        // the preview finds a file between the looks of the page and is done at the third one
        every { renameRun.state } answers {
            looks++
            if (looks == 3) result.moves += ContentRenamer.Move(java.io.File(library, "Movies/A/Arapef.2009.mkv"), java.io.File(library, "Movies/A/Arapef (2009) {tmdb-1}.mkv"))
            if (looks == 4) result.unidentified += java.io.File(library, "Movies/X/Xyzzy.mkv")
            if (looks < 5) running else preview
        }

        val html = renameRunPage()

        assertThat(html).contains(
            "<button type=\"submit\" disabled=\"disabled\">Preview</button>", "<p id=\"progress\">identifying the files since 2026-02-01 12:00 UTC",
            "name=\"move\" value=\"0\" checked=\"checked\"> Movies/A/Arapef.2009.mkv", "Movies/X/Xyzzy.mkv <i>(nothing found)</i>",
            "data-progress=\"done, checked 0 files\"", "<script>${AdminPages.RENAME_PROGRESS_SCRIPT}</script>", "1 file(s) to rename", "Rename the selected files", "name=\"id\" value=\"run-2\"",
        )
        // the button which renames comes after the files, when the preview is done
        assertThat(html.indexOf(">Rename the selected files</button>")).isGreaterThan(html.indexOf("Xyzzy.mkv"))
        assertThat(html.split("Arapef.2009.mkv</label>").size).isEqualTo(2)
    }

    @Test
    fun shouldFindTheFoldersWithoutFilesDeepestFirstAndKeepTheLetterFolders() {
        val folders = listOf("Movies", "Movies/A", "Movies/B", "Series-Shows/S/Mock Show", "Series-Shows/S/Mock Show/Season 1", "Series-Shows/S/Full", "Series-Shows/S/Full/Season 1")
        val files = listOf("Movies/A/a.mkv", "Series-Shows/S/Full/Season 1/e.mkv")

        assertThat(LibraryCleanupController.emptyFolders(folders, files))
            .containsExactly("Series-Shows/S/Mock Show/Season 1", "Series-Shows/S/Mock Show")
    }

    @Test
    fun shouldListTheEmptyFoldersWithoutDeletingThem() {
        every { cloudFileService.listDirectoriesRecursively("remote:Library") } returns listOf("Series-Shows/S/Mock Show")
        every { cloudFileService.listFilesRecursively("remote:Library") } returns emptyList()

        val html = libraryCleanup.emptyFoldersPage()

        assertThat(html).contains("Series-Shows/S/Mock Show", "delete 1 empty folder(s)", "action=\"./deleteEmptyFolders\"")
        verify(exactly = 0) { cloudFileService.deleteEmptyDirectory(any()) }
    }

    @Test
    fun shouldDeleteTheEmptyFoldersDeepestFirstAndReportFailures() {
        every { cloudFileService.listDirectoriesRecursively("remote:Library") } returns listOf(
            "Series-Shows/S/Mock Show", "Series-Shows/S/Mock Show/Season 1", "Series-Shows/S/Other"
        )
        every { cloudFileService.listFilesRecursively("remote:Library") } returns emptyList()
        every { cloudFileService.deleteEmptyDirectory("remote:Library/Series-Shows/S/Other") } returns "directory not empty"
        every { cloudFileService.deleteEmptyDirectory(neq("remote:Library/Series-Shows/S/Other")) } returns null

        val target = location(libraryCleanup.deleteEmptyFolders(null))

        assertThat(java.net.URLDecoder.decode(target, "UTF-8")).contains("deleted 2 empty folder(s)", "1 failed", "[Series-Shows/S/Other]")
        io.mockk.verifyOrder {
            cloudFileService.deleteEmptyDirectory("remote:Library/Series-Shows/S/Mock Show/Season 1")
            cloudFileService.deleteEmptyDirectory("remote:Library/Series-Shows/S/Mock Show")
        }
    }

    @Test
    fun shouldDeleteNothingIfTheLibraryCantBeListed() {
        every { cloudFileService.listDirectoriesRecursively("remote:Library") } returns listOf("Series-Shows/S/Mock Show")
        every { cloudFileService.listFilesRecursively("remote:Library") } returns null

        assertThat(java.net.URLDecoder.decode(location(libraryCleanup.deleteEmptyFolders(null)), "UTF-8")).contains("nothing deleted")
        verify(exactly = 0) { cloudFileService.deleteEmptyDirectory(any()) }
    }

    private val gb = 1024L * 1024 * 1024

    @Test
    fun shouldListTheFilesAbove40GbLargestFirst() {
        every { cloudFileService.listFilesWithSizeRecursively("remote:Library") } returns listOf(
            CloudFileService.RemoteFile("Movies/A/a.mkv", 41 * gb),
            CloudFileService.RemoteFile("Movies/B/b.mkv", 40 * gb),
            CloudFileService.RemoteFile("Movies/C/c.mkv", 60 * gb),
        )

        val html = libraryCleanup.largeFilesPage()

        assertThat(html).contains("60.0 GB Movies/C/c.mkv", "41.0 GB Movies/A/a.mkv", "action=\"./deleteAndQueue\"", "action=\"./deleteFile\"")
        assertThat(html).doesNotContain("b.mkv")
        assertThat(html.indexOf("c.mkv")).isLessThan(html.indexOf("a.mkv"))
    }

    @Test
    fun shouldDeleteAMovieAndQueueItByItsId() {
        val movie = MediaItem("Some Movie", year = 2001, type = MediaType.Movie, id = "{tmdb-1}")
        every { mediaProxyService.findByRemoteMediaId("{tmdb-1}", any(), null) } returns movie
        every { cloudFileService.deleteFile("remote:Library/Movies/S/Some Movie (2001) {tmdb-1}.mkv") } returns null

        val target = location(libraryCleanup.deleteAndQueue("Movies/S/Some Movie (2001) {tmdb-1}.mkv", null))

        assertThat(java.net.URLDecoder.decode(target, "UTF-8")).contains("deleted [Movies/S/Some Movie (2001) {tmdb-1}.mkv] and queued [Some Movie (2001)]")
        io.mockk.verifyOrder {
            cloudFileService.deleteFile("remote:Library/Movies/S/Some Movie (2001) {tmdb-1}.mkv")
            queueService.add(movie)
        }
    }

    @Test
    fun shouldQueueAMovieWithoutIdByItsNameAndYear() {
        every { cloudFileService.deleteFile(any()) } returns null

        libraryCleanup.deleteAndQueue("Movies/S/Some.Movie.2001.2160p.REMUX.mkv", null)

        verify { queueService.add(match { it.title == "Some Movie" && it.year == 2001 && it.type == MediaType.Movie }) }
    }

    @Test
    fun shouldKeepAFileWhichIsNoMovieOrCantBeDeleted() {
        every { mediaProxyService.findByRemoteMediaId("{tvdb-2}", any(), null) } returns MediaItem("Some Show", type = MediaType.Series, id = "{tvdb-2}")
        every { cloudFileService.deleteFile(any()) } returns "rclone failed"

        val series = java.net.URLDecoder.decode(location(libraryCleanup.deleteAndQueue("Series-Shows/S/Some Show {tvdb-2}/Season 1/e.mkv", null)), "UTF-8")
        val failed = java.net.URLDecoder.decode(location(libraryCleanup.deleteAndQueue("Movies/S/Some.Movie.2001.mkv", null)), "UTF-8")

        assertThat(series).contains("only movies can be queued, nothing deleted")
        assertThat(failed).contains("rclone failed", "not queued")
        verify(exactly = 1) { cloudFileService.deleteFile(any()) }
        verify(exactly = 0) { queueService.add(any()) }
    }

    private fun givenLibraryFiles(movies: List<String>? = emptyList(), series: List<String>? = emptyList()) {
        every { cloudFileService.listFilesRecursively("remote:Library/Movies") } returns movies
        every { cloudFileService.listFilesRecursively("remote:Library/Series-Shows") } returns series
    }

    @Test
    fun shouldListTheSubtitlesWithoutAVideoAndOfferToDeleteTheCertainOnes() {
        givenLibraryFiles(
            movies = listOf("A/Gone (2001) {tmdb-1}.1080p.en.srt", "A/Kept (2002) {tmdb-2}.1080p.mkv", "A/Kept (2002) {tmdb-2}.1080p.en.srt", "A/Leftover Pack English.srt"),
        )

        val html = libraryCleanup.orphanSubtitlesPage()

        assertThat(html).contains("Movies/A/Gone (2001) {tmdb-1}.1080p.en.srt", "delete these 1 subtitle(s)", "Movies/A/Leftover Pack English.srt", "Dead weight", "name=\"includeUnclear\" value=\"true\"")
        assertThat(html).doesNotContain("Kept (2002)")
    }

    @Test
    fun shouldDeleteOnlyTheCertainSubtitlesWithoutAVideo() {
        givenLibraryFiles(movies = listOf("A/Gone (2001) {tmdb-1}.en.srt", "A/Leftover Pack English.srt"))
        every { cloudFileService.deleteFile(any()) } returns null

        val target = java.net.URLDecoder.decode(location(libraryCleanup.deleteOrphanSubtitles(null)), "UTF-8")

        assertThat(target).contains("deleted 1 subtitle(s) without a video")
        verify(exactly = 1) { cloudFileService.deleteFile("remote:Library/Movies/A/Gone (2001) {tmdb-1}.en.srt") }
        verify(exactly = 1) { cloudFileService.deleteFile(any()) }
    }

    @Test
    fun shouldNotCheckAFolderWhichCantBeListed() {
        givenLibraryFiles(movies = null)

        assertThat(libraryCleanup.orphanSubtitlesPage()).contains("Movies can't be listed, not checked")
    }

    @Test
    fun shouldDeleteOnlyTheSubtitlesWithoutAVideoOfTheirNameOnRequest() {
        givenLibraryFiles(movies = listOf("A/Gone (2001) {tmdb-1}.en.srt", "A/Leftover Pack English.srt"))
        every { cloudFileService.deleteFile(any()) } returns null

        val target = java.net.URLDecoder.decode(location(libraryCleanup.deleteOrphanSubtitles(null, includeUnclear = true)), "UTF-8")

        assertThat(target).contains("deleted 1 subtitle(s) without a video")
        verify(exactly = 1) { cloudFileService.deleteFile("remote:Library/Movies/A/Leftover Pack English.srt") }
        verify(exactly = 1) { cloudFileService.deleteFile(any()) }
    }
}
