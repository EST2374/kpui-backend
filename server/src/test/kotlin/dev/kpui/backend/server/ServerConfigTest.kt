package dev.kpui.backend.server

import dev.kpui.backend.db.Dialect
import dev.kpui.backend.chat.ChatConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerConfigTest {
    private fun file(text: String): File = Files.createTempFile("kpui", ".conf").toFile().apply { writeText(text) }

    @Test
    fun theDefaultsServeSqliteInTheDataDirectory() {
        val config = ServerConfig.load(CommandLine(), environment = emptyMap())
        assertEquals("0.0.0.0", config.host)
        assertEquals(8080, config.port)
        assertEquals(Dialect.SQLITE, config.db.dialect)
        assertEquals("jdbc:sqlite:" + Path.of("data/kpui.db").toAbsolutePath().normalize(), config.db.url)
        assertNull(config.db.password)
    }

    @Test
    fun forwardedHeadersAreTrustedOnlyWhenConfigured() {
        assertEquals(false, ServerConfig.load(CommandLine(), environment = emptyMap()).trustForwardedHeaders)
        assertEquals(true, ServerConfig.load(CommandLine(), environment = mapOf("KPUI_HTTP_TRUST_FORWARDED_HEADERS" to "true")).trustForwardedHeaders)
    }

    @Test
    fun theAddressForTheAppsIsLocalhostUntilOneIsSet() {
        assertEquals("http://localhost:8080", ServerConfig.load(CommandLine(), environment = emptyMap()).publicUrl)
        assertEquals("https://kpui.example.org", ServerConfig.load(CommandLine(), environment = mapOf("KPUI_PUBLIC_URL" to "https://kpui.example.org/")).publicUrl)
        assertFailsWith<IllegalArgumentException> { ServerConfig.load(CommandLine(), environment = mapOf("KPUI_PUBLIC_URL" to "kpui.example.org")) }
    }

    @Test
    fun developmentListensOnLocalhostOnly() {
        assertEquals("127.0.0.1", ServerConfig.load(CommandLine(dev = true), environment = emptyMap()).host)
    }

    @Test
    fun passkeysAreOffUntilTheDomainIsSet() {
        assertNull(ServerConfig.load(CommandLine(), environment = emptyMap()).passkeys)
        val dev = ServerConfig.load(CommandLine(dev = true), environment = emptyMap()).passkeys!!
        assertEquals("localhost", dev.rpId)
        assertEquals(setOf("http://localhost:8080"), dev.origins)

        val fingerprint = List(32) { "ab" }.joinToString(":")
        val config = ServerConfig.load(
            CommandLine(),
            environment = mapOf("KPUI_PASSKEYS_RP_ID" to "Kpui.Example.org", "KPUI_PASSKEYS_ANDROID_APPS" to "dev.kpui.app:$fingerprint, dev.kpui.notes:$fingerprint"),
        ).passkeys!!
        assertEquals("kpui.example.org", config.rpId)
        assertEquals("kpui", config.rpName)
        assertEquals(setOf("https://kpui.example.org"), config.origins)
        assertEquals(listOf("dev.kpui.app", "dev.kpui.notes"), config.androidApps.map { it.packageName })
        val origins = ServerConfig.load(
            CommandLine(),
            environment = mapOf("KPUI_PASSKEYS_RP_ID" to "example.org", "KPUI_PASSKEYS_ORIGINS" to "https://kpui.example.org/, https://web.example.org:8443"),
        ).passkeys!!.origins
        assertEquals(setOf("https://kpui.example.org", "https://web.example.org:8443"), origins)
        assertFailsWith<IllegalArgumentException> {
            ServerConfig.load(CommandLine(), environment = mapOf("KPUI_PASSKEYS_RP_ID" to "https://kpui.example.org"))
        }
    }

    @Test
    fun theEnvironmentWinsOverTheFileAndTheFileOverTheDefaults() {
        val conf = file("kpui.http.port = 9000\nkpui.http.host = \"10.0.0.1\"\nkpui.db.max-pool-size = 3")
        val config = ServerConfig.load(
            CommandLine(dev = true, configFile = conf),
            environment = mapOf("KPUI_HTTP_PORT" to "9100", "KPUI_DB_URL" to "jdbc:postgresql://db/kpui", "KPUI_DB_USER" to "kpui"),
        )
        assertEquals(9100, config.port)
        assertEquals("10.0.0.1", config.host, "the file wins over --dev")
        assertEquals(3, config.db.maxPoolSize)
        assertEquals(Dialect.POSTGRESQL, config.db.dialect)
        assertEquals("kpui", config.db.user)
    }

    @Test
    fun retentionDefaultsToThePrivacyPagesPeriodsAndCanBeChanged() {
        val defaults = ServerConfig.load(CommandLine(), environment = emptyMap()).retention
        assertEquals(Duration.ofDays(180), defaults.tombstones)
        assertEquals(Duration.ofDays(30), defaults.mutationResults)
        assertEquals(Duration.ofDays(30), defaults.expired)
        val changed = ServerConfig.load(CommandLine(), environment = mapOf("KPUI_RETENTION_TOMBSTONES" to "90d", "KPUI_RETENTION_EXPIRED" to "7d")).retention
        assertEquals(Duration.ofDays(90), changed.tombstones)
        assertEquals(Duration.ofDays(7), changed.expired)
    }

    @Test
    fun thePictureLimitsCanBeLoweredForASmallMachine() {
        val defaults = ServerConfig.load(CommandLine(), environment = emptyMap()).photos
        assertEquals(dev.kpui.backend.photos.PhotosConfig(), defaults, "the file's defaults are the code's")
        val small = ServerConfig.load(
            CommandLine(),
            environment = mapOf("KPUI_PHOTOS_MAX_SIZE" to "32M", "KPUI_PHOTOS_MAX_PIXELS" to "60000000", "KPUI_PHOTOS_MAX_PROGRESSIVE_PIXELS" to "12000000", "KPUI_PHOTOS_CONCURRENT" to "1"),
        ).photos
        assertEquals(32L * 1024 * 1024, small.maxBytes)
        assertEquals(60_000_000, small.maxPixels)
        assertEquals(12_000_000, small.maxProgressivePixels)
        assertEquals(1, small.concurrent)
        assertFailsWith<IllegalArgumentException> { ServerConfig.load(CommandLine(), environment = mapOf("KPUI_PHOTOS_CONCURRENT" to "0")) }
    }

    @Test
    fun theOidcProviderIsOffUntilTheServerKnowsItsAddress() {
        assertEquals(null, ServerConfig.load(CommandLine(), environment = emptyMap()).oidc)
        val secret = file("a-secret-of-the-homeserver-0123456789\n")
        val environment = mapOf(
            "KPUI_OIDC_ISSUER" to "https://kpui.example.org",
            "KPUI_OIDC_CLIENT_ID" to "matrix",
            "KPUI_OIDC_CLIENT_SECRET_FILE" to secret.path,
            "KPUI_OIDC_REDIRECT_URIS" to "https://matrix.example.org/_tuwunel/sso/callback/matrix, http://localhost:8008/cb",
        )
        val oidc = ServerConfig.load(CommandLine(), environment = environment).oidc!!
        assertEquals("https://kpui.example.org", oidc.issuer)
        val client = oidc.clients.single()
        assertEquals("matrix", client.id)
        assertEquals("a-secret-of-the-homeserver-0123456789", client.secret)
        assertEquals(setOf("https://matrix.example.org/_tuwunel/sso/callback/matrix", "http://localhost:8008/cb"), client.redirectUris)
        // An issuer without a complete client is a mistake, not a provider nobody can use.
        assertFailsWith<IllegalArgumentException> { ServerConfig.load(CommandLine(), environment = environment - "KPUI_OIDC_CLIENT_ID") }
        assertFailsWith<IllegalArgumentException> { ServerConfig.load(CommandLine(), environment = environment - "KPUI_OIDC_CLIENT_SECRET_FILE") }
        assertFailsWith<IllegalArgumentException> { ServerConfig.load(CommandLine(), environment = environment - "KPUI_OIDC_REDIRECT_URIS") }
    }

    @Test
    fun theHomeserverNeedsTheOidcProvider() {
        assertEquals(null, ServerConfig.load(CommandLine(), environment = emptyMap()).chat)
        val token = file("as-token-as-token-as-token-as-token\n")
        val environment = mapOf(
            "KPUI_OIDC_ISSUER" to "https://kpui.example.org",
            "KPUI_OIDC_CLIENT_ID" to "matrix",
            "KPUI_OIDC_CLIENT_SECRET" to "a-secret-of-the-homeserver-0123456789",
            "KPUI_OIDC_REDIRECT_URIS" to "https://matrix.example.org/_tuwunel/sso/callback/matrix",
            "KPUI_CHAT_URL" to "https://matrix.example.org",
            "KPUI_CHAT_HOMESERVER" to "http://matrix:8008",
            "KPUI_CHAT_SERVER_NAME" to "example.org",
            "KPUI_CHAT_TOKEN_FILE" to token.path,
        )
        val chat = ServerConfig.load(CommandLine(), environment = environment).chat
        assertEquals(ChatConfig("https://matrix.example.org", "http://matrix:8008", "example.org", "as-token-as-token-as-token-as-token", "matrix"), chat)
        assertEquals("https://matrix.example.org", ServerConfig.load(CommandLine(), environment = environment - "KPUI_CHAT_HOMESERVER").chat!!.homeserver)
        for (missing in listOf("KPUI_OIDC_ISSUER", "KPUI_CHAT_SERVER_NAME", "KPUI_CHAT_TOKEN_FILE")) {
            assertFailsWith<IllegalArgumentException>(missing) { ServerConfig.load(CommandLine(), environment = environment - missing) }
        }
    }

    @Test
    fun aPasswordCanComeFromAFile() {
        val secret = file("s3cret\n")
        val config = ServerConfig.load(CommandLine(), environment = mapOf("KPUI_DB_PASSWORD_FILE" to secret.path))
        assertEquals("s3cret", config.db.password)
    }

    @Test
    fun theCommandLineIsParsed() {
        val parsed = CommandLine.parse(arrayOf("--dev", "--config", "/etc/kpui.conf"))
        assertTrue(parsed.dev)
        assertEquals(File("/etc/kpui.conf"), parsed.configFile)
        assertFailsWith<IllegalArgumentException> { CommandLine.parse(arrayOf("--verbose")) }
        assertFailsWith<IllegalArgumentException> { CommandLine.parse(arrayOf("--config")) }
        assertEquals(listOf("invite", "--admin"), CommandLine.parse(arrayOf("--dev", "admin", "invite", "--admin")).admin)
        assertFailsWith<IllegalArgumentException> { CommandLine.parse(arrayOf("admin")) }
    }

    @Test
    fun theLiveViewIsOffUntilTurnedOn() {
        assertEquals(false, ServerConfig.load(CommandLine(), emptyMap()).liveView)
        assertEquals(true, ServerConfig.load(CommandLine(), mapOf("KPUI_LIVE_VIEW" to "true")).liveView)
    }
}
