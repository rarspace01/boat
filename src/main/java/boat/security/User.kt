package boat.security

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.mapping.Document
import java.time.Instant

@Document(collection = "user")
data class User(
    @Id
    var id: String? = null,
    val username: String,
    var password: String,
    val roles: List<String> = listOf("USER"),
    // null until the first login after this field was introduced
    val lastLogin: Instant? = null
) {
    companion object {
        /**
         * The role of the users of the transcription clients: they may only use the transcription api of boat (and read
         * the library over webdav, which has all users), none of the pages.
         */
        const val TRANSCRIBER_ROLE = "TRANSCRIBER"
    }
}
