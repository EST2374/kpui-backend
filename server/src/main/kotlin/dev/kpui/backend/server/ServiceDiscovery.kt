package dev.kpui.backend.server

import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Lets the apps find [HomeNetwork] without its address, which the router may change: answers the
 * question "who offers `_kpui._tcp`?" of DNS-based service discovery (RFC 6763) over multicast DNS
 * (RFC 6762). It only answers, and never speaks unasked.
 *
 * What it says is no proof of anything: whoever is in the network can answer such a question too.
 * An app takes from it where to look, and knows the server by its certificate.
 */
internal class ServiceDiscovery(private val home: HomeNetwork, private val port: Int = PORT) : AutoCloseable {
    private val socket = MulticastSocket(null as java.net.SocketAddress?)
    private val joined = HashSet<String>()

    /** Starts answering, on a thread that sleeps until somebody asks. */
    fun start() {
        // Other programs of the computer answer on this port as well (Avahi, a browser).
        socket.reuseAddress = true
        if (StandardSocketOptions.SO_REUSEPORT in socket.supportedOptions()) socket.setOption(StandardSocketOptions.SO_REUSEPORT, true)
        socket.bind(InetSocketAddress(port))
        // A network that comes later, such as a cable that is plugged in, is noticed within this time.
        socket.soTimeout = 60_000
        thread(name = "service-discovery", isDaemon = true) { run() }
    }

    private fun run() {
        val packet = DatagramPacket(ByteArray(MAX_PACKET), MAX_PACKET)
        while (!socket.isClosed) {
            try {
                join()
                packet.length = MAX_PACKET
                socket.receive(packet)
                if (!isNear(packet.address)) continue
                // To the letter only the group hears an answer to a question from port 5353; every
                // other program asked once, and gets it sent back.
                val direct = packet.port != PORT
                val answer = answerTo(packet.data.copyOf(packet.length), direct) ?: continue
                if (direct) socket.send(DatagramPacket(answer, answer.size, packet.address, packet.port))
                else toAll(answer)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: IOException) {
                if (socket.isClosed) return
                log.debug("A question in the network was not answered", e)
                // A network that just went away fails at once and every time.
                Thread.sleep(1_000)
            }
        }
    }

    /** Listens in the networks that are new since the last time. */
    private fun join() {
        val now = networks()
        joined.retainAll(now.mapTo(HashSet()) { it.name })
        for (network in now) {
            if (network.name in joined) continue
            try {
                socket.joinGroup(InetSocketAddress(GROUP, port), network)
            } catch (e: SocketException) {
                // It was joined before it went away and came back, or cannot do it.
                log.debug("No multicast on {}", network.name, e)
            }
            joined += network.name
        }
    }

    /** Whether [address] is in a network of this computer's: nobody else is to learn that it is here. */
    private fun isNear(address: InetAddress): Boolean = address.isLoopbackAddress || networks().any { network ->
        network.interfaceAddresses.any { own ->
            own.address.address.size == address.address.size &&
                BigInteger(own.address.address).xor(BigInteger(address.address)).shiftRight(address.address.size * 8 - own.networkPrefixLength) == BigInteger.ZERO
        }
    }

    private fun toAll(answer: ByteArray) {
        for (network in networks()) {
            socket.networkInterface = network
            socket.send(DatagramPacket(answer, answer.size, GROUP, port))
        }
    }

    private fun networks(): List<NetworkInterface> = HomeNetwork.ownNetworks().filter { it.supportsMulticast() }

    /** The answer to the packet [question], or null when it does not ask for this server. */
    internal fun answerTo(question: ByteArray, direct: Boolean): ByteArray? {
        val asked = try {
            Dns.questions(question)
        } catch (e: IllegalArgumentException) {
            return null
        }.filter { (name, type) ->
            when (name.lowercase()) {
                SERVICE -> type == Dns.PTR || type == Dns.ANY
                instance.lowercase() -> type == Dns.SRV || type == Dns.TXT || type == Dns.ANY
                host.lowercase() -> type == Dns.A || type == Dns.ANY
                else -> false
            }
        }
        if (asked.isEmpty()) return null
        val seconds = if (direct) 10 else 120
        val records = listOf(
            Dns.record(SERVICE, Dns.PTR, seconds, Dns.name(instance), shared = true),
            Dns.record(instance, Dns.SRV, seconds, ByteBuffer.allocate(6).putShort(0).putShort(0).putShort(home.port.toShort()).array() + Dns.name(host), shared = direct),
            Dns.record(instance, Dns.TXT, seconds, Dns.text("code=${home.code}"), shared = direct),
        ) + HomeNetwork.ownHosts().map { Dns.record(host, Dns.A, seconds, InetAddress.getByName(it).address, shared = direct) }
        // One who asked directly expects the question back, with its number (RFC 6762, 6.7).
        return if (direct) Dns.answer(question[0], question[1], asked, records) else Dns.answer(0, 0, emptyList(), records)
    }

    // Two servers in one network need two names; the code is what tells them apart anyway.
    private val host = "kpui-${home.code.take(9).lowercase()}.local"
    private val instance = "kpui server ${home.code.take(9)}.$SERVICE"

    override fun close(): Unit = socket.close()

    companion object {
        const val PORT: Int = 5353
        const val SERVICE: String = "_kpui._tcp.local"
        private const val MAX_PACKET = 9000
        private val GROUP: InetAddress = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 251.toByte()))
        private val log = LoggerFactory.getLogger(ServiceDiscovery::class.java)
    }
}

/** The part of DNS's packets that [ServiceDiscovery] speaks. Names are written without the last dot. */
private object Dns {
    const val A: Int = 1
    const val PTR: Int = 12
    const val TXT: Int = 16
    const val SRV: Int = 33
    const val ANY: Int = 255

    /** The questions of a packet, name and type; throws [IllegalArgumentException] for one that is broken. */
    fun questions(packet: ByteArray): List<Pair<String, Int>> {
        require(packet.size >= 12) { "Too short" }
        // The first bit says that it is an answer, the next four that it asks for something else.
        if (packet[2].toInt() and 0xF8 != 0) return emptyList()
        var at = 12
        return List(number(packet, 4)) {
            val name = StringBuilder()
            at = readName(packet, at, name)
            val type = number(packet, at)
            number(packet, at + 2) // The class, which is always the internet's; it has to be there.
            at += 4
            name.toString() to type
        }
    }

    private fun number(packet: ByteArray, at: Int): Int {
        require(at + 1 < packet.size) { "Too short" }
        return (packet[at].toInt() and 0xff shl 8) or (packet[at + 1].toInt() and 0xff)
    }

    /** Appends the name at [start] to [into] and answers where it ends. */
    private fun readName(packet: ByteArray, start: Int, into: StringBuilder): Int {
        var at = start
        var end = -1
        while (true) {
            require(at < packet.size) { "Too short" }
            val size = packet[at].toInt() and 0xff
            if (size == 0) return if (end >= 0) end else at + 1
            if (size and 0xC0 == 0xC0) {
                // The rest of the name stands earlier in the packet. Only backwards, or it might never end.
                val target = number(packet, at) and 0x3FFF
                require(target < at) { "A name that points forward" }
                if (end < 0) end = at + 2
                at = target
                continue
            }
            require(size < 64 && at + size < packet.size && into.length + size < 256) { "Not a name" }
            if (into.isNotEmpty()) into.append('.')
            into.append(String(packet, at + 1, size, Charsets.UTF_8))
            at += size + 1
        }
    }

    fun name(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in name.split('.')) text(label).let(out::write)
        out.write(0)
        return out.toByteArray()
    }

    /** A text with its length before it. */
    fun text(text: String): ByteArray = text.toByteArray().let { byteArrayOf(it.size.toByte()) + it }

    /** With [shared] false, the record is all there is of its kind, and older ones are to be forgotten. */
    fun record(name: String, type: Int, seconds: Int, data: ByteArray, shared: Boolean): ByteArray =
        name(name) + ByteBuffer.allocate(10).putShort(type.toShort()).putShort(if (shared) 1 else 0x8001.toShort())
            .putInt(seconds).putShort(data.size.toShort()).array() + data

    fun answer(first: Byte, second: Byte, questions: List<Pair<String, Int>>, records: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(first, second))
        out.write(ByteBuffer.allocate(10).putShort(0x8400.toShort()).putShort(questions.size.toShort()).putShort(records.size.toShort()).putInt(0).array())
        for ((name, type) in questions) {
            out.write(name(name))
            out.write(ByteBuffer.allocate(4).putShort(type.toShort()).putShort(1).array())
        }
        records.forEach(out::write)
        return out.toByteArray()
    }
}
