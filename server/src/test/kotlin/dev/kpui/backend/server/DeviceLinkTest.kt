package dev.kpui.backend.server

import dev.kpui.backend.auth.AuthCodes
import dev.kpui.backend.auth.DeviceLinkView
import dev.kpui.backend.auth.DevicePage
import dev.kpui.backend.auth.NewApiToken
import dev.kpui.backend.auth.Roles
import dev.kpui.backend.auth.SessionView
import dev.kpui.backend.core.Problem
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceLinkTest {
    private suspend fun HttpResponse.problem(): Problem = KpuiJson.decodeFromString(Problem.serializer(), bodyAsText())

    private suspend fun ServerTest.signIn(username: String = "alice", device: String = "Laptop"): SessionView {
        if (services.auth.findAccount(username) == null) services.auth.createAccount(username, username, "$username-password", Roles.MEMBER)
        return client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"username":"$username","password":"$username-password","device":{"name":"$device","platform":"linux"}}""")
        }.body()
    }

    private suspend fun ServerTest.showCode(session: SessionView): DeviceLinkView {
        val response = client.post("/api/v1/devices/link") { bearerAuth(session.accessToken) }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun ServerTest.link(code: String, device: String = "Phone"): HttpResponse = client.post("/api/v1/auth/link") {
        contentType(ContentType.Application.Json)
        setBody("""{"code":"$code","device":{"name":"$device","platform":"android"}}""")
    }

    private suspend fun HttpResponse.assertLinkInvalid() {
        assertEquals(HttpStatusCode.Forbidden, status)
        assertEquals(AuthCodes.LINK_INVALID, problem().code)
    }

    @Test
    fun aCodeSignsInOneDeviceOfTheSameAccountOnce() = serverTest {
        val laptop = signIn()
        val link = showCode(laptop)
        assertEquals("2026-01-15T10:02:00Z", link.expiresAt)

        val response = link(link.code)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val phone = response.body<SessionView>()
        assertEquals(laptop.account, phone.account)
        assertEquals("Phone", phone.device.name)
        val devices = client.get("/api/v1/devices") { bearerAuth(phone.accessToken) }.body<DevicePage>().items
        assertEquals(setOf("Laptop", "Phone"), devices.map { it.name }.toSet())

        link(link.code, "Tablet").assertLinkInvalid()
    }

    @Test
    fun aCodeExpiresAfterTwoMinutes() = serverTest {
        val laptop = signIn()
        val link = showCode(laptop)
        clock.advance(Duration.ofMinutes(2))
        link(link.code).assertLinkInvalid()
    }

    @Test
    fun aNewCodeReplacesTheDevicesEarlierOneAndSigningOutWithdrawsIt() = serverTest {
        val laptop = signIn()
        val first = showCode(laptop)
        val second = showCode(laptop)
        link(first.code).assertLinkInvalid()

        assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/auth/logout") { bearerAuth(laptop.accessToken) }.status)
        link(second.code).assertLinkInvalid()
    }

    @Test
    fun aCodeOfAnotherDeviceStaysValid() = serverTest {
        val laptop = signIn()
        val desktop = signIn(device = "Desktop")
        val fromLaptop = showCode(laptop)
        showCode(desktop)
        assertEquals(HttpStatusCode.OK, link(fromLaptop.code).status)
    }

    @Test
    fun anApiTokenCannotShowACode() = serverTest {
        val laptop = signIn()
        val token = client.post("/api/v1/tokens") {
            bearerAuth(laptop.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Script","scopes":["sync:read","sync:write"],"expires_in_days":7,"password":"alice-password"}""")
        }.body<NewApiToken>()
        val response = client.post("/api/v1/devices/link") { bearerAuth(token.token) }
        assertEquals(HttpStatusCode.Forbidden, response.status)
        assertEquals(AuthCodes.SCOPE_MISSING, response.problem().code)
    }

    @Test
    fun guessingCodesIsLimitedPerAddress() = serverTest {
        repeat(11) { link("guess-$it").assertLinkInvalid() }
        val laptop = signIn()
        val link = showCode(laptop)
        assertEquals(HttpStatusCode.TooManyRequests, link(link.code).status)
    }

    @Test
    fun revokingTheNewDeviceWorksLikeAnyOther() = serverTest {
        val laptop = signIn()
        val phone = link(showCode(laptop).code).body<SessionView>()
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/v1/devices/${phone.device.id}") { bearerAuth(laptop.accessToken) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/account") { bearerAuth(phone.accessToken) }.status)
    }
}
