package boat.hoster

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Checks that what [Torbox] sends and reads is in TorBox's OpenAPI spec, with the type it reads it as. The spec is a
 * copy in the test resources, trimmed to the endpoints boat uses; refresh it as `scripts/trim-torbox-openapi.py` says.
 * A field TorBox renames or changes then fails here instead of breaking the downloads quietly.
 */
internal class TorboxContractTest {

    private val spec: JsonNode = JsonMapper.builder().build().readTree(javaClass.getResourceAsStream("/torbox-openapi.json"))

    private fun operation(method: String, path: String): JsonNode {
        val operation = spec.path("paths").path(path).path(method)
        assertThat(operation.isMissingNode).`as`("$method $path").isFalse()
        return operation
    }

    private fun resolve(node: JsonNode): JsonNode {
        val ref = node.path("\$ref").asString()
        return if (ref.startsWith("#/components/schemas/")) resolve(spec.path("components").path("schemas").path(ref.substringAfterLast('/'))) else node
    }

    /** The schema itself and, for `anyOf`/`oneOf`, each of its alternatives. */
    private fun alternatives(node: JsonNode): List<JsonNode> {
        val resolved = resolve(node)
        return listOf(resolved) + listOf("anyOf", "oneOf").flatMap { key -> resolved.path(key).toList().flatMap { alternatives(it) } }
    }

    /** The schemas at [path] below [schema], `[]` steps into the items of an array; empty if it isn't there. */
    private fun schemasAt(schema: JsonNode, path: String): List<JsonNode> =
        path.split('.').fold(listOf(schema)) { nodes, step ->
            nodes.flatMap { alternatives(it) }.mapNotNull { node ->
                (if (step == "[]") node.path("items") else node.path("properties").path(step)).takeIf { !it.isMissingNode }
            }
        }

    private fun typesAt(schema: JsonNode, path: String): Set<String> =
        schemasAt(schema, path).flatMap { alternatives(it) }.flatMap { node -> typeNames(node.path("type")) }.toSet()

    private fun typeNames(type: JsonNode): List<String> =
        if (type.isArray) type.toList().map { it.asString() } else listOfNotNull(type.asString().takeIf { it.isNotEmpty() })

    private fun response(method: String, path: String): JsonNode =
        operation(method, path).path("responses").path("200").path("content").path("application/json").path("schema")

    private fun assertField(schema: JsonNode, field: String, type: String, where: String) {
        assertThat(schemasAt(schema, field)).`as`("$where: $field").isNotEmpty()
        assertThat(typesAt(schema, field)).`as`("$where: type of $field").contains(type)
    }

    private fun assertParameters(method: String, path: String, vararg names: String) {
        val parameters = operation(method, path).path("parameters").toList().map { it.path("name").asString() }
        assertThat(parameters).`as`("parameters of $method $path").contains(*names)
    }

    @Test
    fun everyAnswerHasTheEnvelopeTorboxReads() {
        listOf(
            "post" to "/v1/api/torrents/createtorrent", "get" to "/v1/api/torrents/mylist", "get" to "/v1/api/torrents/requestdl",
            "post" to "/v1/api/torrents/controltorrent", "get" to "/v1/api/torrents/checkcached", "get" to "/v1/api/user/me",
            "get" to "/v1/api/user/stats",
        ).forEach { (method, path) ->
            val schema = response(method, path)
            assertField(schema, "success", "boolean", path)
            assertField(schema, "error", "string", path)
            assertField(schema, "detail", "string", path)
        }
    }

    @Test
    fun theMagnetIsAddedAsMultipartForm() {
        val body = operation("post", "/v1/api/torrents/createtorrent").path("requestBody").path("content").path("multipart/form-data").path("schema")
        assertField(body, "magnet", "string", "createtorrent body")

        val answer = response("post", "/v1/api/torrents/createtorrent")
        assertField(answer, "data.torrent_id", "integer", "createtorrent")
        assertField(answer, "data.queued_id", "integer", "createtorrent")
    }

    @Test
    fun theListHasTheFieldsOfATransfer() {
        assertParameters("get", "/v1/api/torrents/mylist", "bypass_cache", "files", "id")
        val answer = response("get", "/v1/api/torrents/mylist")
        mapOf(
            "id" to "integer", "hash" to "string", "name" to "string", "size" to "integer", "download_state" to "string",
            "progress" to "number", "download_speed" to "number", "eta" to "number",
            "download_finished" to "boolean", "download_present" to "boolean",
            "files.[].id" to "integer", "files.[].name" to "string", "files.[].size" to "integer",
        ).forEach { (field, type) ->
            // a list, asked for by id a single torrent
            assertField(answer, "data.[].$field", type, "mylist")
            assertField(answer, "data.$field", type, "mylist by id")
        }
    }

    @Test
    fun theDownloadLinkTakesTheKeyAsToken() {
        assertParameters("get", "/v1/api/torrents/requestdl", "token", "torrent_id", "file_id", "redirect")
        assertField(response("get", "/v1/api/torrents/requestdl"), "data", "string", "requestdl")
    }

    @Test
    fun theDeleteIsAControlOperation() {
        val body = operation("post", "/v1/api/torrents/controltorrent").path("requestBody").path("content").path("application/json").path("schema")
        assertField(body, "torrent_id", "integer", "controltorrent body")
        assertField(body, "operation", "string", "controltorrent body")
    }

    @Test
    fun theCacheCheckTakesTheHashesAndAFormat() {
        assertParameters("get", "/v1/api/torrents/checkcached", "hash", "format")
        assertThat(schemasAt(response("get", "/v1/api/torrents/checkcached"), "data")).isNotEmpty()
    }

    @Test
    fun theUserHasItsPlanAndExtraSlots() {
        val answer = response("get", "/v1/api/user/me")
        assertField(answer, "data.plan", "integer", "user/me")
        assertField(answer, "data.additional_concurrent_slots", "integer", "user/me")
    }

    @Test
    fun theStatisticsHaveTheDownloadedBytesByTime() {
        assertParameters("get", "/v1/api/user/stats", "general", "bandwidth", "bandwidth_grouping")
        val answer = response("get", "/v1/api/user/stats")
        assertField(answer, "data.bandwidth.[].date", "string", "user/stats")
        assertField(answer, "data.bandwidth.[].bytes_downloaded", "integer", "user/stats")
    }

    @Test
    fun theUsedUpDailyBandwidthNamesItsLimit() {
        val example = operation("get", "/v1/api/torrents/requestdl").path("responses").path("429").path("content").path("application/json")
            .path("examples").path("Fail DAILY_BANDWIDTH_LIMIT_EXCEEDED").path("value")
        assertThat(example.path("error").asString()).isEqualTo("DAILY_BANDWIDTH_LIMIT_EXCEEDED")
        assertThat(example.path("data").path("daily_bandwidth_limit").asLong()).isEqualTo(Torbox.DEFAULT_DAILY_LIMIT_BYTES)
        assertThat(example.path("data").path("daily_bandwidth_usage").isNumber).isTrue()
    }
}
