package boat.multifileHoster

import boat.utilities.HttpHelper
import boat.utilities.PropertiesHelper
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * The multifilehosters, [MultifileHosterService] gets all of them: Premiumize, and AllDebrid if `ALLDEBRID_APIKEY` is
 * set. A transfer the user adds goes to the hoster with the lowest [MultifileHoster.getPrio] among those with traffic
 * left, so AllDebrid (prio 2) only gets those when Premiumize runs out; without a subscription it has no traffic and
 * gets none.
 */
@Configuration
class HosterConfiguration {

    @Bean
    fun premiumize(httpHelper: HttpHelper): MultifileHoster = Premiumize(httpHelper)

    @Bean
    @Conditional(AlldebridKeyIsSet::class)
    fun alldebrid(httpHelper: HttpHelper): MultifileHoster = Alldebrid(httpHelper)

    /** The key is a setting of boat.cfg or the environment, which Spring's own conditions don't read. */
    class AlldebridKeyIsSet internal constructor(private val lookup: (String) -> String?) : Condition {
        constructor() : this(PropertiesHelper::getProperty)

        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean =
            !lookup("ALLDEBRID_APIKEY").isNullOrBlank()
    }
}
