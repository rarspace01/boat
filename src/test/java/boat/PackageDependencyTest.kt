package boat

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Guards the package structure (review item A4).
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
    fun `search does not depend on the hosters or the web layer`() {
        val fromTorrent = packageDependencies().filter { it.startsWith("boat.torrent ->") }

        assertThat(fromTorrent).doesNotContain("boat.torrent -> boat.multifileHoster", "boat.torrent -> boat", "boat.torrent -> boat.web")
    }

    @Test
    fun `nothing depends on the root package, it only starts and configures the application`() {
        assertThat(packageDependencies().filter { it.endsWith(" -> boat") }).isEmpty()
    }

    @Test
    fun `only the pages depend on the web package`() {
        assertThat(packageDependencies().filter { it.endsWith(" -> boat.web") }).containsExactly("boat -> boat.web")
    }

    @Test
    fun `the page frame depends on nothing of boat`() {
        assertThat(packageDependencies().filter { it.startsWith("boat.html ->") }).isEmpty()
    }

    @Test
    fun `library does not depend on info`() {
        assertThat(packageDependencies()).doesNotContain("boat.library -> boat.info")
    }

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

        val ALLOWED = setOf(
            "boat -> boat.admin",
            "boat -> boat.cli",
            "boat -> boat.config",
            "boat -> boat.security",
            "boat -> boat.utilities",
            "boat -> boat.web",
            "boat.admin -> boat.config",
            "boat.admin -> boat.html",
            "boat.admin -> boat.info",
            "boat.admin -> boat.library",
            "boat.admin -> boat.model",
            "boat.admin -> boat.rename",
            "boat.admin -> boat.repositories",
            "boat.admin -> boat.security",
            "boat.admin -> boat.services",
            "boat.admin -> boat.torrent",
            "boat.admin -> boat.utilities",
            "boat.cli -> boat.rename",
            "boat.cli -> boat.services",
            "boat.cli -> boat.torrent",
            "boat.config -> boat.model",
            "boat.config -> boat.utilities",
            "boat.info -> boat.config",
            "boat.info -> boat.model",
            "boat.info -> boat.repositories",
            "boat.info -> boat.torrent",
            "boat.info -> boat.utilities",
            "boat.library -> boat.config",
            "boat.library -> boat.torrent",
            "boat.library -> boat.utilities",
            "boat.mapper -> boat.model",
            "boat.mapper -> boat.torrent",
            "boat.model -> boat.info",
            "boat.model -> boat.torrent",
            "boat.multifileHoster -> boat.config",
            "boat.multifileHoster -> boat.info",
            "boat.multifileHoster -> boat.library",
            "boat.multifileHoster -> boat.mapper",
            "boat.multifileHoster -> boat.model",
            "boat.multifileHoster -> boat.rename",
            "boat.multifileHoster -> boat.services",
            "boat.multifileHoster -> boat.torrent",
            "boat.multifileHoster -> boat.utilities",
            "boat.rename -> boat.config",
            "boat.rename -> boat.info",
            "boat.rename -> boat.library",
            "boat.rename -> boat.torrent",
            "boat.rename -> boat.utilities",
            "boat.repositories -> boat.model",
            "boat.security -> boat.config",
            "boat.security -> boat.repositories",
            "boat.security -> boat.utilities",
            "boat.services -> boat.config",
            "boat.services -> boat.info",
            "boat.services -> boat.library",
            "boat.services -> boat.model",
            "boat.services -> boat.multifileHoster",
            "boat.services -> boat.rename",
            "boat.services -> boat.repositories",
            "boat.services -> boat.torrent",
            "boat.services -> boat.utilities",
            "boat.torrent -> boat.info",
            "boat.torrent -> boat.model",
            "boat.torrent -> boat.utilities",
            "boat.torrent.searchEngines -> boat.config",
            "boat.torrent.searchEngines -> boat.torrent",
            "boat.torrent.searchEngines -> boat.utilities",
            "boat.utilities -> boat.config",
            "boat.web -> boat.admin",
            "boat.web -> boat.html",
            "boat.web -> boat.info",
            "boat.web -> boat.library",
            "boat.web -> boat.model",
            "boat.web -> boat.multifileHoster",
            "boat.web -> boat.rename",
            "boat.web -> boat.services",
            "boat.web -> boat.torrent",
            "boat.web -> boat.utilities",
        )
    }
}
