package boat.app

import de.bwaldvogel.mongo.MongoServer
import de.bwaldvogel.mongo.backend.memory.MemoryBackend

/**
 * A MongoDB server in the test JVM (mongo-java-server), so the Spring tests run without Docker or a database. It
 * speaks the wire protocol and covers what boat does; [boat.repositories] are also tested against a real MongoDB.
 */
object InMemoryMongo {
    private val server: MongoServer by lazy {
        // no shutdown hook of its own: it would close the connections while the application still shuts down
        MongoServer(MemoryBackend()).also { it.bind("127.0.0.1", 0) }
    }

    val uri: String get() = "mongodb://127.0.0.1:${server.localAddress.port}"
}
