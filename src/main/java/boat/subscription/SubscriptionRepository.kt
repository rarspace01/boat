package boat.subscription

import org.springframework.data.mongodb.repository.MongoRepository

interface SubscriptionRepository : MongoRepository<Subscription, String> {
    fun findAllByOrderByCreatedAtAsc(): List<Subscription>
}
