package dev.kpui.backend.testing

import io.ktor.client.HttpClient
import io.ktor.client.call.save
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlin.test.fail

/**
 * Makes every response this client receives fail the test unless it is what the contract says
 * the route answers. Tests of routes use a client with this installed; a test that needs a
 * response outside the contract (an unknown route) uses a plain client.
 */
public fun HttpClient.validatingAgainstContract(): HttpClient = apply {
    plugin(HttpSend).intercept { request ->
        val call = execute(request).save()
        val response = call.response
        val problems = Contract.problemsWith(
            method = call.request.method.value,
            requestPath = call.request.url.encodedPath,
            status = response.status.value,
            contentType = response.headers[HttpHeaders.ContentType],
            body = response.bodyAsText(),
        )
        if (problems.isNotEmpty()) fail("Response breaks the contract:\n" + problems.joinToString("\n") { "  - $it" })
        call
    }
}
