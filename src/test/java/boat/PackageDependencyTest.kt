package boat

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Guards the package structure (`docs/architecture.md`).
 *
 * Every dependency between packages of `src/main/java/boat` has to be listed in [ALLOWED].
 * A new edge fails the test, and so does a listed edge that no longer exists: the list
 * may only shrink. When you remove a dependency, remove its line here.
 */
class PackageDependencyTest {

    @Test
    fun `package dependencies match the allowed list`() {
        val actual = packageDependencies()

        assertThat(actual - ALLOWED)
            .describedAs("new package dependencies; avoid them or add them to ALLOWED on purpose")
            .isEmpty()
        assertThat(ALLOWED - actual)
            .describedAs("dependencies that are gone; remove them from ALLOWED")
            .isEmpty()
    }

    @Test
    fun `every package only depends on the layers below it`() {
        val upwards = packageDependencies().filter { edge ->
            val (from, to) = edge.split(" -> ")
            layerOf(to) >= layerOf(from)
        }

        assertThat(upwards).describedAs("dependencies on the same or a higher layer, see LAYERS").isEmpty()
    }

    @Test
    fun `every package has a layer`() {
        val packages = packageDependencies().flatMap { it.split(" -> ") }.toSet()

        assertThat(packages - LAYERS.flatten().toSet()).isEmpty()
    }

    @Test
    fun `search does not depend on the hosters or the web layer`() {
        val fromSearch = packageDependencies().filter { it.startsWith("boat.search") }

        assertThat(fromSearch.map { it.substringAfter(" -> ") }).allMatch { it in setOf("boat.core", "boat.releases", "boat.search") }
    }

    @Test
    fun `nothing depends on the root package, it only starts and configures the application`() {
        assertThat(packageDependencies().filter { it.endsWith(" -> boat") }).isEmpty()
    }

    @Test
    fun `only the pages and the root package depend on the web packages`() {
        assertThat(packageDependencies().filter { it.substringAfter(" -> ").startsWith("boat.web") })
            .allMatch { it.startsWith("boat.web") || it.startsWith("boat -> ") }
    }

    @Test
    fun `the page frame depends on nothing of boat`() {
        assertThat(packageDependencies().filter { it.startsWith("boat.web.html ->") }).isEmpty()
    }

    @Test
    fun `library does not depend on media or the search`() {
        assertThat(packageDependencies()).doesNotContain("boat.library -> boat.media", "boat.library -> boat.search")
    }

    @Test
    fun `the hosters do not depend on the library`() {
        assertThat(packageDependencies()).doesNotContain("boat.hoster -> boat.library")
    }

    private fun layerOf(pkg: String): Int = LAYERS.indexOfFirst { pkg in it }.also { check(it >= 0) { "$pkg has no layer" } }

    private fun packageDependencies(): Set<String> {
        val root = File("src/main/java/boat")
        assertThat(root).isDirectory()
        return root.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .flatMap { file ->
                val source = file.readText()
                val pkg = PACKAGE.find(source)?.groupValues?.get(1) ?: return@flatMap emptySequence()
                val code = source
                    .replace(BLOCK_COMMENT, "")
                    .replace(LINE_COMMENT, "")
                    .replace(STRING, "\"\"")
                val references = REFERENCE.findAll(code)
                    .map { ref -> ref.value.split('.').filter { it.first().isLowerCase() }.joinToString(".") }
                // an import of a top-level function or property names no class: its package is all but the last part
                val imports = IMPORT.findAll(code).map { import ->
                    val parts = import.groupValues[1].split('.')
                    val firstClass = parts.indexOfFirst { it.first().isUpperCase() }
                    parts.take(if (firstClass >= 0) firstClass else parts.size - 1).joinToString(".")
                }
                (references + imports)
                    .filter { it != pkg }
                    .map { "$pkg -> $it" }
            }
            .toSet()
    }

    private companion object {
        val PACKAGE = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
        val BLOCK_COMMENT = Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL)
        val LINE_COMMENT = Regex("""//[^\n]*""")
        // unrolled ("[^"\\]*" repeats without a group), a group repeated per character overflows the stack on long strings
        val STRING = Regex(""""[^"\\]*(?:\\.[^"\\]*)*"""")
        val IMPORT = Regex("""^import\s+(boat(?:\.\w+)+)""", RegexOption.MULTILINE)
        val REFERENCE = Regex("""\bboat(?:\.[a-z]\w*)*\.[A-Z]\w*""")

        /**
         * The packages by feature, from the bottom: a package may only use the layers below its own. `core` has what all
         * of them need (settings, http, executors, caches), the web packages and the root package (the start and the
         * configuration of the application) are on top.
         */
        val LAYERS = listOf(
            setOf("boat.core", "boat.web.html"),
            setOf("boat.releases"),
            setOf("boat.media", "boat.search", "boat.security"),
            setOf("boat.search.engines", "boat.library", "boat.transfer", "boat.mediathek"),
            setOf("boat.hoster", "boat.rename"),
            setOf("boat.download", "boat.reencode"),
            setOf("boat.queue", "boat.subtitles"),
            setOf("boat.subscription", "boat.savings"),
            setOf("boat.jobs"),
            setOf("boat.web.admin"),
            setOf("boat.web"),
            setOf("boat"),
        )

        val ALLOWED = setOf(
            "boat -> boat.core",
            "boat -> boat.rename",
            "boat -> boat.security",
            "boat -> boat.web",
            "boat -> boat.web.admin",
            "boat.download -> boat.core",
            "boat.download -> boat.hoster",
            "boat.download -> boat.library",
            "boat.download -> boat.media",
            "boat.download -> boat.releases",
            "boat.download -> boat.rename",
            "boat.download -> boat.search",
            "boat.download -> boat.transfer",
            "boat.hoster -> boat.core",
            "boat.hoster -> boat.releases",
            "boat.hoster -> boat.search",
            "boat.hoster -> boat.transfer",
            "boat.jobs -> boat.core",
            "boat.jobs -> boat.download",
            "boat.jobs -> boat.library",
            "boat.jobs -> boat.queue",
            "boat.jobs -> boat.subscription",
            "boat.jobs -> boat.search",
            "boat.jobs -> boat.transfer",
            "boat.library -> boat.core",
            "boat.library -> boat.releases",
            "boat.media -> boat.core",
            "boat.mediathek -> boat.core",
            "boat.mediathek -> boat.media",
            "boat.mediathek -> boat.releases",
            "boat.queue -> boat.core",
            "boat.queue -> boat.download",
            "boat.queue -> boat.hoster",
            "boat.queue -> boat.library",
            "boat.queue -> boat.media",
            "boat.queue -> boat.releases",
            "boat.queue -> boat.search",
            "boat.queue -> boat.transfer",
            "boat.subscription -> boat.core",
            "boat.subscription -> boat.library",
            "boat.subscription -> boat.media",
            "boat.subscription -> boat.queue",
            "boat.subscription -> boat.releases",
            "boat.subscription -> boat.transfer",
            "boat.releases -> boat.core",
            "boat.reencode -> boat.core",
            "boat.reencode -> boat.releases",
            "boat.reencode -> boat.rename",
            "boat.savings -> boat.core",
            "boat.savings -> boat.download",
            "boat.savings -> boat.library",
            "boat.savings -> boat.media",
            "boat.savings -> boat.queue",
            "boat.savings -> boat.releases",
            "boat.savings -> boat.rename",
            "boat.savings -> boat.search",
            "boat.savings -> boat.transfer",
            "boat.subtitles -> boat.core",
            "boat.subtitles -> boat.media",
            "boat.subtitles -> boat.releases",
            "boat.subtitles -> boat.rename",
            "boat.subtitles -> boat.reencode",
            "boat.rename -> boat.core",
            "boat.rename -> boat.library",
            "boat.rename -> boat.media",
            "boat.rename -> boat.releases",
            "boat.search -> boat.core",
            "boat.search -> boat.releases",
            "boat.search.engines -> boat.core",
            "boat.search.engines -> boat.releases",
            "boat.search.engines -> boat.search",
            "boat.security -> boat.core",
            "boat.transfer -> boat.core",
            "boat.transfer -> boat.media",
            "boat.web -> boat.core",
            "boat.web -> boat.download",
            "boat.web -> boat.hoster",
            "boat.web -> boat.jobs",
            "boat.web -> boat.library",
            "boat.web -> boat.media",
            "boat.web -> boat.mediathek",
            "boat.web -> boat.queue",
            "boat.web -> boat.releases",
            "boat.web -> boat.rename",
            "boat.web -> boat.search",
            "boat.web -> boat.subscription",
            "boat.web -> boat.subtitles",
            "boat.web -> boat.transfer",
            "boat.web -> boat.web.admin",
            "boat.web -> boat.web.html",
            "boat.web.admin -> boat.core",
            "boat.web.admin -> boat.hoster",
            "boat.web.admin -> boat.jobs",
            "boat.web.admin -> boat.library",
            "boat.web.admin -> boat.media",
            "boat.web.admin -> boat.queue",
            "boat.web.admin -> boat.reencode",
            "boat.web.admin -> boat.releases",
            "boat.web.admin -> boat.rename",
            "boat.web.admin -> boat.savings",
            "boat.web.admin -> boat.search",
            "boat.web.admin -> boat.security",
            "boat.web.admin -> boat.subtitles",
            "boat.web.admin -> boat.transfer",
            "boat.web.admin -> boat.web.html",
        )
    }
}
