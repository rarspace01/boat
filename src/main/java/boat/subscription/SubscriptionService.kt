package boat.subscription

import org.springframework.stereotype.Service

/** The subscriptions to seasons, kept in MongoDB so they survive a restart. */
@Service
class SubscriptionService(private val subscriptionRepository: SubscriptionRepository) {

    /** False if the season is already subscribed to, that subscription stays as it is. */
    @Synchronized
    fun add(subscription: Subscription): Boolean {
        if (subscriptionRepository.existsById(subscription.id)) return false
        subscriptionRepository.save(subscription)
        return true
    }

    /** The result of a check, only if the subscription wasn't removed meanwhile. */
    @Synchronized
    fun update(subscription: Subscription) {
        if (subscriptionRepository.existsById(subscription.id)) subscriptionRepository.save(subscription)
    }

    @Synchronized
    fun get(id: String): Subscription? = subscriptionRepository.findById(id).orElse(null)

    /** False if there was no such subscription. */
    @Synchronized
    fun remove(id: String): Boolean {
        if (!subscriptionRepository.existsById(id)) return false
        subscriptionRepository.deleteById(id)
        return true
    }

    /** Oldest first. */
    @Synchronized
    fun getAll(): List<Subscription> = subscriptionRepository.findAllByOrderByCreatedAtAsc()
}
