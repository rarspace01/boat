package boat.hoster

import boat.core.HttpHelper
import boat.core.BoatSettings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Condition
import org.springframework.context.annotation.ConditionContext
import org.springframework.context.annotation.Conditional
import org.springframework.context.annotation.Configuration
import org.springframework.core.type.AnnotatedTypeMetadata

/**
 * The multifilehosters, [HosterGateway] gets all of them: Premiumize, AllDebrid if `ALLDEBRID_APIKEY` is set and
 * TorBox if `TORBOX_APIKEY` is set. A transfer the user adds goes to the hoster with the lowest
 * [MultifileHoster.getPrio] among those with traffic left, so AllDebrid (prio 2) only gets those when Premiumize runs
 * out, and TorBox (prio 3) when both do; without a subscription a hoster has no traffic and gets none. A torrent one of
 * them has cached goes to it ([HosterGateway.cachedHosterWithTrafficFor]).
 */
@Configuration
class HosterConfiguration {

    @Bean
    fun premiumize(httpHelper: HttpHelper, settings: BoatSettings): MultifileHoster = Premiumize(httpHelper, settings)

    @Bean
    @Conditional(AlldebridKeyIsSet::class)
    fun alldebrid(httpHelper: HttpHelper, settings: BoatSettings): MultifileHoster = Alldebrid(httpHelper, { settings.alldebridApiKey })

    @Bean
    @Conditional(TorboxKeyIsSet::class)
    fun torbox(httpHelper: HttpHelper, settings: BoatSettings): MultifileHoster = Torbox(httpHelper, { settings.torboxApiKey })

    /**
     * The key is a setting of boat.cfg or the environment, which Spring's own conditions don't read. The condition is
     * checked before the beans exist, so it reads the settings itself.
     */
    class AlldebridKeyIsSet internal constructor(private val settings: BoatSettings) : Condition {
        constructor() : this(BoatSettings())

        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean = settings.alldebridApiKey != null
    }

    /** Like [AlldebridKeyIsSet] for `TORBOX_APIKEY`. */
    class TorboxKeyIsSet internal constructor(private val settings: BoatSettings) : Condition {
        constructor() : this(BoatSettings())

        override fun matches(context: ConditionContext, metadata: AnnotatedTypeMetadata): Boolean = settings.torboxApiKey != null
    }
}
