package boat.savings

import org.springframework.data.annotation.Id
import org.springframework.data.mongodb.core.mapping.Document
import org.springframework.data.mongodb.repository.MongoRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * What the search for smaller versions found for a movie or a season ([LibraryEntry.id]). It counts while the files have
 * the same size ([sizeBytes]) and the options are the same ([optionsKey]). Without [suggestions] nothing was found, or it
 * wasn't searched as too little could be saved.
 */
@Document("smaller_versions")
data class SavingsRecord(
    @Id val id: String,
    val mediaId: String,
    val title: String,
    val year: Int?,
    val season: Int?,
    /** The folder of the files, below the library root. */
    val folder: String,
    val sizeBytes: Long,
    /** What the library has, for the page. */
    val current: String,
    val optionsKey: String,
    val minimumHeight: Int,
    val suggestions: List<Suggestion> = emptyList(),
    /** [Suggestion.key] of those which were downloaded. */
    val requested: List<String> = emptyList(),
    val checkedAt: Instant = Instant.now(),
    /** Hidden by the user: it isn't listed or searched any more until it is shown again. */
    val hidden: Boolean = false,
) {
    /** What the best of the [openSuggestions] save: the best pack, or of each episode the best release. */
    val savedBytes: Long
        get() {
            val open = openSuggestions()
            return if (open.any { it.isPack }) open.maxOf { it.savedBytes } else open.groupBy { it.episodes }.values.sumOf { of -> of.maxOf { it.savedBytes } }
        }

    /** The suggestions still to decide: not downloaded, and nothing downloaded replaces the same movie or one of the same episodes. */
    fun openSuggestions(): List<Suggestion> {
        val downloaded = suggestions.filter { it.key in requested }
        return suggestions.filter { suggestion ->
            downloaded.none { it.key == suggestion.key || it.episodes == suggestion.episodes || it.episodes.any { episode -> episode in suggestion.episodes } }
        }
    }

    /** Whether a season has no pack, only releases of its episodes. */
    fun hasOnlyEpisodes(): Boolean = season != null && suggestions.none { it.isPack }
}

/** The options of the last run, there is only one. */
@Document("smaller_versions_options")
data class LastSavingsOptions(val options: SavingsOptions, @Id val id: String = ID) {
    companion object {
        const val ID = "last"
    }
}

interface SavingsStore {
    fun all(): List<SavingsRecord>
    fun find(id: String): SavingsRecord?
    fun save(record: SavingsRecord)
    fun delete(ids: Collection<String>)

    /** The options of the last run, null before the first one. */
    fun lastOptions(): SavingsOptions?
    fun saveLastOptions(options: SavingsOptions)
}

interface SavingsRepository : MongoRepository<SavingsRecord, String>

interface LastSavingsOptionsRepository : MongoRepository<LastSavingsOptions, String>

@Component
class MongoSavingsStore(private val repository: SavingsRepository, private val optionsRepository: LastSavingsOptionsRepository) : SavingsStore {
    override fun all(): List<SavingsRecord> = repository.findAll()
    override fun find(id: String): SavingsRecord? = repository.findById(id).orElse(null)
    override fun save(record: SavingsRecord) {
        repository.save(record)
    }

    override fun delete(ids: Collection<String>) = repository.deleteAllById(ids)
    override fun lastOptions(): SavingsOptions? = optionsRepository.findById(LastSavingsOptions.ID).orElse(null)?.options
    override fun saveLastOptions(options: SavingsOptions) {
        optionsRepository.save(LastSavingsOptions(options))
    }
}
