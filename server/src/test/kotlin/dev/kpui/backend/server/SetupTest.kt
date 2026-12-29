package dev.kpui.backend.server

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SetupTest {
    /** DNS, this host's address and its busy ports. */
    private class FakeNetwork(val names: Map<String, String> = emptyMap(), val taken: Set<Int> = emptySet()) : Setup.Network {
        override fun addressesOf(name: String) = listOfNotNull(names[name]).map(InetAddress::getByName)
        override fun ownAddresses() = listOf(InetAddress.getByName("203.0.113.7"))
        override fun isTaken(port: Int) = port in taken
    }

    private val directory: Path = createTempDirectory("kpui-setup")
    private var secrets = 0

    private fun setup(vararg options: String, answers: String = "", image: String = "kpui-backend:1.0.0", network: FakeNetwork = FakeNetwork()): Pair<Int, String> {
        val out = ByteArrayOutputStream()
        val print = PrintStream(out)
        val code = Setup(directory, image, answers.reader().buffered(), print, print, network) { "secret-${++secrets}".padEnd(64, '0') }.run(options.toList())
        return code to out.toString()
    }

    private fun env(): Map<String, String> =
        directory.resolve(".env").readText().lines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { it.substringBefore('=') to it.substringAfter('=') }

    /** The settings of `.env` as the server reads them. */
    private fun config() = ServerConfig.load(CommandLine(), environment = env() + ("KPUI_DATA_DIR" to "/data"))

    @Test
    fun enterAllTheWayMakesAServerBehindCaddy() {
        val (code, output) = setup(answers = "Kpui.Example.org\n\nyou@example.org\n\n\n\n", network = FakeNetwork(mapOf("kpui.example.org" to "203.0.113.7")))
        assertEquals(0, code, output)
        assertFalse("! " in output, output)
        assertTrue("docker compose up -d --wait" in output, output)
        assertEquals("caddy", env()["COMPOSE_PROFILES"])
        assertEquals("kpui-backend:1.0.0", env()["KPUI_IMAGE"])
        assertEquals("you@example.org", env()["KPUI_ACME_EMAIL"])
        val config = config()
        assertEquals("https://kpui.example.org", config.publicUrl)
        assertEquals("kpui.example.org", config.passkeys?.rpId)
        assertTrue(config.trustForwardedHeaders)
        assertEquals(Path.of("/data/backups"), config.backupsDir)
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(directory.resolve(".env")))
        Setup.FILES.forEach { (name, mode) ->
            assertEquals(Path.of(System.getProperty("kpui.deploy"), name).readText(), directory.resolve(name).readText())
            assertEquals(PosixFilePermissions.fromString(mode), Files.getPosixFilePermissions(directory.resolve(name)))
        }
    }

    @Test
    fun everyPartGetsItsSettingsAndASecretOfItsOwn() {
        val (code, output) = setup("--domain", "kpui.example.org", "--email", "you@example.org", "--postgres", "--s3", "--ntfy", "ntfy.example.org", "--chat", "example.org")
        assertEquals(0, code, output)
        assertEquals("caddy,postgres,s3,ntfy,matrix", env()["COMPOSE_PROFILES"])
        val config = config()
        assertEquals("jdbc:postgresql://postgres:5432/kpui", config.db.url)
        assertEquals("http://s3:8333", config.s3?.endpoint)
        assertEquals(setOf("ntfy", "ntfy.example.org"), config.push.allowedHosts)
        assertEquals(null, config.backupsDir, "the server cannot back up PostgreSQL itself")
        assertEquals("https://matrix.kpui.example.org", config.chat?.url)
        assertEquals("example.org", config.chat?.serverName)
        assertEquals("https://kpui.example.org", config.oidc?.issuer)
        val made = env().values.filter { it.startsWith("secret-") }
        assertEquals(4, made.size)
        assertEquals(4, made.toSet().size)
    }

    @Test
    fun aServerForThisComputerOnlyNeedsNoDomain() {
        val (code, output) = setup(answers = "\n\n\n")
        assertEquals(0, code, output)
        assertEquals("", env()["COMPOSE_PROFILES"])
        assertEquals("http://localhost:8080", config().publicUrl)
        assertFalse(config().trustForwardedHeaders)
    }

    @Test
    fun aDomainThatDoesNotLeadHereIsSaidBeforeAnythingIsWritten() {
        val answers = "kpui.example.org\n\nyou@example.org\n\n\n\nn\n"
        val (code, output) = setup(answers = answers)
        assertEquals(1, code, output)
        assertTrue("kpui.example.org has no DNS record" in output, output)
        assertFalse(directory.resolve(".env").exists())
        assertFalse(directory.resolve("compose.yaml").exists())

        val elsewhere = setup(answers = answers, network = FakeNetwork(mapOf("kpui.example.org" to "198.51.100.1"), taken = setOf(443))).second
        assertTrue("leads to 198.51.100.1" in elsewhere, elsewhere)
        assertTrue("listens on port 443" in elsewhere, elsewhere)
    }

    @Test
    fun aSecondRunBringsTheNewFilesAndKeepsTheSettings() {
        setup("--local", "--postgres")
        val before = env()
        directory.resolve("compose.yaml").writeText("services: {}")
        val (code, output) = setup(image = "kpui-backend:1.1.0")
        assertEquals(0, code, output)
        assertEquals(before + ("KPUI_IMAGE" to "kpui-backend:1.1.0"), env())
        assertTrue("postgres" in directory.resolve("compose.yaml").readText())
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(directory.resolve(".env")))
        assertEquals(1, setup("--local").first, "options would change an installation that holds data")
        assertEquals("kpui-backend:1.1.0", env()["KPUI_IMAGE"])
    }

    @Test
    fun mistakesAreSaidAndNothingIsWritten() {
        for (options in listOf(
            listOf("--domain", "kpui.example.org"),
            listOf("--domain", "kpui example", "--own-proxy"),
            listOf("--domain", "kpui.example.org", "--email", "you@example.org\nX=1"),
            listOf("--domain", "kpui.example.org", "--own-proxy", "--ntfy", "kpui.example.org"),
            listOf("--local", "--domain", "kpui.example.org", "--own-proxy"),
            listOf("--local", "--ntfy", "ntfy.example.org"),
            listOf("--domain"),
            listOf("--unknown"),
        )) {
            assertEquals(1, setup(*options.toTypedArray()).first, options.toString())
            assertFalse(directory.resolve(".env").exists(), options.toString())
        }
        val (code, output) = setup(answers = "")
        assertEquals(1, code)
        assertTrue("-it" in output, output)
    }
}
