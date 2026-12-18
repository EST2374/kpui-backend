package dev.kpui.backend.server

import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemCodes
import dev.kpui.backend.testing.TestDatabases
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ProblemsTest {
    private suspend fun HttpResponse.problem(): Problem {
        assertEquals("application/problem+json", headers[HttpHeaders.ContentType]?.substringBefore(';'))
        return KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())
    }

    @Test
    fun anUnknownRouteIsAProblem() = serverTest {
        val response = plainClient.get("/api/v1/nowhere")
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals(ProblemCodes.NOT_FOUND, response.problem().code)
    }

    @Test
    fun aWrongMethodIsAProblem() = serverTest {
        val response = plainClient.delete("/healthz")
        assertEquals(response.status.value, response.problem().status)
        assertEquals(
            if (response.status == HttpStatusCode.MethodNotAllowed) ProblemCodes.METHOD_NOT_ALLOWED else ProblemCodes.NOT_FOUND,
            response.problem().code,
        )
    }

    @Test
    fun aFailureAnswersWithoutItsInternals() {
        TestDatabases.open().use { db ->
            testApplication {
                application {
                    kpuiModule(Services(db))
                    routing { get("/test/failure") { error("SELECT secret FROM somewhere") } }
                }
                val response = client.get("/test/failure")
                assertEquals(HttpStatusCode.InternalServerError, response.status)
                val text = response.bodyAsText()
                assertFalse("secret" in text, text)
                assertEquals(ProblemCodes.INTERNAL, KpuiJson.decodeFromString(Problem.serializer(), text).code)
            }
        }
    }
}
