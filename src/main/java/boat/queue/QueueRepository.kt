package boat.queue

import org.springframework.data.mongodb.repository.MongoRepository

interface QueueRepository : MongoRepository<QueueEntry, String> {
    fun findAllByOrderBySequenceAsc(): List<QueueEntry>
}
