package com.passvault.shared.expansion

import com.passvault.core.domain.model.SensitiveText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Host adapter owns reauthentication and VEK leases. Returned codes are caller-owned. */
internal interface RecoveryKitAccess {
    suspend fun activeFingerprint(): String?
    suspend fun generate(): SensitiveText
    suspend fun verify(code: CharArray): Boolean
    suspend fun revoke()
}

internal class RecoveryKitController(private val access: RecoveryKitAccess) {
    suspend fun fingerprint(): String? = access.activeFingerprint()
    suspend fun generate(): SensitiveText = access.generate()
    suspend fun verify(code: SensitiveText): Boolean = code.withExposed { access.verify(it) }
    suspend fun revoke() = access.revoke()
}

internal enum class EmergencyStatus { Enrolled, Requested, Released, Denied, Revoked, Cancelled }

internal data class EmergencyContact(
    val id: String,
    val fingerprint: String,
    val waitingDays: Int,
    val status: EmergencyStatus,
    val deadlineMillis: Long? = null,
) {
    fun remaining(nowMillis: Long): Duration? = deadlineMillis
        ?.takeIf { status == EmergencyStatus.Requested }
        ?.let { (it - nowMillis).coerceAtLeast(0).milliseconds }
}

/** Hosts verify the contact key/request and enforce action-specific reauthentication. */
internal interface EmergencyAccess {
    suspend fun contacts(): List<EmergencyContact>
    suspend fun enroll(publicKey: String, waitingDays: Int)
    suspend fun request(id: String)
    /** Returns a sealed, recipient-bound release envelope for delivery to the contact. */
    suspend fun release(id: String, approveNow: Boolean): String
    suspend fun deny(id: String)
    suspend fun cancel(id: String)
    suspend fun revoke(id: String)
}

internal class EmergencyAccessController(private val access: EmergencyAccess) : EmergencyAccess by access {
    override suspend fun enroll(publicKey: String, waitingDays: Int) {
        require(publicKey.isNotBlank() && publicKey.length <= 256 && waitingDays in 1..30)
        access.enroll(publicKey, waitingDays)
    }
}
