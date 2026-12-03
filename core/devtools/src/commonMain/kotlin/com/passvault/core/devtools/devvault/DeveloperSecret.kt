package com.passvault.core.devtools.devvault

sealed class DeveloperSecret {
    final override fun toString() = "[redacted developer secret]"

    class SshKey(val publicKey: ByteArray, val privateKey: ByteArray) : DeveloperSecret()
    class ApiToken(val value: CharArray, val issuer: String) : DeveloperSecret()
    class EnvironmentProfile(val references: Map<String, String>) : DeveloperSecret()
    class DatabaseConnection(val endpoint: String, val user: String, val password: CharArray) : DeveloperSecret()
    class Certificate(val pem: String) : DeveloperSecret()
    class PgpKey(val publicPacket: ByteArray, val privatePacket: ByteArray) : DeveloperSecret()
    class CloudCredential(val provider: String, val accessId: String, val secret: CharArray) : DeveloperSecret()
}

enum class Reminder { OVERDUE, CRITICAL_7D, WARNING_30D, OK }

fun reminder(nowSeconds: Long, expirySeconds: Long?, rotationSeconds: Long? = null): Reminder {
    val deadline = listOfNotNull(expirySeconds, rotationSeconds).minOrNull() ?: return Reminder.OK
    return when {
        deadline <= nowSeconds -> Reminder.OVERDUE
        deadline.toDouble() - nowSeconds <= 7 * 86_400 -> Reminder.CRITICAL_7D
        deadline.toDouble() - nowSeconds <= 30 * 86_400 -> Reminder.WARNING_30D
        else -> Reminder.OK
    }
}

data class RotationDeadline(val itemId: String, val expirySeconds: Long?, val rotationSeconds: Long?)
data class ExpirationNotice(val itemId: String, val severity: Reminder)

fun scanExpirations(nowSeconds: Long, deadlines: Iterable<RotationDeadline>): List<ExpirationNotice> =
    deadlines.map { ExpirationNotice(it.itemId, reminder(nowSeconds, it.expirySeconds, it.rotationSeconds)) }
        .sortedWith(compareBy(ExpirationNotice::severity, ExpirationNotice::itemId))
