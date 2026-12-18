package dev.kpui.backend.server

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HealthTest {
    @Test
    fun healthzAnswersOk() = serverTest {
        val response = client.get("/healthz")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("""{"status":"ok"}""", response.bodyAsText())
    }

    @Test
    fun readyzIsOkWhileTheDatabaseAnswers() = serverTest {
        assertEquals(HttpStatusCode.OK, client.get("/readyz").status)
    }

    @Test
    fun readyzIsUnavailableWithoutTheDatabase() = serverTest {
        db.close()
        val response = client.get("/readyz")
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertEquals("""{"status":"unavailable"}""", response.bodyAsText())
    }

    @Test
    fun everyResponseNamesItsRequest() = serverTest {
        val id = assertNotNull(client.get("/healthz").headers[HttpHeaders.XRequestId])
        assertTrue(Regex("[0-9a-f]{24}").matches(id), id)
        assertNotEquals(id, client.get("/healthz").headers[HttpHeaders.XRequestId])
    }

    @Test
    fun aWellFormedRequestIdIsKept() = serverTest {
        val response = client.get("/healthz") { header(HttpHeaders.XRequestId, "proxy-1234-abcd") }
        assertEquals("proxy-1234-abcd", response.headers[HttpHeaders.XRequestId])
    }

    @Test
    fun anyOtherRequestIdIsReplaced() = serverTest {
        val response = client.get("/healthz") { header(HttpHeaders.XRequestId, "x\" injected=1") }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(Regex("[0-9a-f]{24}").matches(assertNotNull(response.headers[HttpHeaders.XRequestId])))
    }
}
