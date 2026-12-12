package boat.library

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class CloudFileServiceCommandTest {

    @Test
    fun shouldPassPathWithShellCharactersAsOneArgument() {
        val path = "remote:Movies/A/'; rm -rf ~; echo '/"

        assertThat(CloudFileService.buildLsjsonArguments(path))
            .containsExactly("lsjson", "--recursive", path)
    }

    @Test
    fun shouldListTransferFolderNonRecursive() {
        assertThat(CloudFileService.buildLsjsonArguments("remote:/transfer/"))
            .containsExactly("lsjson", "remote:/transfer/")
    }
}
