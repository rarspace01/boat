package boat.subtitles

internal class InMemorySpokenLanguageStore : SpokenLanguageStore {
    val records = LinkedHashMap<String, SpokenLanguageRecord>()
    override fun records(): List<SpokenLanguageRecord> = records.values.toList()
    override fun save(record: SpokenLanguageRecord) { records[record.id] = record }
}
