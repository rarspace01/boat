package boat.services

import boat.model.Transfer
import boat.repositories.TransferRepository
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.data.mongodb.core.MongoOperations
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Service
import java.time.Instant

/**
 * The transfers in MongoDB. They are changed by several threads (the status updates, the uploads, the info page), so
 * they are versioned ([Transfer.version]): [save] fails instead of overwriting a change made since the transfer was read.
 */
@Service
class TransferService(private val transferRepository: TransferRepository, private val mongoOperations: MongoOperations) {

    /**
     * Transfers saved before [Transfer.version] existed have none, they would count as new and be inserted a second
     * time. They get version 0 once, before anything else reads them.
     */
    @PostConstruct
    fun addVersionToOlderTransfers() {
        runCatching {
            val result = mongoOperations.updateMulti(Query(Criteria.where("version").exists(false)), Update().set("version", 0L), Transfer::class.java)
            if (result.modifiedCount > 0) log.info("added a version to {} transfers", result.modifiedCount)
        }.onFailure { log.error("could not add a version to the older transfers: {}", it.message) }
    }

    /**
     * Saves the transfer. Throws [OptimisticLockingFailureException] if it was changed or deleted since it was read,
     * then nothing is saved: read it again or leave it to the next run.
     */
    fun save(transfer: Transfer) {
        transfer.updated = Instant.now()
        transfer.errorSince = if (transfer.transferStatus.isError()) transfer.errorSince ?: transfer.updated else null
        val saved = transferRepository.save(transfer)
        transfer.version = saved.version
    }

    fun delete(transfer: Transfer) {
        log.info("Deleting Transfer: {}", transfer)
        transferRepository.deleteById(transfer.id)
    }

    fun getAll(): List<Transfer> {
        return transferRepository.findAll()
    }

    fun getById(id: String): Transfer? {
        return transferRepository.findById(id).orElse(null)
    }

    companion object {
        private val log = LoggerFactory.getLogger(TransferService::class.java)
    }
}
