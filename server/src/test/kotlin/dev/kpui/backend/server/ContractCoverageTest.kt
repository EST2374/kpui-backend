package dev.kpui.backend.server

import dev.kpui.backend.pim.DAV_PATH
import dev.kpui.backend.testing.Contract
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The server and the contract describe the same routes: every served route is in the contract,
 * and every operation of the contract is served or listed in `api/not-implemented.txt`. CardDAV
 * is left out: its routes are RFC 6352's, with methods that OpenAPI cannot describe.
 */
class ContractCoverageTest {
    private val notImplemented: Set<String> by lazy {
        File(System.getProperty("kpui.notImplemented")).readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    private fun served(): List<ServedRoute> {
        lateinit var routes: List<ServedRoute>
        serverTest {
            builder.application { routes = servedRoutes().filterNot { it.path.startsWith(DAV_PATH) } }
            builder.startApplication()
        }
        return routes
    }

    @Test
    fun theServerAndTheContractAgree() {
        val served = served()
        assertTrue(served.isNotEmpty())

        val undocumented = served.filter { route -> Contract.operations.none { it.method == route.method && it.path == route.path } }
        assertEquals(emptyList(), undocumented, "Served but not in api/openapi.yaml: write the contract first")

        val servedIds = Contract.operations.filter { op -> served.any { it.method == op.method && it.path == op.path } }.map { it.operationId }.toSet()
        val missing = Contract.operations.map { it.operationId }.filter { it !in servedIds && it !in notImplemented }
        assertEquals(emptyList(), missing, "In the contract but neither served nor in api/not-implemented.txt")

        val stale = notImplemented.filter { it in servedIds }
        assertEquals(emptyList(), stale, "Served now: remove these from api/not-implemented.txt")

        val unknown = notImplemented.filter { id -> Contract.operations.none { it.operationId == id } }
        assertEquals(emptyList(), unknown, "Listed in api/not-implemented.txt but not in the contract")
    }
}
