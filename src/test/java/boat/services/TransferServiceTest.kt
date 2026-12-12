package boat.services

import boat.model.Transfer
import boat.repositories.TransferRepository
import com.mongodb.client.result.UpdateResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.data.mongodb.core.MongoOperations
import org.springframework.data.mongodb.core.query.Query
import org.springframework.data.mongodb.core.query.Update
import java.util.Optional

internal class TransferServiceTest {

    private val repository: TransferRepository = mockk()
    private val mongoOperations: MongoOperations = mockk()
    private val service = TransferService(repository, mongoOperations)

    @Test
    fun shouldFindATransferById() {
        val transfer = Transfer(id = "abc", hosterName = "Daca")
        every { repository.findById("abc") } returns Optional.of(transfer)
        every { repository.findById("missing") } returns Optional.empty()

        assertThat(service.getById("abc")).isSameAs(transfer)
        assertThat(service.getById("missing")).isNull()
    }

    @Test
    fun shouldGiveTheOlderTransfersAVersionSoTheyAreNotInsertedAgain() {
        val query = io.mockk.slot<Query>()
        val update = io.mockk.slot<Update>()
        every { mongoOperations.updateMulti(capture(query), capture(update), Transfer::class.java) } returns UpdateResult.acknowledged(2, 2, null)

        service.addVersionToOlderTransfers()

        assertThat(query.captured.queryObject.toJson()).contains("\"version\"").contains("\"\$exists\": false")
        assertThat(update.captured.updateObject.toJson()).contains("\"version\": 0")
    }

    @Test
    fun shouldKeepTheVersionOfTheSavedTransfer() {
        val transfer = Transfer(id = "abc", hosterName = "Daca", version = 3)
        every { repository.save(transfer) } returns transfer.copy(version = 4)

        service.save(transfer)

        assertThat(transfer.version).isEqualTo(4)
        verify(exactly = 1) { repository.save(transfer) }
    }
}
