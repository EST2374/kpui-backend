package dev.kpui.backend.testing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The validator itself: it must catch what it is there to catch. */
class ContractTest {
    private val json = "application/json"
    private val problemJson = "application/problem+json"

    @Test
    fun aDocumentedResponsePasses() {
        assertEquals(emptyList(), Contract.problemsWith("GET", "/healthz", 200, json, """{"status":"ok"}"""))
    }

    @Test
    fun aBodyAgainstTheSchemaFails() {
        val problems = Contract.problemsWith("GET", "/healthz", 200, json, """{"status":"fine"}""")
        assertTrue(problems.single().contains("getHealth"), problems.toString())
    }

    @Test
    fun anUndocumentedStatusFails() {
        assertTrue(Contract.problemsWith("GET", "/healthz", 500, problemJson, "{}").single().contains("does not document status 500"))
    }

    @Test
    fun anUndocumentedPathFails() {
        assertTrue(Contract.problemsWith("GET", "/nowhere", 404, problemJson, "{}").single().contains("not in the contract"))
    }

    @Test
    fun theWrongContentTypeFails() {
        assertEquals(1, Contract.problemsWith("GET", "/healthz", 200, "text/plain", "ok").size)
    }

    @Test
    fun referencedResponsesAreFollowed() {
        val problem = """{"type":"about:blank","title":"Unauthorized","status":401,"code":"auth.invalid_credentials"}"""
        assertEquals(emptyList(), Contract.problemsWith("POST", "/api/v1/auth/login", 401, problemJson, problem))
        assertTrue(Contract.problemsWith("POST", "/api/v1/auth/login", 401, problemJson, """{"title":"x"}""").isNotEmpty())
    }

    @Test
    fun formatsAreChecked() {
        val device = """{"id":"not-a-uuid","name":"Laptop","platform":"linux","created_at":"2026-12-18T10:00:00Z","last_seen_on":"2026-12-18","current":true}"""
        val problems = Contract.problemsWith("GET", "/api/v1/devices/current", 200, json, device)
        assertTrue(problems.any { "uuid" in it }, problems.toString())
    }

    @Test
    fun pathTemplatesMatchConcretePaths() {
        assertEquals("revokeDevice", assertNotNull(Contract.operationFor("DELETE", "/api/v1/devices/0190f5a0-0000-7000-8000-000000000000")).operationId)
        assertNull(Contract.operationFor("DELETE", "/api/v1/devices"))
        assertEquals("pullChanges", Contract.operationFor("GET", "/api/v1/sync/changes?token=abc")?.operationId)
    }
}
