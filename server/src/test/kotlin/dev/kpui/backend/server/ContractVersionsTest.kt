package dev.kpui.backend.server

import dev.kpui.backend.core.Problem
import dev.kpui.backend.testing.Contract
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Apps and servers of different age: who is served, who is refused, and what stays open. */
class ContractVersionsTest {
    private val oldest = ContractVersion(0, 15, 0)

    private suspend fun HttpClient.ask(method: String, path: String, contract: String?): HttpResponse = request(path) {
        this.method = HttpMethod.parse(method)
        if (contract != null) header(ContractVersion.HEADER, contract)
    }

    @Test
    fun theServerServesTheContractInItsRepository() {
        val written = File(System.getProperty("kpui.contract")).useLines { lines -> lines.first { it.startsWith("  version: ") } }
        assertEquals(written.substringAfter(": ").trim(), ContractVersion.CURRENT.toString())
        assertTrue(ContractVersion.OLDEST <= ContractVersion.CURRENT)
    }

    @Test
    fun versionsCompareAsNumbers() {
        assertTrue(ContractVersion.parse("0.9.0")!! < ContractVersion.parse("0.10.0")!!)
        assertTrue(ContractVersion.parse("1.0.0")!! > ContractVersion.parse("0.99.9")!!)
        for (text in listOf("", "1", "1.2", "1.2.3.4", "1.2.x", "-1.0.0", "99999999999.0.0")) assertNull(ContractVersion.parse(text), text)
    }

    @Test
    fun everyAnswerNamesTheServersContract() = serverTest {
        for (path in listOf("/healthz", "/api/v1/account", "/api/v1/nowhere")) {
            assertEquals(ContractVersion.CURRENT.toString(), plainClient.get(path).headers[ContractVersion.HEADER], path)
        }
    }

    @Test
    fun anAppThatIsTooOldIsToldSo() = serverTest(oldestContract = oldest) {
        val response = client.ask("GET", "/api/v1/sync/changes", "0.14.9")
        assertEquals(426, response.status.value)
        val problem = KpuiJson.decodeFromString(Problem.serializer(), response.bodyAsText())
        assertEquals(CLIENT_OUTDATED, problem.code)
        assertEquals("0.15.0", problem.oldestContract)
        assertEquals(ContractVersion.CURRENT.toString(), response.headers[ContractVersion.HEADER])
    }

    @Test
    fun everyoneElseIsServed() = serverTest(oldestContract = oldest) {
        // The oldest one taken, one newer than the server, none, and what is no version.
        for (contract in listOf("0.15.0", "7.0.0", null, "newest")) {
            assertEquals(HttpStatusCode.Unauthorized, client.ask("GET", "/api/v1/sync/changes", contract).status, "$contract")
        }
    }

    @Test
    fun whatStaysOpenToEveryAppIsWhatTheContractSays() = serverTest(oldestContract = oldest) {
        val open = setOf(
            "getAccount", "deleteAccount", "exportAccount", "refreshSession", "logout", "sendFeedback", "allowFeedbackFromPages",
            "listDevices", "getCurrentDevice", "revokeDevice",
        )
        // The client fails on a 426 that the contract does not document for the operation.
        for (operation in Contract.operations.filter { it.path.startsWith("/api/") }) {
            val path = operation.path.replace(Regex("\\{[^}]+}"), "0192f0c1-2b3c-7d4e-8f50-123456789abc")
            val status = (if (operation.operationId in open) plainClient else client).ask(operation.method, path, "0.1.0").status.value
            if (operation.operationId in open) assertNotEquals(426, status, operation.operationId)
            else assertEquals(426, status, operation.operationId)
        }
        assertEquals(emptySet(), open - Contract.operations.map { it.operationId }.toSet())
    }
}
