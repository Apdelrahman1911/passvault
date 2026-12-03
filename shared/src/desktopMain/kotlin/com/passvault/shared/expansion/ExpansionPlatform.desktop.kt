package com.passvault.shared.expansion

import com.passvault.core.devtools.devvault.certificateExpiry
import java.security.cert.CertificateException

internal actual fun platformCertificateExpiry(): CertificateExpiryReader? = CertificateExpiryReader { pem ->
    try {
        certificateExpiry(pem.toStringUnsafe()) * 1000L
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: CertificateException) {
        null
    }
}
