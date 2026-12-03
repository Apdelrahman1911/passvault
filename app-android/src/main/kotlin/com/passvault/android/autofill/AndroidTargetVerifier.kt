package com.passvault.android.autofill

import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import java.net.IDN
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import kotlin.io.encoding.Base64

/** Signers are unpadded base64url SHA-256 digests of the installed DER certificates. */
internal data class InstalledCaller(val packageName: String, val signers: Set<String>) {
    override fun toString() = "InstalledCaller([redacted])"

    fun nativeOrigin(): String? = signers.singleOrNull()?.let { "android:apk-key-hash:$it" }
}

@RequiresApi(26)
internal object AndroidTargetVerifier {
    // Release signer from Google's gpm-passkeys-privileged-apps/apps.json, pinned offline.
    val browserPins = setOf(InstalledCaller("com.android.chrome", setOf("8P1sW0EPJcslw7UzRsiXL64w-O50Ed-RBICtay1g24M")))

    @Suppress("DEPRECATION")
    fun installed(manager: PackageManager, packageName: String): InstalledCaller? {
        val signatures = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo?.apkContentsSigners
            } else {
                manager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        if (signatures.isNullOrEmpty()) return null
        val sha256 = MessageDigest.getInstance("SHA-256")
        val encoder = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
        val signers = signatures.map { encoder.encode(sha256.digest(it.toByteArray())) }
        return InstalledCaller(packageName, signers.toSet())
    }

    fun fillTarget(caller: InstalledCaller, pins: Set<InstalledCaller>, form: ParsedForm): AndroidFillTarget? {
        if (caller.signers.isEmpty()) return null
        val document = form.topLevelOrigin
        return when {
            document != null -> browserOrigin(caller, pins, document, form.origins)
                ?.let { AndroidFillTarget(caller, it) }
            form.origins.isNotEmpty() || pins.any { it.packageName == caller.packageName } -> null
            else -> AndroidFillTarget(caller, null)
        }
    }

    fun browserOrigin(
        caller: InstalledCaller,
        pinnedBrowsers: Set<InstalledCaller>,
        trustedTopLevel: String,
        observations: Collection<String>,
    ): String? {
        if (caller.signers.isEmpty() || caller !in pinnedBrowsers || observations.isEmpty()) return null
        return canonicalOrigin(trustedTopLevel)?.takeIf { origin -> observations.all { canonicalOrigin(it) == origin } }
    }

    /** Accept an origin only. Paths, credentials, escaped authorities and ambiguous ports fail closed. */
    fun canonicalOrigin(value: String): String? {
        return try {
            require(value.length <= 512)
            val uri = URI(value)
            require(uri.scheme.equals("https", true) && uri.rawPath in setOf("", "/"))
            require(uri.rawQuery == null && uri.rawFragment == null)
            canonicalAuthority(requireNotNull(uri.rawAuthority))
        } catch (_: java.net.URISyntaxException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun canonicalAuthority(authority: String): String {
        val host = IDN.toASCII(authority.substringBefore(':'), IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        require(host.isNotEmpty() && !host.endsWith('.') && host.length <= 253)
        val digits = authority.substringAfter(':', "443")
        require(digits.isNotEmpty() && digits.all { it in '0'..'9' })
        val port = digits.toInt()
        require(port in 1..65535)
        return if (port == 443) "https://$host" else "https://$host:$port"
    }
}
