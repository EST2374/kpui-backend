package dev.kpui.backend.server

import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The server on the operator's own network, without a domain: a second, encrypted port whose
 * certificate the server made itself. No authority vouches for such a certificate, so the apps
 * show its [code] once, the user compares it with the one the server shows, and from then on the
 * app talks to this certificate alone. Off unless `kpui.home-network.port` is set.
 */
public class HomeNetwork(
    /** The port that serves HTTPS on every address of this computer. */
    public val port: Int,
    /** The key and the certificate, in an entry [ALIAS] protected with [PASSWORD]. */
    internal val identity: KeyStore,
    private val hosts: () -> List<String> = ::ownHosts,
) {
    /** What the user compares: [codeOf] the certificate. */
    public val code: String = codeOf(identity.getCertificate(ALIAS) as X509Certificate)

    /** Where the apps reach the server now; the network may give this computer another address later. */
    public val addresses: List<String> get() = hosts().map { "https://$it:$port" }

    public companion object {
        internal const val ALIAS: String = "kpui"

        // The key store format wants a password. The file is readable by its owner alone, and a
        // password kept beside it would guard nothing.
        internal const val PASSWORD: String = "kpui-home"

        private const val DIGITS = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private val log = LoggerFactory.getLogger(HomeNetwork::class.java)

        /** The home network's port with the identity kept in [file], which is made the first time. */
        public fun open(port: Int, file: Path, now: Instant = Instant.now()): HomeNetwork {
            if (!Files.exists(file)) {
                write(file, newIdentity(now))
                log.info("Made this server's certificate for the home network")
            }
            val identity = KeyStore.getInstance("PKCS12")
            Files.newInputStream(file).use { identity.load(it, PASSWORD.toCharArray()) }
            require(identity.getCertificate(ALIAS) is X509Certificate) { "$file holds no certificate of this server; delete it to have a new one made" }
            return HomeNetwork(port, identity)
        }

        /**
         * The first 80 bits of the certificate's SHA-256 in Crockford's base 32, which has no
         * letter that looks like a digit: `7KQ4-M2XF-9TRW-3HBC`. Making another certificate with
         * the same code would take about 2^80 tries. The apps compute the same.
         */
        public fun codeOf(certificate: X509Certificate): String {
            val hash = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
            val code = StringBuilder()
            for (at in 0 until 16) {
                val bit = at * 5
                val pair = (hash[bit / 8].toInt() and 0xff shl 8) or (hash[bit / 8 + 1].toInt() and 0xff)
                if (at > 0 && at % 4 == 0) code.append('-')
                code.append(DIGITS[pair shr (11 - bit % 8) and 31])
            }
            return code.toString()
        }

        private fun newIdentity(now: Instant): KeyStore {
            val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val certificate = selfSigned(keys.public.encoded, keys.private, now)
            return KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry(ALIAS, keys.private, PASSWORD.toCharArray(), arrayOf(certificate))
            }
        }

        /** Writes the key so that nobody else can read it, not even for a moment, and never half of it. */
        private fun write(file: Path, identity: KeyStore) {
            Files.createDirectories(file.parent)
            // Temporary files are made for their owner alone.
            val whole = Files.createTempFile(file.parent, "identity", ".new")
            try {
                Files.newOutputStream(whole).use { identity.store(it, PASSWORD.toCharArray()) }
                if (Files.getFileStore(whole).supportsFileAttributeView("posix")) {
                    Files.setPosixFilePermissions(whole, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
                }
                Files.move(whole, file, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                if (Files.exists(whole, LinkOption.NOFOLLOW_LINKS)) Files.delete(whole)
            }
        }

        /**
         * The smallest certificate there is (X.509 version 1: a name, a key, no extensions). The
         * apps know it by its bytes, so it names no address, which may change, and never expires.
         */
        private fun selfSigned(publicKey: ByteArray, privateKey: PrivateKey, now: Instant): X509Certificate {
            val algorithm = Der.sequence(Der.oid(0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02)) // ecdsa-with-SHA256
            val name = Der.sequence(Der.set(Der.sequence(Der.oid(0x55, 0x04, 0x03), Der.utf8("kpui server")))) // CN
            val serial = ByteArray(16).also(SecureRandom()::nextBytes)
            serial[0] = (serial[0].toInt() and 0x3f or 0x40).toByte() // positive, and as short as DER wants it
            val content = Der.sequence(
                Der.integer(serial),
                algorithm,
                name,
                // RFC 5280, 4.1.2.5: the end of a certificate that has none.
                Der.sequence(Der.utcTime(now.minusSeconds(86_400)), Der.generalizedTime("99991231235959Z")),
                name,
                publicKey,
            )
            val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(privateKey); update(content) }.sign()
            val certificate = Der.sequence(content, algorithm, Der.bits(signature))
            return CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certificate)) as X509Certificate
        }

        /**
         * The networks this computer is in with an IPv4 address. Bridges of containers and virtual
         * machines have addresses too, but no phone reaches the computer there.
         */
        internal fun ownNetworks(): List<NetworkInterface> = try {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual && !it.isPointToPoint && VIRTUAL.none(it.name::startsWith) }
                .filter { addressesIn(it).any() }
                .toList()
        } catch (e: SocketException) {
            emptyList()
        }

        /** This computer's addresses in [ownNetworks]. */
        internal fun ownHosts(): List<String> = ownNetworks().flatMap { addressesIn(it).map(InetAddress::getHostAddress) }

        private fun addressesIn(network: NetworkInterface): Sequence<InetAddress> =
            network.inetAddresses.asSequence().filter { it is Inet4Address && !it.isLinkLocalAddress }

        private val VIRTUAL = listOf("docker", "br-", "veth", "virbr", "vboxnet", "vmnet", "podman", "cni")
    }
}

/** What [HomeNetwork] needs of DER, the encoding of certificates. */
private object Der {
    private fun of(tag: Int, content: ByteArray): ByteArray {
        val size = content.size
        val head = when {
            size < 0x80 -> byteArrayOf(tag.toByte(), size.toByte())
            size < 0x100 -> byteArrayOf(tag.toByte(), 0x81.toByte(), size.toByte())
            else -> byteArrayOf(tag.toByte(), 0x82.toByte(), (size shr 8).toByte(), size.toByte())
        }
        return head + content
    }

    fun sequence(vararg parts: ByteArray) = of(0x30, parts.fold(ByteArray(0), ByteArray::plus))
    fun set(part: ByteArray) = of(0x31, part)
    fun oid(vararg bytes: Int) = of(0x06, ByteArray(bytes.size) { bytes[it].toByte() })
    fun integer(value: ByteArray) = of(0x02, value)
    fun utf8(text: String) = of(0x0C, text.toByteArray())
    fun bits(value: ByteArray) = of(0x03, byteArrayOf(0) + value)
    fun utcTime(at: Instant) = of(0x17, DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC).format(at).toByteArray())
    fun generalizedTime(text: String) = of(0x18, text.toByteArray())
}
