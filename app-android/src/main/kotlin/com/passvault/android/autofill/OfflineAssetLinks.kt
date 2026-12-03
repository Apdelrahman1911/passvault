package com.passvault.android.autofill

import androidx.annotation.RequiresApi
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.PublicKey
import java.security.Signature

/** Offline release format: UTF-8 tab-separated rows. Signature covers all bytes, including the header. */
@RequiresApi(26)
internal class OfflineAssetLinks(private val releaseKey: PublicKey, private val minimumVersion: Long) {
    fun authorizes(
        payload: ByteArray, signature: ByteArray, nowSeconds: Long, origin: String, caller: InstalledCaller,
    ): Boolean {
        if (payload.size !in 1..65536 || signature.size !in 1..512 || caller.signers.isEmpty()) return false
        return try {
            val algorithm = if (releaseKey.algorithm == "RSA") "SHA256withRSA" else "SHA256withECDSA"
            val verifier = Signature.getInstance(algorithm)
            verifier.initVerify(releaseKey)
            verifier.update(payload)
            verifier.verify(signature) && matches(payload, nowSeconds, origin, caller)
        } catch (_: java.security.GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: java.nio.charset.CharacterCodingException) {
            false
        }
    }

    private fun matches(payload: ByteArray, nowSeconds: Long, origin: String, caller: InstalledCaller): Boolean {
        val rows = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(payload)).toString().lines()
        val header = rows.first().split('\t')
        require(header.size == 4 && header[0] == "PVDAL1")
        val version = header[1].toLong()
        val issued = header[2].toLong()
        val expires = header[3].toLong()
        val canonical = requireNotNull(AndroidTargetVerifier.canonicalOrigin(origin))
        return version >= minimumVersion && nowSeconds in issued until expires && rows.drop(1).any {
            it.split('\t') == listOf(
                "delegate_permission/common.get_login_creds", canonical, caller.packageName,
                caller.signers.sorted().joinToString(","),
            )
        }
    }
}
