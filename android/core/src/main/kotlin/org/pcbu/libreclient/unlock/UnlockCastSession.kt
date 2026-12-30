package org.pcbu.libreclient.unlock

import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlinx.serialization.Serializable
import org.pcbu.libreclient.protocol.model.PcbuJson

/**
 * Unlock by multicast, for routers that no longer let the phone connect to the PC while broadcasts
 * still get through. Packet format, messages and security rules: see UnlockCast.h (pcbu-desktop).
 * Same challenge/response as [UnlockTcpSession]; the PC's token, drawn for this one attempt, is
 * what makes recorded packets worthless.
 *
 * Owns [socket], already bound to the PC's unlock port, and closes it.
 */
class UnlockCastSession private constructor(
    private val socket: MulticastSocket,
    private val port: Int,
    private val key: SecretKeySpec,
    private val questionHead: ByteArray,
    private val replyHead: ByteArray,
) : UnlockSession {

    @Serializable
    private data class Message(
        val op: String,
        val token: String = "",
        val error: String = "",
        val passwordKey: String = "",
        val protoVersion: String = "",
        val user: String = "",
        val program: String = "",
    )

    private val group = InetAddress.getByName(GROUP)
    private lateinit var challenge: UnlockChallenge
    @Volatile private var waiting = false

    override fun readChallenge(): UnlockChallenge = challenge

    override fun respondSuccess(unlockToken: String, passwordKey: String) =
        answer(Message("answer", token = unlockToken, passwordKey = passwordKey))

    override fun respondError(errorCode: String) =
        answer(Message("answer", token = challenge.unlockToken, error = errorCode))

    override fun close() {
        waiting = false
        socket.close()
    }

    private fun answer(message: Message) {
        waiting = false
        exchange(message, "done", ANSWER_TIMEOUT_MS)
            ?: throw UnlockSessionError.Network(IOException("no acknowledgement from the PC"))
    }

    /** Tells the PC, while the user is being asked, that its request did arrive. */
    private fun keepWaiting() {
        waiting = true
        thread(isDaemon = true, name = "biokey-cast") {
            while (waiting) {
                runCatching { send(Message("wait", token = challenge.unlockToken)) }
                Thread.sleep(WAIT_REPEAT_MS)
            }
        }
    }

    private fun send(message: Message) {
        val packet = seal(questionHead, key, PcbuJson.encodeToString(Message.serializer(), message))
        socket.send(DatagramPacket(packet, packet.size, group, port))
    }

    /** Repeats [message] until the PC replies [expected]; null after [timeoutMs]. */
    private fun exchange(message: Message, expected: String, timeoutMs: Long): Message? {
        val buffer = ByteArray(MAX_PACKET)
        val end = System.nanoTime() + timeoutMs * 1_000_000
        var again = System.nanoTime()
        try {
            while (true) {
                val now = System.nanoTime()
                if (now >= end) return null
                if (now >= again) {
                    send(message)
                    again = now + REPEAT_MS * 1_000_000
                }
                socket.soTimeout = ((minOf(again, end) - now) / 1_000_000).toInt().coerceAtLeast(1)
                val received = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(received)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val packet = received.data.copyOf(received.length)
                if (packet.size <= HEAD_SIZE || !packet.copyOf(HEAD_SIZE).contentEquals(replyHead)) continue
                // Not decipherable or not a message: not from the paired PC, keep listening.
                val reply = runCatching { PcbuJson.decodeFromString(Message.serializer(), open(packet, key)) }.getOrNull()
                if (reply?.op == expected) return reply
            }
        } catch (e: IOException) {
            throw UnlockSessionError.Network(e)
        }
    }

    companion object {
        const val GROUP = "224.0.0.251"
        private val MAGIC = "BIOK1".toByteArray()
        private const val HEAD_SIZE = 5 + 1 + 16 + 16
        private const val NONCE_SIZE = 12
        private const val MAX_PACKET = 4096
        private const val REPEAT_MS = 400L
        private const val WAIT_REPEAT_MS = 2_000L
        private const val ANSWER_TIMEOUT_MS = 5_000L

        /** Blocking. Throws [UnlockSessionError.Network] if the PC does not answer: too old, or out of reach. */
        fun open(
            socket: MulticastSocket,
            card: NetworkInterface,
            port: Int,
            deviceId: String,
            encKey: String,
            timeoutMs: Long,
        ): UnlockCastSession {
            val tail = sha256(deviceId).copyOf(16) + ByteArray(16).also(SecureRandom()::nextBytes)
            val session = UnlockCastSession(
                socket, port, SecretKeySpec(sha256(encKey + "biokey-cast"), "AES"),
                questionHead = MAGIC + 'Q'.code.toByte() + tail,
                replyHead = MAGIC + 'R'.code.toByte() + tail,
            )
            try {
                socket.networkInterface = card
                socket.timeToLive = 1
                socket.joinGroup(InetSocketAddress(session.group, port), card)
                val reply = session.exchange(Message("hello"), "challenge", timeoutMs)
                    ?: throw IOException("no reply by broadcast")
                session.challenge = UnlockChallenge(reply.user, reply.program, reply.token, reply.protoVersion)
                session.keepWaiting()
                return session
            } catch (e: Exception) {
                session.close()
                throw e as? UnlockSessionError ?: UnlockSessionError.Network(e)
            }
        }

        private fun sha256(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

        internal fun seal(head: ByteArray, key: SecretKeySpec, json: String): ByteArray {
            val nonce = ByteArray(NONCE_SIZE).also(SecureRandom()::nextBytes)
            return head + nonce + cipher(Cipher.ENCRYPT_MODE, key, nonce, head).doFinal(json.toByteArray())
        }

        @Throws(GeneralSecurityException::class)
        internal fun open(packet: ByteArray, key: SecretKeySpec): String {
            val body = packet.copyOfRange(HEAD_SIZE, packet.size)
            return String(
                cipher(Cipher.DECRYPT_MODE, key, body.copyOf(NONCE_SIZE), packet.copyOf(HEAD_SIZE))
                    .doFinal(body, NONCE_SIZE, body.size - NONCE_SIZE),
            )
        }

        private fun cipher(mode: Int, key: SecretKeySpec, nonce: ByteArray, head: ByteArray): Cipher =
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, key, GCMParameterSpec(128, nonce))
                updateAAD(head)
            }
    }
}
