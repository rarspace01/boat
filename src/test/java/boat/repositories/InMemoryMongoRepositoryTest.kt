package boat.repositories

import boat.app.InMemoryMongo
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients

/** [RepositoryContractTest] against the MongoDB server in the JVM which the Spring tests use. */
internal class InMemoryMongoRepositoryTest : RepositoryContractTest() {
    override fun client(): MongoClient = client

    private companion object {
        val client: MongoClient by lazy { MongoClients.create(InMemoryMongo.uri) }
    }
}
