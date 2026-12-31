package boat.transfer

import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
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
 * The transfers in MongoDB. They are changed by several threads (the status updates, the uploads, the progress page), so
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
     * Transfers saved before [Transfer.hosterName] and [Transfer.mediaTitle] existed only have their name. They get both
     * parts once, from the name, before anything else reads them. Their name stays as it is, so an older version of boat
     * can still read them.
     */
    @PostConstruct
    fun splitNamesOfOlderTransfers() {
        runCatching {
            val collection = mongoOperations.getCollection(mongoOperations.getCollectionName(Transfer::class.java))
            var split = 0
            collection.find(Filters.exists(HOSTER_NAME, false)).forEach { document ->
                val (mediaTitle, hosterName) = Transfer.splitName(document.getString("name").orEmpty(), document["remoteMediaId"] != null)
                val update = Updates.combine(listOfNotNull(Updates.set(HOSTER_NAME, hosterName), mediaTitle?.let { Updates.set("mediaTitle", it) }))
                // a transfer which got its parts meanwhile keeps them
                val result = collection.updateOne(Filters.and(Filters.eq("_id", document["_id"]), Filters.exists(HOSTER_NAME, false)), update)
                split += result.modifiedCount.toInt()
            }
            if (split > 0) log.info("split the names of {} transfers into media title and hoster name", split)
        }.onFailure { log.error("could not split the names of the older transfers: {}", it.message) }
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

    /**
     * Only sets [Transfer.prioritized], false if there is no such transfer (anymore). Unlike [save] it leaves
     * [Transfer.updated] alone: the order of the uploads and the pause before a rejected transfer is sent again go by it.
     * The new version makes a save of the transfer as it was before fail, so that doesn't undo it.
     */
    fun setPrioritized(id: String, prioritized: Boolean): Boolean {
        val update = Update().set("prioritized", prioritized).inc("version", 1)
        return mongoOperations.updateFirst(Query(Criteria.where("_id").`is`(id)), update, Transfer::class.java).matchedCount > 0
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
        private const val HOSTER_NAME = "hosterName"
    }
}
