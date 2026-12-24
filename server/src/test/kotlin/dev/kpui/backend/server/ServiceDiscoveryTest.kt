package dev.kpui.backend.server

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the server says to an app that searches the network for it. */
class ServiceDiscoveryTest {
    private val home = HomeNetwork.open(8443, Files.createTempDirectory("kpui-home").resolve("home.p12"))
    private val discovery = ServiceDiscovery(home)

    private fun name(name: String) = name.split('.').fold(ByteArray(0)) { all, label -> all + label.length.toByte() + label.toByteArray() } + 0

    private fun question(name: ByteArray, type: Int, flags: Int = 0): ByteArray =
        ByteBuffer.allocate(12).putShort(0x1234).putShort(flags.toShort()).putShort(1).array() + name + ByteBuffer.allocate(4).putShort(type.toShort()).putShort(1).array()

    private fun ByteArray.has(part: ByteArray) = (0..size - part.size).any { at -> part.indices.all { this[at + it] == part[it] } }

    @Test
    fun whoAsksForKpuiLearnsPortAndCode() {
        val question = question(name("_kpui._tcp.local"), 12)
        val answer = assertNotNull(discovery.answerTo(question, direct = true))
        val head = ByteBuffer.wrap(answer)
        assertEquals(0x1234, head.short.toInt())
        assertEquals(0x8400.toShort(), head.short)
        assertEquals(1, head.short.toInt())
        assertEquals(3 + HomeNetwork.ownHosts().size, head.short.toInt())
        assertContentEquals(question.drop(12), answer.drop(12).take(question.size - 12))
        assertTrue(answer.has("code=${home.code}".toByteArray()))
        // Priority 0, weight 0, port 8443, and the name of the computer.
        assertTrue(answer.has(byteArrayOf(0, 0, 0, 0, 0x20, 0xFB.toByte()) + name("kpui-${home.code.take(9).lowercase()}.local")))
    }

    @Test
    fun theNetworkHearsAnAnswerWithoutTheQuestion() {
        val answer = assertNotNull(discovery.answerTo(question(name("_KPUI._tcp.local"), 255), direct = false))
        assertContentEquals(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0), answer.copyOf(6))
    }

    @Test
    fun everythingElseIsLeftUnanswered() {
        for (other in listOf(
            question(name("_ipp._tcp.local"), 12),
            question(name("_kpui._tcp.local"), 1),
            question(name("_kpui._tcp.local"), 12, flags = 0x8400),
        )) assertNull(discovery.answerTo(other, direct = true))
    }

    @Test
    fun brokenPacketsDoNoHarm() {
        val whole = question(name("_kpui._tcp.local"), 12)
        for (size in 0 until whole.size) assertNull(discovery.answerTo(whole.copyOf(size), direct = true), "$size bytes")
        // A name that points at itself, and one that points forward.
        for (target in listOf(12, 14)) assertNull(discovery.answerTo(question(byteArrayOf(0xC0.toByte(), target.toByte()), 12), direct = true))
        val random = Random(7)
        repeat(20_000) {
            val packet = whole.copyOf()
            repeat(random.nextInt(1, 6)) { packet[random.nextInt(packet.size)] = random.nextInt().toByte() }
            discovery.answerTo(packet, direct = true)
        }
    }

    @Test
    fun itAnswersOverTheNetworkAndEndsWhenClosed() {
        val port = DatagramSocket().use { it.localPort }
        ServiceDiscovery(home, port).use { discovery ->
            discovery.start()
            DatagramSocket().use { app ->
                app.soTimeout = 5_000
                val question = question(name("_kpui._tcp.local"), 12)
                app.send(DatagramPacket(question, question.size, InetAddress.getLoopbackAddress(), port))
                val answer = DatagramPacket(ByteArray(1500), 1500).also(app::receive)
                assertTrue(answer.data.copyOf(answer.length).has(home.code.toByteArray()))
            }
        }
    }
}
