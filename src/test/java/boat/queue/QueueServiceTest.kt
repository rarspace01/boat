package boat.queue

import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import boat.media.MediaItem
import boat.media.MediaType

internal class QueueServiceTest {

    /** The collection of the repository, so a new service on it is a restart. */
    private val stored = LinkedHashMap<String, QueueEntry>()

    private val repository: QueueRepository = mockk<QueueRepository>().also { repo ->
        every { repo.existsById(any()) } answers { stored.containsKey(firstArg()) }
        every { repo.save(any<QueueEntry>()) } answers { firstArg<QueueEntry>().also { stored[it.id] = it } }
        every { repo.insert(any<Iterable<QueueEntry>>()) } answers { firstArg<Iterable<QueueEntry>>().toList().onEach { stored[it.id] = it } }
        every { repo.deleteById(any()) } answers { stored.remove(firstArg<String>()) }
        every { repo.findAllByOrderBySequenceAsc() } answers { stored.values.sortedBy { it.sequence } }
    }

    private fun queueService() = QueueService(repository)

    @Test
    fun queueSurvivesRestart() {
        val items = (1..50).map { MediaItem("Title $it", year = 2000 + it, type = MediaType.Movie, id = "id$it", originalTitle = "Orig $it") }

        queueService().addAll(items)

        assertThat(queueService().getQueue()).containsExactlyElementsOf(items)
    }

    @Test
    fun addingAgainKeepsPlace() {
        val queueService = queueService()
        queueService.addAll(listOf(MediaItem("A"), MediaItem("B")))
        queueService.add(MediaItem("A"))

        assertThat(queueService.getQueue()).containsExactly(MediaItem("A"), MediaItem("B"))
    }

    @Test
    fun addingAListKeepsWhatIsQueuedAndTakesEachOnce() {
        val queueService = queueService()
        queueService.add(MediaItem("B"))
        queueService.addAll(listOf(MediaItem("A"), MediaItem("B"), MediaItem("A"), MediaItem("C")))
        queueService.add(MediaItem("D"))

        assertThat(queueService.getQueue().map { it.title }).containsExactly("B", "A", "C", "D")
    }

    @Test
    fun sameTitleWithDifferentYearsDoNotCollide() {
        val queueService = queueService()
        val first = MediaItem("Daca", year = 1984)
        val second = MediaItem("Daca", year = 2021)
        queueService.addAll(listOf(first, second))
        assertThat(queueService.getQueue()).containsExactly(first, second)

        queueService.remove(first)
        assertThat(queueService.getQueue()).containsExactly(second)
    }

    @Test
    fun aMovieAndASeriesOfTheSameTitleAndYearDoNotCollide() {
        val queueService = queueService()
        val movie = MediaItem("Daca", year = 2021, type = MediaType.Movie, id = "{tmdb-1}")
        val series = MediaItem("Daca", year = 2021, type = MediaType.Series, id = "{tvdb-2}")
        queueService.addAll(listOf(movie, series))
        assertThat(queueService.getQueue()).containsExactly(movie, series)

        queueService.remove(movie)
        assertThat(queueService.getQueue()).containsExactly(series)
    }

    @Test
    fun aTitleWantedInABetterQualityIsAnEntryOfItsOwnAndSurvivesARestart() {
        val missing = MediaItem("Dobi", type = MediaType.Series, id = "{tvdb-2}", season = 1)
        val better = missing.copy(minimumHeight = 1080)
        queueService().addAll(listOf(missing, better))

        val restarted = queueService().apply { updateIds() }

        assertThat(restarted.getQueue()).containsExactly(missing, better)
        restarted.remove(missing)
        assertThat(restarted.getQueue()).containsExactly(better)
    }

    @Test
    fun entriesWithAnOlderIdGetTheirCurrentIdInTheirPlace() {
        val first = MediaItem("Daca", year = 2021, type = MediaType.Movie, id = "{tmdb-1}")
        val second = MediaItem("Dobi", season = 2, id = "{tvdb-2}")
        val third = MediaItem("Opave")
        stored["Daca (2021)"] = QueueEntry.of(first, 1).copy(id = "Daca (2021)")
        stored["Dobi S02"] = QueueEntry.of(second, 2).copy(id = "Dobi S02")
        stored["Opave"] = QueueEntry.of(third, 3)

        val queueService = queueService().apply { updateIds() }

        assertThat(stored.keys).containsExactlyInAnyOrder("Daca (2021) {tmdb-1}", "Dobi S02 {tvdb-2}", "Opave")
        assertThat(queueService.getQueue()).containsExactly(first, second, third)
        queueService.remove(first)
        assertThat(queueService.getQueue()).containsExactly(second, third)
    }
}
