package com.passvault.core.passkeys

// Fail closed until the native CryptoKit adapter and suffix data are wired into the provider target.
internal actual fun isPublicSuffix(domain: String) = true
internal actual fun registrableDomain(domain: String): String? = null

actual object PasskeySigner : SigningBackend {
    override fun supports(algorithm: Algorithm) = false
    override fun generate(algorithm: Algorithm): GeneratedKey = unavailable()
    override fun sign(algorithm: Algorithm, key: SigningKey, message: ByteArray): ByteArray = unavailable()
    internal actual fun validateSoftwareKey(key: GeneratedKey) = false
    actual fun sha256(bytes: ByteArray): ByteArray = unavailable()
    actual fun randomId(): ByteArray = unavailable()
    private fun unavailable(): Nothing = error("Native passkeys unavailable")
}
