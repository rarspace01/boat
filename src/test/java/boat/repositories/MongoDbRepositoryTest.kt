package boat.repositories

import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.mongodb.MongoDBContainer

/**
 * [RepositoryContractTest] against a real MongoDB (8.0) in a container. Needs Docker, without
 * it the tests are skipped (the GitHub runners have it).
 */
@Testcontainers(disabledWithoutDocker = true)
internal class MongoDbRepositoryTest : RepositoryContractTest() {
    override fun client(): MongoClient = client

    private companion object {
        // one container for all tests of the class, Testcontainers stops it with the JVM
        val client: MongoClient by lazy {
            val mongo = MongoDBContainer("mongo:8.0").apply { start() }
            MongoClients.create(mongo.connectionString)
        }
    }
}
