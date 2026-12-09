package boat

import boat.cli.RenameRunCommand
import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.boot.Banner
import org.springframework.boot.SpringApplication
import org.springframework.boot.WebApplicationType
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.cache.CacheManager
import org.springframework.cache.annotation.EnableCaching
import org.springframework.cache.caffeine.CaffeineCacheManager
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

@SpringBootApplication
@EnableCaching
@ComponentScan("boat", "boat.torrent")
class Application {
    @Bean
    fun caffeineConfig(): Caffeine<*, *> {
        return Caffeine.newBuilder().expireAfterWrite(12, TimeUnit.HOURS)
    }

    @Bean
    fun cacheManager(caffeine: Caffeine<Any, Any>): CacheManager {
        val caffeineCacheManager = CaffeineCacheManager()
        caffeineCacheManager.setCaffeine(caffeine)
        return caffeineCacheManager
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val application = SpringApplication(Application::class.java)
            if (RenameRunCommand.isRequested(args)) {
                configureForRenameRun(application)
                exitProcess(SpringApplication.exit(application.run(*renameRunArgs(args))))
            }
            application.run(*args)
        }

        /**
         * The rename run from the command line ([RenameRunCommand]) may run next to the server: no web server, no
         * scheduled jobs (downloads, uploads) and only the beans it needs, so nothing at startup touches the transfers.
         */
        internal fun configureForRenameRun(application: SpringApplication) {
            application.setWebApplicationType(WebApplicationType.NONE)
            application.setBannerMode(Banner.Mode.OFF)
            application.setLazyInitialization(true)
        }

        // as arguments, they win over application.properties: the log goes to its own file, the console only gets the
        // warnings next to the progress; an argument of the same name given on the command line is kept
        internal fun renameRunArgs(args: Array<String>): Array<String> {
            val settings = mapOf(
                "boat.scheduling.enabled" to "false",
                "logging.file.name" to "boat-rename-run.log",
                "logging.threshold.console" to "WARN",
            ).filterKeys { name -> args.none { it.startsWith("--$name=") } }
            return settings.map { (name, value) -> "--$name=$value" }.toTypedArray() + args
        }
    }
}
