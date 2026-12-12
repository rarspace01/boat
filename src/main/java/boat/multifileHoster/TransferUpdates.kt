package boat.multifileHoster

import boat.model.Transfer
import boat.services.TransferService
import org.slf4j.LoggerFactory
import org.springframework.dao.OptimisticLockingFailureException

private val log = LoggerFactory.getLogger("boat.multifileHoster.TransferUpdates")

/** How often a transfer which someone else saves meanwhile is read and changed again. */
private const val MAX_UPDATE_ATTEMPTS = 3

/**
 * Applies [change] to the [transfer] and saves it. If the transfer was changed by someone else since it was read,
 * the change is applied to the current one ([updateTransfer]). Null if it was deleted meanwhile.
 */
internal fun TransferService.saveWith(transfer: Transfer, change: (Transfer) -> Unit): Transfer? {
    change(transfer)
    return try {
        save(transfer)
        transfer
    } catch (e: OptimisticLockingFailureException) {
        updateTransfer(transfer.id, change)
    }
}

/**
 * Reads the transfer, applies [change] and saves it, read and changed again if someone else saved it in between.
 * Null if it doesn't exist (anymore) or kept changing.
 */
internal fun TransferService.updateTransfer(id: String, change: (Transfer) -> Unit): Transfer? {
    repeat(MAX_UPDATE_ATTEMPTS) {
        val transfer = getById(id) ?: return null
        change(transfer)
        try {
            save(transfer)
            return transfer
        } catch (e: OptimisticLockingFailureException) {
            log.debug("transfer {} changed meanwhile, reading it again", id)
        }
    }
    log.warn("transfer {} kept changing, gave up updating it", id)
    return null
}
