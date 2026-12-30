package org.pcbu.libreclient.unlock

import java.io.File
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.pcbu.libreclient.protocol.model.UnlockErrors

/**
 * [UnlockCastSession] against the real pcbu_auth of pcbu-desktop, whose path is given by the
 * BIOKEY_PCBU_AUTH environment variable (skipped without it, or without bubblewrap and a network
 * card). Run them with tools/interop_harness/cast_tests.sh.
 */
class UnlockCastSessionTest {
    private val pcbuAuth = System.getenv("BIOKEY_PCBU_AUTH")
    private val harness = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .map { File(it, "tools/interop_harness") }.firstOrNull { it.isDirectory }
    private val card = NetworkInterface.getNetworkInterfaces().toList().firstOrNull { card ->
        card.isUp && !card.isLoopback && card.supportsMulticast() && card.hardwareAddress != null &&
            card.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
    }
    private val pcPort = ServerSocket(0).use { it.localPort }
    private val deviceId = "cast-test-device"
    private val encKey = "k".repeat(40) + "\$é"

    @BeforeEach
    fun requirements() = assumeTrue(pcbuAuth != null && harness != null && card != null && File("/usr/bin/bwrap").exists())

    private inner class Pc : AutoCloseable {
        private val process = ProcessBuilder(
            "python3", "run_real_pcbu_auth.py", pcbuAuth, pcPort.toString(), deviceId, encKey, "password-key",
        ).directory(harness).redirectErrorStream(true).start()

        fun result(seconds: Long = 15): Pair<Int, String> {
            assertTrue(process.waitFor(seconds, TimeUnit.SECONDS), "pcbu_auth still running")
            return process.exitValue() to process.inputStream.bufferedReader().readText()
        }

        val running get() = process.isAlive
        override fun close() { process.destroy() }
    }

    private fun socket() = MulticastSocket(null as SocketAddress?).apply {
        reuseAddress = true
        bind(InetSocketAddress(pcPort))
    }

    private fun open(key: String = encKey, timeoutMs: Long = 10_000) =
        UnlockCastSession.open(socket(), card!!, pcPort, deviceId, key, timeoutMs)

    @Test
    fun `the PC unlocks with the password key received by multicast`() {
        Pc().use { pc ->
            open().use { session ->
                val challenge = session.readChallenge()
                assertEquals("biokeytest", challenge.user)
                assertEquals(64, challenge.unlockToken.length)
                Thread.sleep(3_000) // the user takes their time
                session.respondSuccess(challenge.unlockToken, "password-key")
            }
            val (code, output) = pc.result()
            assertEquals(0, code, output)
        }
    }

    @Test
    fun `a refusal stops the PC at once`() {
        Pc().use { pc ->
            open().use { it.readChallenge(); it.respondError(UnlockErrors.CANCEL) }
            val (code, output) = pc.result(5)
            assertEquals(1, code, output)
            assertTrue("EXIT 1" in output, output) // CANCELED
        }
    }

    @Test
    fun `a phone with another key gets nothing, and does not disturb the real one`() {
        Pc().use { pc ->
            assertThrows(UnlockSessionError.Network::class.java) { open(key = "another key", timeoutMs = 3_000) }
            assertTrue(pc.running)
            open().use { it.respondSuccess(it.readChallenge().unlockToken, "password-key") }
            val (code, output) = pc.result()
            assertEquals(0, code, output)
        }
    }

    @Test
    fun `recorded packets are worthless for the next unlock`() {
        val recorded = mutableListOf<ByteArray>()
        socket().use { spy ->
            spy.joinGroup(InetSocketAddress(InetAddress.getByName(UnlockCastSession.GROUP), pcPort), card)
            Pc().use { pc ->
                open().use { it.respondSuccess(it.readChallenge().unlockToken, "password-key") }
                assertEquals(0, pc.result().first)
            }
            spy.soTimeout = 200
            try {
                while (true) {
                    val packet = DatagramPacket(ByteArray(4096), 4096)
                    spy.receive(packet)
                    recorded += packet.data.copyOf(packet.length)
                }
            } catch (_: SocketTimeoutException) {
            }
        }
        assertTrue(recorded.any { it[5] == 'Q'.code.toByte() } && recorded.any { it[5] == 'R'.code.toByte() })
        assertTrue(recorded.none { "password-key" in String(it, Charsets.ISO_8859_1) })

        Pc().use { pc ->
            open().use { session -> // the PC is listening for sure
                MulticastSocket().use { attacker ->
                    attacker.networkInterface = card
                    repeat(3) {
                        for (packet in recorded + byteArrayOf(1) + ByteArray(2_000)) {
                            attacker.send(DatagramPacket(packet, packet.size, InetAddress.getByName(UnlockCastSession.GROUP), pcPort))
                        }
                    }
                }
                Thread.sleep(1_500)
                assertTrue(pc.running, "a recorded packet ended the unlock")
                session.respondSuccess(session.readChallenge().unlockToken, "password-key")
            }
            assertEquals(0, pc.result().first)
        }
    }
}
