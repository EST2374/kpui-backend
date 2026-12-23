package dev.kpui.backend.server

import dev.kpui.backend.core.Problem
import dev.kpui.backend.core.ProblemException
import io.ktor.http.HttpMethod
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path

/**
 * A version of the contract (`info.version` in `api/openapi.yaml`). The apps are built against one
 * and the server serves one, and the two are updated apart from each other: on somebody's own
 * server the server is often the older one.
 */
public data class ContractVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<ContractVersion> {
    override fun compareTo(other: ContractVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    override fun toString(): String = "$major.$minor.$patch"

    public companion object {
        private val FORM = Regex("""(\d{1,6})\.(\d{1,6})\.(\d{1,6})""")

        /** The header that names a contract version: the client's in a request, the server's in an answer. */
        public const val HEADER: String = "Kpui-Contract"

        /** The contract this server serves. A test compares it with `api/openapi.yaml`. */
        public val CURRENT: ContractVersion = ContractVersion(0, 22, 0)

        /**
         * The oldest contract whose apps this server still serves. Changes only add, so it stays
         * where it is until something has to go; when it may rise is in `docs/architecture.md`
         * ("Versions").
         */
        public val OLDEST: ContractVersion = ContractVersion(0, 1, 0)

        /** The version in [text], or null if it is none. */
        public fun parse(text: String): ContractVersion? =
            FORM.matchEntire(text.trim())?.destructured?.let { (major, minor, patch) -> ContractVersion(major.toInt(), minor.toInt(), patch.toInt()) }
    }
}

/** The code of the answer to an app that is too old. */
internal const val CLIENT_OUTDATED: String = "client.outdated"

/**
 * Names the server's contract in every answer of the API, and refuses an app built against one
 * older than [ContractVersionsConfig.oldest] with 426, before anything it sent is read. Whoever
 * names no contract is served: scripts, and the apps from before there was the header.
 */
internal val ContractVersions = createApplicationPlugin("ContractVersions", ::ContractVersionsConfig) {
    val oldest = pluginConfig.oldest
    onCall { call ->
        val path = call.request.path()
        if (!path.startsWith("/api/") && path != "/healthz") return@onCall
        call.response.headers.append(ContractVersion.HEADER, ContractVersion.CURRENT.toString())
        // Not a version: treated like none, since the header only helps whoever sends it.
        val client = call.request.header(ContractVersion.HEADER)?.let(ContractVersion::parse) ?: return@onCall
        if (client >= oldest || !path.startsWith("/api/") || staysOpen(call.request.httpMethod, path)) return@onCall
        throw ProblemException(
            Problem(
                title = "The app is too old for this server",
                status = 426,
                code = CLIENT_OUTDATED,
                detail = "The app speaks version $client of the API, and this server takes $oldest and later. Update the app; what it has on the device stays there.",
                oldestContract = oldest.toString(),
            ),
        )
    }
}

internal class ContractVersionsConfig {
    /** The oldest contract served. */
    var oldest: ContractVersion = ContractVersion.OLDEST
}

private val DEVICE = Regex("/api/v1/devices(/[^/]+)?")

/**
 * What an app keeps however old it is: whoever cannot update it still takes their data out, erases
 * the account, signs out this device or a lost one, and says what is wrong. These routes stay as
 * they are for as long as `/api/v1` is served.
 */
private fun staysOpen(method: HttpMethod, path: String): Boolean = when (path) {
    "/api/v1/account" -> method == HttpMethod.Get || method == HttpMethod.Delete
    "/api/v1/account/export", "/api/v1/auth/refresh", "/api/v1/auth/logout", "/api/v1/feedback" -> true
    else -> (method == HttpMethod.Get || method == HttpMethod.Delete) && DEVICE.matches(path)
}
