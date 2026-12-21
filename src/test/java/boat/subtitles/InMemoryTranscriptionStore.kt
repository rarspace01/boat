package boat.subtitles

/** The [TranscriptionStore] in memory, like MongoDB keeps it: [writes] counts the operations. */
internal class InMemoryTranscriptionStore : TranscriptionStore {
    val records = LinkedHashMap<String, TranscriptionRecord>()
    var writes = 0
    var failing = false

    private fun write() {
        if (failing) error("MongoDB is down")
        writes++
    }

    override fun records(): List<TranscriptionRecord> = records.values.toList()

    override fun insert(records: List<TranscriptionRecord>) {
        if (records.isEmpty()) return
        write()
        records.forEach { require(this.records.putIfAbsent(it.id, it) == null) { "duplicate key ${it.id}" } }
    }

    override fun save(record: TranscriptionRecord) { write(); records[record.id] = record }
    override fun delete(ids: Collection<String>) { if (ids.isEmpty()) return; write(); ids.forEach { records.remove(it) } }
}
