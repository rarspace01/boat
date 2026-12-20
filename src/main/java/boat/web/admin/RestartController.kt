package boat.web.admin

import boat.jobs.ShutdownService
import boat.web.admin.AdminPages.redirectToAdmin
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The restart buttons of the admin page. boat ends its process ([ShutdownService]), the container starts it again. The
 * normal restart waits for a running upload, the forced one cuts it off.
 */
@RestController
@RequestMapping("/boat/admin")
class RestartController(private val shutdownService: ShutdownService) {

    @PostMapping("/restart")
    fun restart(): ResponseEntity<Void> = redirectToAdmin(shutdownService.shutdownWhenNoUploadIsRunning("restart by an admin"))

    @PostMapping("/restartNow")
    fun restartNow(): ResponseEntity<Void> = redirectToAdmin(shutdownService.shutdownNow("forced restart by an admin"))
}
