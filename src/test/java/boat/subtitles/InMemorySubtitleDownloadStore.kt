package boat.subtitles

/** The [SubtitleDownloadStore] in memory, like MongoDB keeps it: [writes] counts the operations. */
internal class InMemorySubtitleDownloadStore : SubtitleDownloadStore {
    val records = LinkedHashMap<String, SubtitleDownloadRecord>()
    var state: SubtitleDownloadState? = null
    var writes = 0
    var failing = false

    private fun write() {
        if (failing) error("MongoDB is down")
        writes++
    }

    override fun records(): List<SubtitleDownloadRecord> = records.values.toList()
    override fun state(): SubtitleDownloadState? = state

    override fun insert(records: List<SubtitleDownloadRecord>) {
        write()
        records.forEach { require(this.records.putIfAbsent(it.id, it) == null) { "duplicate key ${it.id}" } }
    }

    override fun save(record: SubtitleDownloadRecord) { write(); records[record.id] = record }
    override fun delete(ids: Collection<String>) { write(); ids.forEach { records.remove(it) } }
    override fun save(state: SubtitleDownloadState) { write(); this.state = state }
}
