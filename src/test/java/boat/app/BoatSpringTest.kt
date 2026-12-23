package boat.app

import boat.hoster.HosterGateway
import boat.library.RcloneClient
import boat.library.CloudFileService
import boat.core.HttpHelper
import boat.library.RcloneUploader
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.data.mongodb.core.MongoTemplate
import org.springframework.test.context.bean.override.convention.TestBean
import java.io.File
import java.nio.file.Files

/**
 * The whole application on a random port, offline: MongoDB in the JVM ([InMemoryMongo]), the internet replaced by
 * [FakeWeb] and rclone by [FakeRclone]. The subclasses share one application context, each test starts with an empty
 * database, no routes and an empty drive.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // not into the project folder
    properties = ["logging.file.name=build/spring-tests.log"],
)
abstract class BoatSpringTest {

    @TestBean
    lateinit var mongoClient: MongoClient

    @TestBean
    lateinit var httpHelper: HttpHelper

    @TestBean
    lateinit var rcloneUploader: RcloneUploader

    @TestBean
    lateinit var cloudFileService: CloudFileService

    @Autowired
    lateinit var mongoTemplate: MongoTemplate

    @Autowired
    lateinit var hosterGateway: HosterGateway

    @LocalServerPort
    var port: Int = 0

    val web: FakeWeb get() = Companion.web
    val rclone: FakeRclone get() = Companion.rclone

    @BeforeEach
    fun startEmpty() {
        mongoTemplate.collectionNames.forEach { mongoTemplate.dropCollection(it) }
        web.reset()
        rclone.clear()
        // the application is shared: without this a test waits for the traffic (none) the one before it was told
        hosterGateway.forgetRemainingTraffic()
        hosterGateway.forgetTransfers()
    }

    companion object {
        private val dir: File = Files.createTempDirectory("boat-spring-test").toFile().also { dir ->
            Runtime.getRuntime().addShutdownHook(Thread { dir.deleteRecursively() })
        }
        val web = FakeWeb()
        val rclone = FakeRclone(File(dir, "drive").apply { mkdirs() }, dir)

        @JvmStatic
        fun mongoClient(): MongoClient = MongoClients.create(InMemoryMongo.uri)

        @JvmStatic
        fun httpHelper(): HttpHelper = web

        @JvmStatic
        fun rcloneUploader(): RcloneUploader = RcloneUploader("1s", RcloneClient(rclone.path))

        @JvmStatic
        fun cloudFileService(): CloudFileService = CloudFileService(RcloneClient(rclone.path))
    }
}
