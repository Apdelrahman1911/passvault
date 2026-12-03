package com.passvault.core.security.hardware

import com.passvault.core.crypto.CryptoEngine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class HardwareCapability { READY, UNAVAILABLE, PERMISSION_NEEDED, KEY_REQUIRED, UNSUPPORTED_EXTENSION }

class HardwareKeyCredential(val id: String, val relyingParty: String, val prfInput: ByteArray) {
    init {
        require(id.isNotBlank() && relyingParty.isNotBlank() && prfInput.size == 32)
    }

    override fun toString() = "HardwareKeyCredential([REDACTED])"
}

/** Adapter verifies RP, origin, UV, UP, challenge and signature before returning the owned 32-byte PRF output. */
interface Fido2HmacSecretAdapter {
    fun capability(): HardwareCapability
    suspend fun verifiedPrf(credential: HardwareKeyCredential, challenge: ByteArray): ByteArray
}

class HardwareKeyPolicy(
    private val adapter: Fido2HmacSecretAdapter,
    private val crypto: CryptoEngine,
    private val authorizeChange: suspend (target: String) -> Unit,
) {
    private val credentials = mutableMapOf<String, HardwareKeyCredential>()
    private val mutex = Mutex()

    fun capability() = adapter.capability()

    suspend fun enrolledIds(): Set<String> = mutex.withLock { credentials.keys.toSet() }

    suspend fun enroll(id: String, relyingParty: String) = mutex.withLock {
        authorizeChange(enrollmentTarget(id, relyingParty))
        require(id !in credentials && credentials.size < 16)
        val credential = HardwareKeyCredential(id, relyingParty, crypto.generateRandom(32).getOrThrow())
        val first = assertCredential(credential)
        try {
            val second = assertCredential(credential)
            try {
                check(crypto.constantTimeEquals(first, second))
            } finally {
                second.fill(0)
            }
            credentials[id] = credential
        } finally {
            first.fill(0)
        }
    }

    suspend fun revoke(id: String) = mutex.withLock {
        authorizeChange(revocationTarget(id))
        require(id in credentials && credentials.size > 1) { "A backup hardware key is required" }
        credentials.remove(id)?.prfInput?.fill(0)
    }

    suspend fun deriveUnlockKey(id: String, masterKek: ByteArray): ByteArray = mutex.withLock {
        require(masterKek.size == 32)
        val prf = assertCredential(requireNotNull(credentials[id]) { "Hardware credential unavailable" })
        try {
            crypto.deriveSubkey(masterKek, "PV-HARDWARE-1:" + prf.toHexString()).getOrThrow()
        } finally {
            prf.fill(0)
        }
    }

    private suspend fun assertCredential(credential: HardwareKeyCredential): ByteArray {
        check(adapter.capability() == HardwareCapability.READY)
        val challenge = crypto.generateRandom(32).getOrThrow()
        return try {
            adapter.verifiedPrf(credential, challenge).also {
                if (it.size != 32) {
                    it.fill(0)
                    error("Invalid hardware response")
                }
            }
        } finally {
            challenge.fill(0)
        }
    }

    companion object {
        fun enrollmentTarget(id: String, relyingParty: String) = "enroll:${id.length}:$id:$relyingParty"
        fun revocationTarget(id: String) = "revoke:$id"
    }
}
