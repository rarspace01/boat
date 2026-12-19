package boat.search

import boat.core.LoggerDelegate
import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.repository.MongoRepository
import org.springframework.stereotype.Service
import java.time.Instant

/**
 * The torrents found to be fakes, by their info hash: a release named like a movie or an episode whose files hold no
 * video (e.g. an exe). The search leaves them out, so neither the queue nor a subscription picks one again.
 */
interface FakeReleases {
    /** Those of the [infoHashes] which are fakes, all lowercase. */
    fun fakesOf(infoHashes: Collection<String>): Set<String>

    /** The torrent of [infoHash] is a fake, [reason] tells why (e.g. the files it has). */
    fun markFake(infoHash: String, name: String, reason: String)

    companion object {
        /** Knows no fakes and keeps none. */
        val NONE: FakeReleases = object : FakeReleases {
            override fun fakesOf(infoHashes: Collection<String>): Set<String> = emptySet()
            override fun markFake(infoHash: String, name: String, reason: String) {}
        }
    }
}

/** A torrent found to be a fake, its id is the lowercase info hash. */
@Document("fake_releases")
data class FakeRelease(
    @Id
    val infoHash: String,
    val name: String,
    val reason: String,
    val foundAt: Instant = Instant.now(),
)

interface FakeReleaseRepository : MongoRepository<FakeRelease, String>

@Service
class StoredFakeReleases(private val repository: FakeReleaseRepository) : FakeReleases {

    override fun fakesOf(infoHashes: Collection<String>): Set<String> {
        if (infoHashes.isEmpty()) return emptySet()
        return repository.findAllById(infoHashes.map { it.lowercase() }.distinct()).map { it.infoHash }.toSet()
    }

    override fun markFake(infoHash: String, name: String, reason: String) {
        log.warn("[{}] {} is a fake: {}", name, infoHash, reason)
        repository.save(FakeRelease(infoHash.lowercase(), name, reason))
    }

    companion object {
        private val log by LoggerDelegate()
    }
}
