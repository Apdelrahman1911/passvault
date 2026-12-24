package com.passvault.android.credentials

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.pm.PackageManager
import android.credentials.CreateCredentialResponse
import android.credentials.Credential
import android.credentials.GetCredentialResponse
import android.os.Bundle
import androidx.annotation.RequiresApi
import com.passvault.android.R
import com.passvault.android.autofill.AndroidTargetVerifier
import com.passvault.android.autofill.OfflineAssetLinks
import com.passvault.android.autofill.isolateProviderLabel
import com.passvault.android.autofill.promptVaultPassword
import com.passvault.core.database.repository.VaultSessionManager
import com.passvault.core.domain.provider.RevocationGenerationTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.security.cert.CertificateFactory
import kotlin.coroutines.resume

@RequiresApi(34)
internal class AndroidPasskeys(
    private val app: Context,
    private val vault: VaultSessionManager,
    private val port: AndroidPasskeyPort,
    private val generations: RevocationGenerationTracker,
) {
    suspend fun get(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller, data: Bundle,
    ): GetCredentialResponse? {
        val response = invoke(activity, ticket, caller, data) ?: return null
        return GetCredentialResponse(Credential(PUBLIC_KEY, Bundle().apply {
            putString("androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON", response)
        }))
    }

    suspend fun create(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller, data: Bundle,
    ): CreateCredentialResponse? {
        val response = invoke(activity, ticket, caller, data) ?: return null
        return CreateCredentialResponse(Bundle().apply {
            putString("androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON", response)
        })
    }

    private suspend fun invoke(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller, data: Bundle,
    ): String? {
        require(ticket.session.isNotEmpty())
        val generation = generations.generation
        val raw = requireNotNull(data.getString("androidx.credentials.BUNDLE_KEY_REQUEST_JSON"))
        val request = AndroidPasskeyRequest.parse(raw, ticket.creating)
        val origin = requireNotNull(caller.origin)
        val hash = clientDataHash(data)
        val associatedRp = if (origin.startsWith("https://")) {
            require(hash != null && caller.installed in AndroidTargetVerifier.browserPins)
            require(browserRpMatches(origin, request.rp))
            null
        } else {
            require(hash == null && origin == caller.installed.nativeOrigin())
            require(withContext(Dispatchers.IO) { authorizedDal(request.rp, caller) })
            request.rp
        }
        val rpLabel = isolateProviderLabel(request.rp)
        val password = promptVaultPassword(activity, activity.getString(R.string.provider_verify_rp, rpLabel))
            ?: return null
        try { require(vault.matchesMasterPassword(password)) } finally { password.clear() }
        return port.transact(request, request.ceremony(origin, hash, associatedRp), ticket.session, generation) {
            choosePasskey(activity, rpLabel, it)
        }
    }

    private suspend fun choosePasskey(activity: Activity, rpLabel: String, users: List<ByteArray>): Int? =
        suspendCancellableCoroutine { continuation ->
            val entries = users.map {
                activity.getString(R.string.provider_passkey_account, isolateProviderLabel(encode(it)))
            }.toTypedArray()
            val dialog = AlertDialog.Builder(activity)
                .setTitle(activity.getString(R.string.provider_select_passkey, rpLabel))
                .setItems(entries) { _, index -> if (continuation.isActive) continuation.resume(index) }
                .setNegativeButton(android.R.string.cancel) { _, _ ->
                    if (continuation.isActive) continuation.resume(null)
                }
                .setOnCancelListener { if (continuation.isActive) continuation.resume(null) }
                .show()
            continuation.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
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
