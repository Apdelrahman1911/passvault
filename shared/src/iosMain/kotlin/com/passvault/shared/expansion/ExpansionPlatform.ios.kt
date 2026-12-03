package com.passvault.shared.expansion

internal actual fun createExpansionRecovery(context: ExpansionContext) = ExpansionRecovery()
internal actual fun platformCertificateExpiry(): CertificateExpiryReader? = null
