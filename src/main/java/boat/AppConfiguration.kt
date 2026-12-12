package boat

import boat.config.BoatSettings
import boat.utilities.Workers
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.mongodb.MongoDatabaseFactory
import org.springframework.data.mongodb.core.SimpleMongoClientDatabaseFactory
import org.springframework.scheduling.annotation.SchedulingConfigurer
import org.springframework.scheduling.config.ScheduledTaskRegistrar
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService

@Configuration
class AppConfiguration : SchedulingConfigurer {

    @Bean
    fun mongoClient(settings: BoatSettings): MongoClient = MongoClients.create(settings.mongoUri)

    @Bean
    fun mongoDatabaseFactory(mongoClient: MongoClient): MongoDatabaseFactory = SimpleMongoClientDatabaseFactory(mongoClient, "boat")

    override fun configureTasks(taskRegistrar: ScheduledTaskRegistrar) {
        taskRegistrar.setScheduler(scheduler())
    }

    /** Starts the jobs, the `@Async` ones run on [taskExecutor]. */
    @Bean(destroyMethod = "shutdown")
    fun scheduler(): ScheduledExecutorService = Executors.newScheduledThreadPool(SCHEDULER_THREADS)

    /**
     * The `@Async` jobs, each on a (virtual) thread of its own: an upload takes hours and must not hold up the other
     * jobs. A job which must not overlap with its own last run checks that itself ([DownloadMonitor]).
     */
    @Bean(name = ["taskExecutor"], destroyMethod = "shutdown")
    fun taskExecutor(): ExecutorService = Executors.newVirtualThreadPerTaskExecutor()

    /** The executors of the fan-out inside a step, with their limits (docs/adr/0001-concurrency.md, rule 4). */
    @Bean(destroyMethod = "close")
    fun workers(): Workers = Workers()

    private companion object {
        const val SCHEDULER_THREADS = 2
    }
}