package com.passvault.desktop

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.HexFormat

internal class DesktopSshIdentity(val key: String, val comment: String)

internal fun sshIdentity(record: DesktopOperationRecord): DesktopSshIdentity? {
    val ssh = record.ssh?.takeIf { it.privateKey != null && it.passphrase == null }
    val pem = ssh?.publicKey?.withExposed(CharArray::concatToString) ?: return null
    return runCatching {
        val parts = pem.trim().split(Regex("\\s+"), limit = 3)
        require(parts.size >= 2 && parts[0] == "ssh-ed25519")
        rawSshKey(parts[1])
        DesktopSshIdentity(parts[1], record.title.filter { it in ' '..'~' }.take(256))
    }.getOrNull()
}

internal fun signSsh(record: DesktopOperationRecord, key: String, challenge: ByteArray): String? {
    if (sshIdentity(record)?.key != key) return null
    val privateKey = requireNotNull(record.ssh?.privateKey)
    val bytes = privateKey.withExposed {
        val pem = requireNotNull(privatePem.matchEntire(it.concatToString().trim()))
        Base64.getDecoder().decode(pem.groupValues[1].filterNot(Char::isWhitespace))
    }
    return try {
        val factory = KeyFactory.getInstance("Ed25519")
        val signature = Signature.getInstance("Ed25519").run {
            initSign(factory.generatePrivate(PKCS8EncodedKeySpec(bytes)))
            update(challenge)
            sign()
        }
        val publicEncoded = HexFormat.of().parseHex("302a300506032b6570032100") + rawSshKey(key)
        val matches = Signature.getInstance("Ed25519").run {
            initVerify(factory.generatePublic(X509EncodedKeySpec(publicEncoded)))
            update(challenge)
            verify(signature)
        }
        require(matches)
        Base64.getEncoder().encodeToString(signature)
    } finally {
        bytes.fill(0)
    }
}

private val privatePem = Regex("""-----BEGIN PRIVATE KEY-----\s+([A-Za-z0-9+/=\r\n]+)\s+-----END PRIVATE KEY-----""")

internal fun decodeSsh(value: String): ByteArray =
    Base64.getDecoder().decode(value).also { require(Base64.getEncoder().encodeToString(it) == value) }

private fun rawSshKey(key: String): ByteArray {
    val blob = ByteBuffer.wrap(decodeSsh(key))
    require(blob.remaining() == 51 && blob.int == 11)
    val type = ByteArray(11).also { blob.get(it) }
    require(type.decodeToString() == "ssh-ed25519" && blob.int == 32)
    return ByteArray(32).also { blob.get(it) }
}
