package boat.transfer

import org.springframework.data.mongodb.repository.MongoRepository

interface TransferRepository : MongoRepository<Transfer, String>
