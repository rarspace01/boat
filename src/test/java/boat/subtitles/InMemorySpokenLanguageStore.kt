package boat.subtitles

internal class InMemorySpokenLanguageStore : SpokenLanguageStore {
    var onSave: (SpokenLanguageRecord) -> Unit = {}
    val records = LinkedHashMap<String, SpokenLanguageRecord>()
    override fun records(): List<SpokenLanguageRecord> = records.values.toList()
    override fun save(record: SpokenLanguageRecord) { records[record.id] = record; onSave(record) }
}
