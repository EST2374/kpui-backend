package dev.kpui.backend.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RequestLoggingTest {
    private val logger = LoggerFactory.getLogger("dev.kpui.backend.requests") as Logger
    private val appender = ListAppender<ILoggingEvent>()

    @BeforeTest
    fun capture() {
        appender.start()
        logger.addAppender(appender)
    }

    @AfterTest
    fun release() {
        logger.detachAppender(appender)
    }

    private fun fields(event: ILoggingEvent) = event.keyValuePairs.associate { it.key to it.value?.toString() }

    @Test
    fun aRequestIsLoggedByItsRouteTemplate() = serverTest {
        client.get("/healthz?token=secret-sync-token") { header(HttpHeaders.XRequestId, "test-request-0001") }
        val fields = fields(appender.list.single())
        assertEquals("GET", fields["method"])
        assertEquals("/healthz", fields["route"])
        assertEquals("200", fields["status"])
        assertEquals("test-request-0001", fields["request_id"])
    }

    @Test
    fun aServerThatIsReadyDoesNotSaySoEveryFewSeconds() = serverTest {
        client.get("/readyz")
        assertEquals(emptyList(), appender.list.toList())
    }

    @Test
    fun nothingFromTheUrlReachesTheLog() = serverTest {
        plainClient.get("/api/v1/devices/0190f5a0-0000-7000-8000-000000000000?token=secret-sync-token")
        val event = appender.list.single()
        val logged = event.formattedMessage + event.keyValuePairs.joinToString()
        assertFalse("secret" in logged, logged)
        assertFalse("0190f5a0" in logged, logged)
        assertEquals("unmatched", fields(event)["route"])
    }
}
