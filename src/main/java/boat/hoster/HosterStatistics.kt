package boat.hoster

import boat.core.LoggerDelegate
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.MongoOperations
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.core.query.Criteria
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import org.springframework.stereotype.Service

/** What becomes of a torrent at a hoster; [ADDED] once, then at most one of the others. */
enum class HosterEvent(internal val field: String) {
    /** The hoster took it. */
    ADDED("added"),

    /** The hoster has all its files. */
    FINISHED("finished"),

    /** It made no progress for too long, boat gave up on it there. */
    STALLED("stalled"),

    /** The hoster itself gave up on it, e.g. without peers. */
    FAILED("failed"),
}

/**
 * How well each hoster downloads the torrents it didn't have cached (as far as known, AllDebrid doesn't tell). Only
 * sums per hoster, nothing about the single torrents.
 */
interface HosterStatistics {
    /** [takenOver] if another hoster had the torrent before and got nowhere: those are the harder ones, also counted apart. */
    fun count(hoster: String, event: HosterEvent, takenOver: Boolean)

    /** The counts of every hoster which has any, by name. */
    fun all(): List<HosterCounts>

    companion object {
        /** Counts nothing. */
        val NONE: HosterStatistics = object : HosterStatistics {
            override fun count(hoster: String, event: HosterEvent, takenOver: Boolean) {}
            override fun all(): List<HosterCounts> = emptyList()
        }
    }
}

/** The counts of one [hoster] since they are kept; [takenOver] and [takenOverFinished] are part of [added] and [finished]. */
@Document("hoster_statistics")
data class HosterCounts(
    @Id
    val hoster: String,
    val added: Long = 0,
    val finished: Long = 0,
    val stalled: Long = 0,
    val failed: Long = 0,
    val takenOver: Long = 0,
    val takenOverFinished: Long = 0,
)

/** One document per hoster in MongoDB, incremented there, so several instances of boat can count at once. */
@Service
class MongoHosterStatistics(private val mongoOperations: MongoOperations) : HosterStatistics {

    /** A count which can't be saved is only logged, the transfer it is about goes on. */
    override fun count(hoster: String, event: HosterEvent, takenOver: Boolean) {
        val update = Update().inc(event.field, 1L)
        if (takenOver && event == HosterEvent.ADDED) update.inc("takenOver", 1L)
        if (takenOver && event == HosterEvent.FINISHED) update.inc("takenOverFinished", 1L)
        runCatching { mongoOperations.upsert(Query(Criteria.where("_id").`is`(hoster)), update, HosterCounts::class.java) }
            .onFailure { log.warn("could not count {} for {}: {}", event, hoster, it.message) }
    }

    override fun all(): List<HosterCounts> = mongoOperations.findAll(HosterCounts::class.java).sortedBy { it.hoster }

    companion object {
        private val log by LoggerDelegate()
    }
}
