package dev.kpui.backend.testing

import com.networknt.schema.ExecutionConfig
import com.networknt.schema.Schema
import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.dialect.Dialects
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.dataformat.yaml.YAMLMapper
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** One operation of the contract: a method on a path template such as `/api/v1/devices/{device_id}`. */
public data class ContractOperation(val method: String, val path: String, val operationId: String)

/**
 * `api/openapi.yaml`, loaded once per test JVM (Gradle passes its path as `kpui.contract`), and
 * the checks the tests run against it.
 */
public object Contract {
    private const val DOCUMENT_IRI = "https://kpui.invalid/api/openapi.json"
    private val METHODS = listOf("get", "put", "post", "delete", "patch", "head", "options")

    private val document: JsonNode by lazy {
        val path = System.getProperty("kpui.contract") ?: error("kpui.contract is not set; run the tests through Gradle")
        YAMLMapper().readTree(File(path))
    }

    private val registry: SchemaRegistry by lazy {
        val json = ObjectMapper().writeValueAsString(document)
        SchemaRegistry.withDialect(Dialects.getOpenApi31()) { it.schemas(mapOf(DOCUMENT_IRI to json)) }
    }

    private val schemas = ConcurrentHashMap<String, Schema>()

    /** Every operation the contract describes. */
    public val operations: List<ContractOperation> by lazy {
        document.path("paths").properties().flatMap { (path, item) ->
            METHODS.filter { item.has(it) }.map { method ->
                ContractOperation(method.uppercase(), path, item.path(method).path("operationId").asString())
            }
        }
    }

    /** The operation for a concrete request, or null if the contract has none. */
    public fun operationFor(method: String, requestPath: String): ContractOperation? =
        operations.firstOrNull { it.method == method.uppercase() && matches(it.path, requestPath) }

    /**
     * The problems with a response, empty if it is what the contract says [method] on
     * [requestPath] answers: a documented status, the documented content type, and a body valid
     * against the schema (with `writeOnly` fields such as passwords forbidden).
     */
    public fun problemsWith(method: String, requestPath: String, status: Int, contentType: String?, body: String): List<String> {
        val operation = operationFor(method, requestPath)
            ?: return listOf("$method $requestPath is not in the contract")
        val responses = document.path("paths").path(operation.path).path(operation.method.lowercase()).path("responses")
        val response = (responses.get(status.toString()) ?: responses.get("default"))?.let(::resolve)
            ?: return listOf("${operation.operationId} does not document status $status (body: ${body.take(300)})")
        val content = response.path("content")
        if (content.isMissingNode || content.isEmpty) {
            return if (body.isEmpty()) emptyList() else listOf("${operation.operationId} $status documents no body, got ${body.take(300)}")
        }
        val mediaType = contentType?.substringBefore(';')?.trim()
        val media = content.get(mediaType)
            ?: return listOf("${operation.operationId} $status documents ${content.propertyNames()}, got $mediaType")
        if (mediaType == null || !mediaType.endsWith("json")) return emptyList()
        val schemaRef = media.path("schema").path("\$ref").asString(null)
            ?: return listOf("${operation.operationId} $status: the schema must be a \$ref to a component")
        val instance = try {
            ObjectMapper().readTree(body)
        } catch (e: Exception) {
            return listOf("${operation.operationId} $status: the body is not JSON: ${body.take(300)}")
        }
        return schemaFor(schemaRef).validate(instance) { context ->
            context.executionConfig = ExecutionConfig.builder().formatAssertionsEnabled(true).writeOnly(true).build()
        }.map { "${operation.operationId} $status: ${it.message}" }
    }

    /**
     * The problems of [json] against the component schema [component] (`NotePayload`), empty if
     * it is valid; for checks that the server writes in Kotlin, such as payload schemas.
     */
    public fun problemsWithSchema(component: String, json: String): List<String> =
        schemaFor("#/components/schemas/$component").validate(ObjectMapper().readTree(json)) { context ->
            context.executionConfig = ExecutionConfig.builder().formatAssertionsEnabled(true).build()
        }.map { it.message }

    private fun schemaFor(ref: String): Schema = schemas.getOrPut(ref) {
        registry.getSchema(SchemaLocation.of(DOCUMENT_IRI + ref))
    }

    /** Follows a `$ref` to `#/components/...` within the document. */
    private fun resolve(node: JsonNode): JsonNode {
        val ref = node.path("\$ref").asString(null) ?: return node
        require(ref.startsWith("#/")) { "Only local references are supported: $ref" }
        return resolve(document.at(ref.removePrefix("#")))
    }

    private fun matches(template: String, path: String): Boolean {
        val expected = template.trim('/').split('/')
        val actual = path.substringBefore('?').trim('/').split('/')
        return expected.size == actual.size && expected.zip(actual).all { (e, a) ->
            (e.startsWith("{") && e.endsWith("}") && a.isNotEmpty()) || e == a
        }
    }
}
