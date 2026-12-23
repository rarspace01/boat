package boat.core

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal class StoredCacheTest {

    data class Value(val text: String)

    private val store = InMemoryCacheStore<Value>()

    private fun cache(file: File? = null, saveEvery: Int = 100) =
        StoredCache("test cache", store, saveEvery, file?.let { LegacyCacheFile.versioned(it, "entries", 1, Value::class.java) })

    private fun legacyFile(base: File, content: String = """{"version":1,"entries":{"a":{"text":"old"},"b":{"text":"old"}}}""") =
        File(base, "cache.json").apply { writeText(content) }

    @Test
    fun `should write the changes together`() {
        val cache = cache(saveEvery = 3)
        cache.put("a", Value("1"))
        cache.put("b", Value("1"))
        assertThat(store.writes).isZero()
        cache.put("c", Value("1"))
        assertThat(store.entries.keys).containsExactlyInAnyOrder("a", "b", "c")

        cache.remove("a")
        cache.removeIf { it == "b" }
        cache.save()
        cache.save()
        assertThat(store.entries.keys).containsExactly("c")
        assertThat(store.writes).isEqualTo(2)
    }

    @Test
    fun `should write what could not be written the next time, without trying at every entry`() {
        val cache = cache(saveEvery = 2)
        cache.size
        store.isFailing = true
        cache.put("a", Value("1"))
        cache.put("b", Value("1"))
        store.isFailing = false
        cache.put("c", Value("1"))
        assertThat(store.writes).isZero()
        cache.save()
        assertThat(store.entries.keys).containsExactlyInAnyOrder("a", "b", "c")
    }

    @Test
    fun `should clear the store, also after it could not be reached`() {
        store.entries["a"] = Value("1")
        val cache = cache()
        store.isFailing = false
        assertThat(cache.all()).hasSize(1)
        store.isFailing = true
        assertThat(cache.clear()).isEqualTo(1)
        assertThat(cache.size).isZero()
        store.isFailing = false
        cache.save()
        assertThat(store.entries).isEmpty()

        cache.put("b", Value("1"))
        cache.save()
        assertThat(cache.clear()).isEqualTo(1)
        assertThat(store.entries).isEmpty()
    }

    @Test
    fun `should not take a store which can't be read for an empty one`() {
        store.entries["a"] = Value("1")
        val cache = cache()
        store.isFailing = true
        assertThatThrownBy { cache["a"] }.hasMessage("MongoDB is down")
        store.isFailing = false
        assertThat(cache["a"]).isEqualTo(Value("1"))
    }

    @Test
    fun `should take the old file over once and keep what is newer in the store`(@TempDir base: File) {
        store.entries["a"] = Value("new")
        val file = legacyFile(base)

        assertThat(cache(file)["a"]).isEqualTo(Value("new"))

        assertThat(store.entries).isEqualTo(mapOf("a" to Value("new"), "b" to Value("old")))
        assertThat(file).doesNotExist()
        assertThat(File(base, "cache.json.migrated")).exists()
    }

    @Test
    fun `should keep the old file until its entries are in the store`(@TempDir base: File) {
        val file = legacyFile(base)
        val failing = object : CacheStore<Value> by store {
            override fun write(changed: Map<String, Value>, removed: Collection<String>) = error("MongoDB is down")
        }
        val cache = StoredCache("test cache", failing, 100, LegacyCacheFile.versioned(file, "entries", 1, Value::class.java))
        assertThat(cache["a"]).isEqualTo(Value("old"))
        assertThat(file).exists()

        assertThat(cache(file)["b"]).isEqualTo(Value("old"))
        assertThat(file).doesNotExist()
        assertThat(store.entries).hasSize(2)
    }

    @Test
    fun `should start empty and leave the file when it is broken`(@TempDir base: File) {
        val file = legacyFile(base, "{broken")
        assertThat(cache(file)["a"]).isNull()
        assertThat(file).exists()
    }
}
