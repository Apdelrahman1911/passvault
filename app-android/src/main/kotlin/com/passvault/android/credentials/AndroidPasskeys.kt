package com.passvault.android.credentials

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.credentials.CreateCredentialResponse
import android.credentials.Credential
import android.credentials.GetCredentialResponse
import android.os.Bundle
import androidx.annotation.RequiresApi
import com.passvault.android.autofill.OfflineAssetLinks
import com.passvault.android.autofill.promptVaultPassword
import com.passvault.core.database.repository.VaultSessionManager
import org.json.JSONObject
import java.net.URI
import java.security.cert.CertificateFactory

/** Adapter contract for the vault-scoped passkey engine. The hash is already SHA-256, not clientDataJSON. */
internal interface AndroidPasskeyPort {
    suspend fun transact(ceremony: AndroidCeremony): String
}

internal class AndroidCeremony(
    val creating: Boolean, val origin: String, val rpId: String, val requestJson: String,
    val clientDataHash: ByteArray?, val session: String, val operationId: String,
)

@RequiresApi(34)
internal class AndroidPasskeys(
    private val app: Context,
    private val vault: VaultSessionManager,
    private val port: AndroidPasskeyPort,
) {
    suspend fun get(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller, data: Bundle,
    ): GetCredentialResponse {
        val response = invoke(activity, ticket, caller, data)
        return GetCredentialResponse(Credential(PUBLIC_KEY, Bundle().apply {
            putString("androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON", response)
        }))
    }

    suspend fun create(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller, data: Bundle,
    ): CreateCredentialResponse {
        val response = invoke(activity, ticket, caller, data)
        return CreateCredentialResponse(Bundle().apply {
            putString("androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON", response)
        })
    }

    private suspend fun invoke(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller, data: Bundle,
    ): String {
        val raw = requireNotNull(data.getString("androidx.credentials.BUNDLE_KEY_REQUEST_JSON"))
        require(raw.length in 1..65536)
        val json = JSONObject(raw)
        require(!json.optBoolean("crossOrigin"))
        val origin = requireNotNull(caller.origin)
        val rp = if (ticket.creating) json.getJSONObject("rp").getString("id") else json.getString("rpId")
        require(rp.length in 1..253 && rp.matches(Regex("[a-z0-9.-]+")))
        val hash = clientDataHash(data)
        if (origin.startsWith("https://")) {
            val host = requireNotNull(URI(origin).host)
            require(hash != null && (host == rp || host.endsWith(".$rp")))
        } else {
            require(origin == caller.installed.nativeOrigin() && authorizedDal(rp, caller))
        }
        val password = requireNotNull(promptVaultPassword(activity, "Verify for $rp"))
        try { require(vault.matchesMasterPassword(password)) } finally { password.clear() }
        return port.transact(AndroidCeremony(ticket.creating, origin, rp, raw, hash, ticket.session, ticket.handle))
    }

    private fun authorizedDal(rp: String, caller: CredentialCaller): Boolean = runCatching {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val der = requireNotNull(info.signingInfo).apkContentsSigners.single().toByteArray()
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
        val verifier = OfflineAssetLinks(certificate.publicKey, 1)
        val payload = app.assets.open("provider/asset-links.tsv").use { it.readBytes() }
        val signature = app.assets.open("provider/asset-links.sig").use { it.readBytes() }
        verifier.authorizes(payload, signature, System.currentTimeMillis() / 1000, "https://$rp", caller.installed)
    }.getOrDefault(false)
}
