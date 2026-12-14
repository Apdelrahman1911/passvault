package com.passvault.shared.expansion

internal actual fun createExpansionRecovery(context: ExpansionContext) =
    createMultiplatformExpansionRecovery(context)
internal actual fun platformCertificateExpiry(): CertificateExpiryReader? = null
