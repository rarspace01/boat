package boat.media

import boat.core.BoatSettings
import com.mongodb.client.MongoClients
import org.springframework.data.mongodb.core.MongoTemplate

/** The media cache of the local boat installation (`MONGO_URI`), for the tests which are run by hand. */
internal object LocalMediaCache {
    fun open(): MediaCache {
        val settings = BoatSettings()
        return MediaCache(MediaCache.store(MongoTemplate(MongoClients.create(settings.mongoUri), "boat")), settings = settings)
    }
}
