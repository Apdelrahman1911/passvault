package com.passvault.core.domain.item

import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.TotpConfiguration
import kotlin.time.Instant

/** Secret fields are owned by the caller and follow the SensitiveText clearing contract. */
sealed class ItemPayload(val type: VaultItemType) {
    final override fun toString(): String = "ItemPayload([REDACTED])"

    class Login(
        val username: SensitiveText? = null,
        val email: SensitiveText? = null,
        val password: SensitiveText? = null,
        val urls: List<SensitiveText>,
        val otp: TotpConfiguration? = null,
    ) : ItemPayload(VaultItemType.LOGIN)

    class CreditCard(
        val card: CardDetails,
    ) : ItemPayload(VaultItemType.CREDIT_CARD)

    class DebitCard(
        val card: CardDetails,
    ) : ItemPayload(VaultItemType.DEBIT_CARD)

    class SecureNote(
        val text: SensitiveText,
    ) : ItemPayload(VaultItemType.SECURE_NOTE)

    class Identity(
        val fullName: SensitiveText? = null,
        val address: SensitiveText? = null,
        val email: SensitiveText? = null,
        val phone: SensitiveText? = null,
        val nationalId: SensitiveText? = null,
    ) : ItemPayload(VaultItemType.IDENTITY)

    class Passport(
        val holder: SensitiveText? = null,
        val number: SensitiveText? = null,
        val country: SensitiveText? = null,
        val issued: SensitiveText? = null,
        val birthDate: SensitiveText? = null,
    ) : ItemPayload(VaultItemType.PASSPORT)

    class DriversLicense(
        val holder: SensitiveText? = null,
        val number: SensitiveText? = null,
        val jurisdiction: SensitiveText? = null,
        val classes: List<SensitiveText>,
    ) : ItemPayload(VaultItemType.DRIVERS_LICENSE)

    class SshKey(
        val publicKey: SensitiveText? = null,
        val privateKey: SensitiveText? = null,
        val hardwareRef: SensitiveText? = null,
        val passphrase: SensitiveText? = null,
    ) : ItemPayload(VaultItemType.SSH_KEY) {
        init {
            require(privateKey == null || hardwareRef == null)
        }
    }

    class ApiKey(
        val service: SensitiveText? = null,
        val key: SensitiveText? = null,
        val endpoint: SensitiveText? = null,
        val scopes: List<SensitiveText>,
    ) : ItemPayload(VaultItemType.API_KEY)

    class WiFiCredential(
        val ssid: SensitiveText? = null,
        val security: SensitiveText? = null,
        val identity: SensitiveText? = null,
        val password: SensitiveText? = null,
        val hidden: Boolean? = null,
    ) : ItemPayload(VaultItemType.WIFI_CREDENTIAL)

    class DatabaseCredential(
        val engine: SensitiveText? = null,
        val host: SensitiveText? = null,
        val port: Int? = null,
        val database: SensitiveText? = null,
        val user: SensitiveText? = null,
        val password: SensitiveText? = null,
        val uri: SensitiveText? = null,
    ) : ItemPayload(VaultItemType.DATABASE_CREDENTIAL) {
        init {
            require(port == null || port in 1..MAX_PORT)
        }
    }

    class ServerCredential(
        val host: SensitiveText? = null,
        val port: Int? = null,
        val protocol: SensitiveText? = null,
        val user: SensitiveText? = null,
        val password: SensitiveText? = null,
        val sshItem: CredentialId? = null,
    ) : ItemPayload(VaultItemType.SERVER_CREDENTIAL) {
        init {
            require(port == null || port in 1..MAX_PORT)
        }
    }

    class LicenseKey(
        val product: SensitiveText? = null,
        val license: SensitiveText? = null,
        val owner: SensitiveText? = null,
        val seats: Int? = null,
    ) : ItemPayload(VaultItemType.LICENSE_KEY)

    class RecoveryCodes(
        val service: SensitiveText? = null,
        val codes: List<RecoveryCode>,
    ) : ItemPayload(VaultItemType.RECOVERY_CODES)

    class BankAccount(
        val holder: SensitiveText? = null,
        val bank: SensitiveText? = null,
        val account: SensitiveText? = null,
        val routing: SensitiveText? = null,
        val iban: SensitiveText? = null,
        val bic: SensitiveText? = null,
    ) : ItemPayload(VaultItemType.BANK_ACCOUNT)

    class EncryptedFile(
        val files: List<AttachmentId>,
    ) : ItemPayload(VaultItemType.ENCRYPTED_FILE)

    class Certificate(
        val chainPem: SensitiveText? = null,
        val privatePem: SensitiveText? = null,
        val hardwareRef: SensitiveText? = null,
        val issuer: SensitiveText? = null,
        val serial: SensitiveText? = null,
    ) : ItemPayload(VaultItemType.CERTIFICATE) {
        init {
            require(privatePem == null || hardwareRef == null)
        }
    }

    class CustomTemplate(
        val templateId: String,
        val templateRevision: String,
    ) : ItemPayload(VaultItemType.CUSTOM_TEMPLATE)

    /** Clears all mutable secrets owned by this body. */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun clear() {
        when (this) {
            is Login -> {
                username?.clear()
                email?.clear()
                password?.clear()
                urls.forEach(SensitiveText::clear)
                otp?.clear()
            }
            is CreditCard -> {
                card.clear()
            }
            is DebitCard -> {
                card.clear()
            }
            is SecureNote -> {
                text.clear()
            }
            is Identity -> {
                fullName?.clear()
                address?.clear()
                email?.clear()
                phone?.clear()
                nationalId?.clear()
            }
            is Passport -> {
                holder?.clear()
                number?.clear()
                country?.clear()
                issued?.clear()
                birthDate?.clear()
            }
            is DriversLicense -> {
                holder?.clear()
                number?.clear()
                jurisdiction?.clear()
                classes.forEach(SensitiveText::clear)
            }
            is SshKey -> {
                publicKey?.clear()
                privateKey?.clear()
                hardwareRef?.clear()
                passphrase?.clear()
            }
            is ApiKey -> {
                service?.clear()
                key?.clear()
                endpoint?.clear()
                scopes.forEach(SensitiveText::clear)
            }
            is WiFiCredential -> {
                ssid?.clear()
                security?.clear()
                identity?.clear()
                password?.clear()
            }
            is DatabaseCredential -> {
                engine?.clear()
                host?.clear()
                database?.clear()
                user?.clear()
                password?.clear()
                uri?.clear()
            }
            is ServerCredential -> {
                host?.clear()
                protocol?.clear()
                user?.clear()
                password?.clear()
            }
            is LicenseKey -> {
                product?.clear()
                license?.clear()
                owner?.clear()
            }
            is RecoveryCodes -> {
                service?.clear()
                codes.forEach { it.value.clear() }
            }
            is BankAccount -> {
                holder?.clear()
                bank?.clear()
                account?.clear()
                routing?.clear()
                iban?.clear()
                bic?.clear()
            }
            is EncryptedFile -> Unit
            is Certificate -> {
                chainPem?.clear()
                privatePem?.clear()
                hardwareRef?.clear()
                issuer?.clear()
                serial?.clear()
            }
            is CustomTemplate -> Unit
        }
    }

    private companion object {
        const val MAX_PORT = 65535
    }
}

class CardDetails(
    val holder: SensitiveText?,
    val number: SensitiveText?,
    val month: Int?,
    val year: Int?,
    val cvv: SensitiveText?,
    val pin: SensitiveText?,
    val issuer: SensitiveText?,
) {
    init {
        require(month == null || month in 1..12)
        require(year == null || year in 1..9999)
    }

    fun clear() {
        listOfNotNull(holder, number, cvv, pin, issuer).forEach(SensitiveText::clear)
    }

    override fun toString(): String = "CardDetails([REDACTED])"
}

class RecoveryCode(val value: SensitiveText, val usedAt: Instant?) {
    override fun toString(): String = "RecoveryCode([REDACTED])"
}
