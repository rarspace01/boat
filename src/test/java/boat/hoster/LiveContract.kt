package boat.hoster

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assumptions.assumeTrue
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Helpers of the live contract tests, which check the real answers of a hoster against what boat reads of them. */
internal object LiveContract {
    private val jsonMapper = JsonMapper.builder().build()

    enum class Type(val matches: (JsonNode) -> Boolean) {
        STRING({ it.isString }), NUMBER({ it.isNumber }), BOOLEAN({ it.isBoolean }), ARRAY({ it.isArray }), OBJECT({ it.isObject }),
    }

    /** Skips the test without a real key: none, or the dummy of the configuration examples. */
    fun assumeRealKey(name: String, key: String?) {
        assumeTrue(!key.isNullOrBlank() && key != "123456", "$name is not set")
    }

    fun read(answer: String, what: String): JsonNode {
        assertThat(answer).`as`("answer of $what").isNotBlank()
        return jsonMapper.readTree(answer)
    }

    /** Each field is there with its type; [nullable] ones may also be null. */
    fun assertFields(node: JsonNode, where: String, fields: Map<String, Type>, nullable: Set<String> = emptySet()) {
        fields.forEach { (field, type) ->
            val value = node.path(field)
            assertThat(value.isMissingNode).`as`("$where: $field is missing in $node").isFalse()
            if (value.isNull && field in nullable) return@forEach
            assertThat(type.matches(value)).`as`("$where: $field is $value, not ${type.name.lowercase()}").isTrue()
        }
    }
}
