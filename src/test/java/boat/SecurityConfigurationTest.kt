package boat

import boat.web.html.html
import boat.web.ProgressController.Companion.queue
import boat.web.TransferHtml.transferControls
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

internal class SecurityConfigurationTest {

    @Test
    fun shouldAllowOnlyTheConfirmationOfTheDeleteButtonAsScript() {
        // the sha256 of WebPages.CONFIRM_DELETE_SCRIPT , AdminPages.CONFIRM_DELETE_FILE_SCRIPT, WebPages.CONFIRM_CLEAR_QUEUE_SCRIPT and AdminPages.CONFIRM_CLEAN_DUPLICATES_SCRIPT as browsers compute it of the onsubmit attribute (Python's
        // hashlib), update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY)
            .contains("script-src 'unsafe-hashes' 'sha256-KJdddbuLVORNv/0OoRD0PUdaZ12zzA9lHi0L5rQaDCA=' 'sha256-3EquHzQTmBOi61oLhwh3z4Mynay5KWdSgHPRN7eF7Lk=' 'sha256-5qZ43l1tBOCMZL9BC0lBUd/4Gh4xTVDthgCrNBZYnYs=' 'sha256-moeJtezoLqom+EfIUi+SGFiMZMAOmixnfxJue76pBkk='")
            .contains("default-src 'none'", "form-action 'self'", "frame-ancestors 'none'")
            .contains("img-src data: https://image.tmdb.org https://artworks.thetvdb.com;")
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY.substringAfter("script-src").substringBefore(";"))
            .doesNotContain("'unsafe-inline'")
    }

    @Test
    fun shouldUseTheAllowedScriptOnTheDeleteButton() {
        val html = html { transferControls(boat.transfer.Transfer(id = "1")) }

        assertThat(html).contains("onsubmit=\"${boat.web.WebPages.CONFIRM_DELETE_SCRIPT}\"")
    }

    @Test
    fun shouldAllowTheConfirmationOfAReleaseOfAnotherYear() {
        // the sha256 of WebPages.CONFIRM_OTHER_YEAR_SCRIPT, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-kAMKK2f6uc1ssSKtI+Ljn2nvCPg3rbcOC/jy9L/znIo='")
    }

    @Test
    fun shouldAllowTheConfirmationOfStoppingASubscription() {
        // the sha256 of WebPages.CONFIRM_STOP_SUBSCRIPTION_SCRIPT, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-lfe4AWSKPGxx3ruHTRIlnazkWi7WwZeeIbkzfmpeuIA='")
    }

    @Test
    fun shouldAllowTheConfirmationOfDeletingTheIdenticalSubtitles() {
        // the sha256 of AdminPages.CONFIRM_DELETE_IDENTICAL_SUBTITLES_SCRIPT, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-9Jq38oVh11QAGxqyVA4ezbIWDaNJNRGbYZ7h6sEdOvw='")
    }

    @Test
    fun shouldAllowTheConfirmationOfDeletingAndQueueingAFile() {
        // the sha256 of AdminPages.CONFIRM_DELETE_AND_QUEUE_SCRIPT, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-vsDPdPL7vAtuZEH9NoxPbKnSf4q5AdB6GGukHvPukj0='")
    }

    @Test
    fun shouldAllowTheConfirmationOfDeletingTheSubtitlesWithoutAVideoOfTheirName() {
        // the sha256 of AdminPages.CONFIRM_DELETE_UNCLEAR_SUBTITLES_SCRIPT as the browser computes it of the attribute (the apostrophe is escaped in the script), update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-Y+f6YwIoLKrOPsVgnoMfKv4QUiIfYlKeMyDMY2BsD2M='")
    }

    @Test
    fun shouldAllowTheScriptWhichShowsTheProgressOfTheRenameRun() {
        // the sha256 of AdminPages.RENAME_PROGRESS_SCRIPT, the content of a script element, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-ZUnZ/F+s/sKL0QptiSRb9JeG/jZ6cWvEJead0ewU1cU='")
    }

    @Test
    fun shouldAllowTheScriptWhichUpdatesTheTransfersToLoadThemFromBoatOnly() {
        // the sha256 of ProgressController.TRANSFERS_REFRESH_SCRIPT, the content of a script element, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-dUxvjXaHYkiRlKzrg9hvbIN4pxSLsB9Ytwh+2z5f4Qc='", "connect-src 'self';")
    }

    @Test
    fun shouldAllowTheConfirmationOfTheForcedRestart() {
        // the sha256 of AdminPages.CONFIRM_RESTART_NOW_SCRIPT, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-aeqh0SEi1OZA/J0EN6ICwHfOucreLYnS8EmsfzUkkWc='")
    }

    @Test
    fun shouldAllowTheConfirmationOfDeletingAFolder() {
        // the sha256 of AdminPages.CONFIRM_DELETE_FOLDER_SCRIPT, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-2OO25uBkmyG2lfNdXAjBibZiQnKA0nn10Cs9NUoqCEI='")
    }

    @Test
    fun shouldAllowTheConfirmationOfDeletingTheUnwantedFiles() {
        // the sha256 of AdminPages.CONFIRM_DELETE_UNWANTED_FILES_SCRIPT, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-RsUzsu/nROqLYuSR2dLbPO035U4W9ugKT4EZi3bkxJc='")
    }

    @Test
    fun shouldAllowToSelectAllDuplicates() {
        // the sha256 of AdminPages.SELECT_ALL_DUPLICATES_SCRIPT, update it when the text changes
        assertThat(SecurityConfiguration.CONTENT_SECURITY_POLICY).contains("'sha256-iq0RG/VLsRHB3/Va/y9gyGBmasav2eP3YnwDazCmYUw='")
    }
}
