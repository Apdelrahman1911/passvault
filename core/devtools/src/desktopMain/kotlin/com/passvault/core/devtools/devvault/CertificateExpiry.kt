package com.passvault.core.devtools.devvault

import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

fun certificateExpiry(pem: String): Long {
    require(pem.length <= 64 * 1024)
    val body = requireNotNull(
        Regex("""-----BEGIN CERTIFICATE-----\s+([A-Za-z0-9+/=\r\n]+)\s+-----END CERTIFICATE-----""")
            .matchEntire(pem.trim()),
    ).groupValues[1].filterNot(Char::isWhitespace)
    val der = Base64.getDecoder().decode(body)
    val input = der.inputStream()
    val cert = CertificateFactory.getInstance("X.509").generateCertificate(input) as X509Certificate
    require(input.available() == 0 && cert.encoded.contentEquals(der))
    return cert.notAfter.toInstant().epochSecond
}
