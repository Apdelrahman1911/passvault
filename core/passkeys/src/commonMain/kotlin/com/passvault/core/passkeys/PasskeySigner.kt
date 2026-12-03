package com.passvault.core.passkeys

enum class PasskeyKeyKind { SOFTWARE, HARDWARE_BOUND }

sealed class SigningKey(val kind: PasskeyKeyKind) {
    class Software(val pkcs8: ByteArray) : SigningKey(PasskeyKeyKind.SOFTWARE)
    class Hardware(val handle: String) : SigningKey(PasskeyKeyKind.HARDWARE_BOUND)
    final override fun toString() = "SigningKey([redacted])"
}

class GeneratedKey(val publicKey: CosePublicKey, val privateKey: SigningKey)

interface SigningBackend {
    fun supports(algorithm: Algorithm): Boolean
    fun generate(algorithm: Algorithm): GeneratedKey
    fun sign(algorithm: Algorithm, key: SigningKey, message: ByteArray): ByteArray
}

expect object PasskeySigner : SigningBackend {
    internal fun validateSoftwareKey(key: GeneratedKey): Boolean
    fun sha256(bytes: ByteArray): ByteArray
    fun randomId(): ByteArray
}
