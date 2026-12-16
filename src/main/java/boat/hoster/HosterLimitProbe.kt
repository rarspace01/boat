package boat.hoster

import boat.transfer.TransferStatus
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.security.SecureRandom
import java.time.Instant

/**
 * Temporary: finds out how many active transfers a hoster takes, which none of them documents. Adds dummy magnets
 * (random info hashes, which never find a peer and so stay active) one by one until the hoster refuses one or
 * [MAX_DUMMIES] are added, then deletes every dummy again. The sync leaves them alone: a torrent without a transfer
 * is only logged.
 */
@Component
class HosterLimitProbe(
    private val hosters: HosterGateway,
    private val random: SecureRandom = SecureRandom(),
    private val inBackground: (() -> Unit) -> Unit = { work -> Thread.ofVirtual().name("hoster-limit-probe").start(work) },
) {
    sealed interface State {
        data object Idle : State
        data class Running(val hoster: String, val maxDummies: Int, val added: Int, val since: Instant) : State
        data class Done(val result: Result) : State
        data class Failed(val hoster: String, val message: String, val leftOver: List<String>) : State
    }

    data class Result(
        val hoster: String,
        /** Its transfers before the probe, those still downloading. */
        val totalBefore: Int,
        val activeBefore: Int,
        /** The dummies the hoster took, the answer to the one it refused (null if it took all [maxDummies]). */
        val added: Int,
        val maxDummies: Int,
        val refusal: String?,
        /** The remote ids of the dummies whose delete failed, to be removed by hand. */
        val leftOver: List<String>,
        val finishedAt: Instant,
    ) {
        /** The active transfers the hoster took in all, without a refusal only a lower bound. */
        val activeLimit: Int get() = activeBefore + added
    }

    @Volatile
    private var currentState: State = State.Idle

    val state: State get() = currentState

    /** Starts the probe of the hoster named [hosterName] unless one runs, false if it didn't start. */
    @Synchronized
    fun start(hosterName: String, maxDummies: Int): Boolean {
        if (state is State.Running) return false
        val hoster = hosters.multifileHosterList.firstOrNull { it.getName() == hosterName } ?: return false
        val max = maxDummies.coerceIn(1, MAX_DUMMIES)
        currentState = State.Running(hosterName, max, 0, Instant.now())
        inBackground { currentState = probe(hoster, max) }
        return true
    }

    internal fun probe(hoster: MultifileHoster, maxDummies: Int): State {
        val name = hoster.getName()
        val hashes = mutableSetOf<String>()
        val remoteIds = mutableSetOf<String>()
        try {
            val before = hoster.getTransfers()
            val activeBefore = before.count { it.remoteTransferStatus in ACTIVE_STATUSES }
            var refusal: String? = null
            for (n in 1..maxDummies) {
                val hash = randomHash()
                hashes += hash
                val result = hoster.addToDownloadQueue("magnet:?xt=urn:btih:$hash&dn=boat-limit-probe-$n")
                if (result.remoteId == null || result.message.contains("error")) {
                    refusal = result.message.ifBlank { "no answer" }
                    break
                }
                remoteIds += result.remoteId
                currentState = State.Running(name, maxDummies, remoteIds.size, (state as? State.Running)?.since ?: Instant.now())
            }
            val leftOver = deleteDummies(hoster, hashes, remoteIds)
            log.info("{} took {} dummies with {} active transfers before, refused with: {}", name, remoteIds.size, activeBefore, refusal)
            return State.Done(Result(name, before.size, activeBefore, remoteIds.size, maxDummies, refusal, leftOver, Instant.now()))
        } catch (e: Exception) {
            log.error("the limit probe of {} failed", name, e)
            val leftOver = runCatching { deleteDummies(hoster, hashes, remoteIds) }.getOrElse { remoteIds.toList() }
            return State.Failed(name, e.message ?: e.javaClass.simpleName, leftOver)
        }
    }

    /** By remote id or info hash, the remote ids of those still at the hoster afterwards. */
    private fun deleteDummies(hoster: MultifileHoster, hashes: Set<String>, remoteIds: Set<String>): List<String> {
        fun isDummy(transfer: HosterTransfer) = transfer.remoteId in remoteIds || transfer.infoHash?.lowercase() in hashes
        hoster.getTransfers().filter(::isDummy).forEach { runCatching { hoster.delete(it) } }
        hosters.forgetTransfers()
        return hoster.getTransfers().filter(::isDummy).map { it.remoteId }
    }

    private fun randomHash(): String = ByteArray(20).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    companion object {
        private val log = LoggerFactory.getLogger(HosterLimitProbe::class.java)
        const val MAX_DUMMIES = 100
        private val ACTIVE_STATUSES = setOf(
            TransferStatus.ADDED_TO_MULTIHOSTER, TransferStatus.DOWNLOADING_TO_MULTIHOSTER, TransferStatus.UPLOADING_TO_MULTIHOSTER,
        )
    }
}
