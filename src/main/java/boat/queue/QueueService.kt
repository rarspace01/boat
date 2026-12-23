package boat.queue

import boat.core.LoggerDelegate
import jakarta.annotation.PostConstruct
import org.springframework.stereotype.Service
import boat.media.MediaItem

/** The queue, first in, first out, kept in MongoDB so it survives a restart. */
@Service
class QueueService(private val queueRepository: QueueRepository) {

    /** Guarded by `this`, keeps the order of entries added within the same millisecond. */
    private var lastSequence = 0L

    /**
     * Entries saved under an older form of their id ([QueueEntry.idOf]) get their current id, in their place. The queue
     * removes an entry by the id of its item, one with another id would stay at the head of the queue for ever.
     */
    @PostConstruct
    @Synchronized
    fun updateIds() {
        queueRepository.findAllByOrderBySequenceAsc().forEach { entry ->
            val id = QueueEntry.idOf(entry.toMediaItem())
            if (entry.id == id) return@forEach
            if (!queueRepository.existsById(id)) queueRepository.save(entry.copy(id = id))
            queueRepository.deleteById(entry.id)
            logger.info("queue entry [{}] is now [{}]", entry.id, id)
        }
    }

    /** Like [add] for each of them, but written at once: the import of a backup adds thousands. */
    @Synchronized
    fun addAll(listOfMediaItems: List<MediaItem>) {
        if (listOfMediaItems.isEmpty()) return
        val queued = queueRepository.findAllByOrderBySequenceAsc().mapTo(HashSet()) { it.id }
        val added = listOfMediaItems.filter { queued.add(QueueEntry.idOf(it)) }.map { QueueEntry.of(it, nextSequence()) }
        if (added.isNotEmpty()) queueRepository.insert(added)
    }

    /** An item that is already queued keeps its place. */
    @Synchronized
    fun add(mediaItem: MediaItem) {
        if (queueRepository.existsById(QueueEntry.idOf(mediaItem))) return
        queueRepository.save(QueueEntry.of(mediaItem, nextSequence()))
    }

    private fun nextSequence(): Long {
        lastSequence = maxOf(lastSequence + 1, System.currentTimeMillis())
        return lastSequence
    }

    @Synchronized
    fun remove(mediaItem: MediaItem) {
        queueRepository.deleteById(QueueEntry.idOf(mediaItem))
    }

    @Synchronized
    fun removeById(id: String) {
        queueRepository.deleteById(id)
    }

    /** Returns the number of removed entries. */
    @Synchronized
    fun clear(): Long {
        val entries = queueRepository.count()
        queueRepository.deleteAll()
        return entries
    }

    /** A copy, oldest first. */
    @Synchronized
    fun getQueue(): List<MediaItem> = queueRepository.findAllByOrderBySequenceAsc().map { it.toMediaItem() }

    companion object {
        private val logger by LoggerDelegate()
    }
}
