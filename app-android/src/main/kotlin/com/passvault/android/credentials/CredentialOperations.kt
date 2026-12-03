package com.passvault.android.credentials

import android.app.Activity
import android.app.PendingIntent
import android.app.slice.Slice
import android.content.Context
import android.credentials.CreateCredentialResponse
import android.credentials.GetCredentialResponse
import android.os.Bundle
import android.os.SystemClock
import android.service.credentials.CallingAppInfo
import androidx.annotation.RequiresApi
import com.passvault.android.autofill.AndroidTargetVerifier
import com.passvault.android.autofill.InstalledCaller
import com.passvault.android.autofill.OneUseRequests
import java.security.MessageDigest
import kotlin.io.encoding.Base64

internal data class CredentialCaller(val installed: InstalledCaller, val origin: String?)

@RequiresApi(34)
internal fun Context.verify(info: CallingAppInfo, pins: Set<InstalledCaller>): CredentialCaller? {
    val installed = AndroidTargetVerifier.installed(packageManager, info.packageName) ?: return null
    val digest = MessageDigest.getInstance("SHA-256")
    val encoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
    val reported = info.signingInfo.apkContentsSigners.map {
        encoder.encode(digest.digest(it.toByteArray()))
    }.toSet()
    val origin = info.origin
    return if (reported != installed.signers) null else if (origin == null) {
        CredentialCaller(installed, installed.nativeOrigin())
    } else {
        AndroidTargetVerifier.browserOrigin(installed, pins, origin, listOf(origin))
            ?.let { CredentialCaller(installed, it) }
    }
}

internal class CredentialTicket(
    val caller: CredentialCaller?,
    val type: String,
    val creating: Boolean,
    val candidate: Bundle,
    val session: String,
    val handle: String,
    val optionId: String?,
    val unlockOptions: List<Pair<String, String>> = emptyList(),
)

@RequiresApi(34)
internal interface CredentialVault {
    val browserPins: Set<InstalledCaller>
    suspend fun session(): String
    /** Candidate lookup must enforce option filters, DAL/RP association and lock state without revealing secrets. */
    suspend fun choices(caller: CredentialCaller?, type: String, constraints: Bundle, create: Boolean): List<String>
    fun presentation(ticket: CredentialTicket, pending: PendingIntent): Slice
    /** Verify final options against the bound candidate and obtain fresh, request-specific user verification. */
    suspend fun get(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller,
        data: Bundle, clientDataHash: ByteArray?,
    ): GetCredentialResponse?
    suspend fun create(
        activity: Activity, ticket: CredentialTicket, caller: CredentialCaller,
        data: Bundle, clientDataHash: ByteArray?,
    ): CreateCredentialResponse?
    fun revoke(caller: CredentialCaller?)
}

internal val credentialRequests = OneUseRequests<CredentialTicket>(SystemClock::elapsedRealtime)
internal const val UNLOCK = "passvault.unlock"
internal const val PUBLIC_KEY = "androidx.credentials.TYPE_PUBLIC_KEY_CREDENTIAL"
private const val HASH = "androidx.credentials.BUNDLE_KEY_CLIENT_DATA_HASH"

internal fun clientDataHash(data: Bundle): ByteArray? =
    if (data.containsKey(HASH)) {
        preserveClientDataHash(requireNotNull(data.getByteArray(HASH)))
    } else null

internal fun preserveClientDataHash(hash: ByteArray): ByteArray {
    require(hash.size == 32)
    return hash.copyOf()
}
