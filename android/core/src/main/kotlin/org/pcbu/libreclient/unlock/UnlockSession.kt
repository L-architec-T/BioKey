package org.pcbu.libreclient.unlock

/**
 * One PC-initiated unlock attempt, whatever carries it: [UnlockTcpSession] normally,
 * [UnlockCastSession] when the router blocks connections between the phone and the PC.
 * Read the challenge, ask the user, then call exactly one of respondSuccess/respondError.
 */
interface UnlockSession : AutoCloseable {
    fun readChallenge(): UnlockChallenge
    fun respondSuccess(unlockToken: String, passwordKey: String)
    fun respondError(errorCode: String)
}
