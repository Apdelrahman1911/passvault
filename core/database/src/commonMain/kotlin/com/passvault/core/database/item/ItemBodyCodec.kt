// Each branch is the fixed wire field order of one mandatory item type.
@file:Suppress("LongMethod", "CyclomaticComplexMethod")

package com.passvault.core.database.item

import com.passvault.core.domain.item.CardDetails
import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.RecoveryCode
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.AttachmentId
import com.passvault.core.domain.model.CredentialId
import com.passvault.core.domain.model.TotpAlgorithm
import com.passvault.core.domain.model.TotpConfiguration
import kotlin.time.Instant

internal fun ItemWriter.writeBody(value: ItemPayload) {
    when (value) {
        is ItemPayload.Login -> {
            array(5)
            optional(value.username, ::secret)
            optional(value.email, ::secret)
            optional(value.password, ::secret)
            list(value.urls, ::secret)
            optional(value.otp, ::otp)
        }
        is ItemPayload.CreditCard -> {
            array(1)
            card(value.card)
        }
        is ItemPayload.DebitCard -> {
            array(1)
            card(value.card)
        }
        is ItemPayload.SecureNote -> {
            array(1)
            secret(value.text)
        }
        is ItemPayload.Identity -> {
            array(5)
            optional(value.fullName, ::secret)
            optional(value.address, ::secret)
            optional(value.email, ::secret)
            optional(value.phone, ::secret)
            optional(value.nationalId, ::secret)
        }
        is ItemPayload.Passport -> {
            array(5)
            optional(value.holder, ::secret)
            optional(value.number, ::secret)
            optional(value.country, ::secret)
            optional(value.issued, ::secret)
            optional(value.birthDate, ::secret)
        }
        is ItemPayload.DriversLicense -> {
            array(4)
            optional(value.holder, ::secret)
            optional(value.number, ::secret)
            optional(value.jurisdiction, ::secret)
            list(value.classes, ::secret)
        }
        is ItemPayload.SshKey -> {
            array(4)
            optional(value.publicKey, ::secret)
            optional(value.privateKey, ::secret)
            optional(value.hardwareRef, ::secret)
            optional(value.passphrase, ::secret)
        }
        is ItemPayload.ApiKey -> {
            array(4)
            optional(value.service, ::secret)
            optional(value.key, ::secret)
            optional(value.endpoint, ::secret)
            list(value.scopes, ::secret)
        }
        is ItemPayload.WiFiCredential -> {
            array(5)
            optional(value.ssid, ::secret)
            optional(value.security, ::secret)
            optional(value.identity, ::secret)
            optional(value.password, ::secret)
            optional(value.hidden, ::bool)
        }
        is ItemPayload.DatabaseCredential -> {
            array(7)
            optional(value.engine, ::secret)
            optional(value.host, ::secret)
            optional(value.port, ::int)
            optional(value.database, ::secret)
            optional(value.user, ::secret)
            optional(value.password, ::secret)
            optional(value.uri, ::secret)
        }
        is ItemPayload.ServerCredential -> {
            array(6)
            optional(value.host, ::secret)
            optional(value.port, ::int)
            optional(value.protocol, ::secret)
            optional(value.user, ::secret)
            optional(value.password, ::secret)
            optional(value.sshItem, ::credentialId)
        }
        is ItemPayload.LicenseKey -> {
            array(4)
            optional(value.product, ::secret)
            optional(value.license, ::secret)
            optional(value.owner, ::secret)
            optional(value.seats, ::int)
        }
        is ItemPayload.RecoveryCodes -> {
            array(2)
            optional(value.service, ::secret)
            list(value.codes, ::code)
        }
        is ItemPayload.BankAccount -> {
            array(6)
            optional(value.holder, ::secret)
            optional(value.bank, ::secret)
            optional(value.account, ::secret)
            optional(value.routing, ::secret)
            optional(value.iban, ::secret)
            optional(value.bic, ::secret)
        }
        is ItemPayload.EncryptedFile -> {
            array(1)
            list(value.files, ::attachmentId)
        }
        is ItemPayload.Certificate -> {
            array(5)
            optional(value.chainPem, ::secret)
            optional(value.privatePem, ::secret)
            optional(value.hardwareRef, ::secret)
            optional(value.issuer, ::secret)
            optional(value.serial, ::secret)
        }
        is ItemPayload.CustomTemplate -> {
            array(2)
            text(value.templateId)
            text(value.templateRevision)
        }
    }
}

internal fun ItemReader.readBody(type: VaultItemType): ItemPayload = when (type) {
    VaultItemType.LOGIN -> {
        array(5)
        ItemPayload.Login(
            username = optional(::secret),
            email = optional(::secret),
            password = optional(::secret),
            urls = list(::secret),
            otp = optional(::otp),
        )
    }
    VaultItemType.CREDIT_CARD -> {
        array(1)
        ItemPayload.CreditCard(
            card = card(),
        )
    }
    VaultItemType.DEBIT_CARD -> {
        array(1)
        ItemPayload.DebitCard(
            card = card(),
        )
    }
    VaultItemType.SECURE_NOTE -> {
        array(1)
        ItemPayload.SecureNote(
            text = secret(),
        )
    }
    VaultItemType.IDENTITY -> {
        array(5)
        ItemPayload.Identity(
            fullName = optional(::secret),
            address = optional(::secret),
            email = optional(::secret),
            phone = optional(::secret),
            nationalId = optional(::secret),
        )
    }
    VaultItemType.PASSPORT -> {
        array(5)
        ItemPayload.Passport(
            holder = optional(::secret),
            number = optional(::secret),
            country = optional(::secret),
            issued = optional(::secret),
            birthDate = optional(::secret),
        )
    }
    VaultItemType.DRIVERS_LICENSE -> {
        array(4)
        ItemPayload.DriversLicense(
            holder = optional(::secret),
            number = optional(::secret),
            jurisdiction = optional(::secret),
            classes = list(::secret),
        )
    }
    VaultItemType.SSH_KEY -> {
        array(4)
        ItemPayload.SshKey(
            publicKey = optional(::secret),
            privateKey = optional(::secret),
            hardwareRef = optional(::secret),
            passphrase = optional(::secret),
        )
    }
    VaultItemType.API_KEY -> {
        array(4)
        ItemPayload.ApiKey(
            service = optional(::secret),
            key = optional(::secret),
            endpoint = optional(::secret),
            scopes = list(::secret),
        )
    }
    VaultItemType.WIFI_CREDENTIAL -> {
        array(5)
        ItemPayload.WiFiCredential(
            ssid = optional(::secret),
            security = optional(::secret),
            identity = optional(::secret),
            password = optional(::secret),
            hidden = optional(::bool),
        )
    }
    VaultItemType.DATABASE_CREDENTIAL -> {
        array(7)
        ItemPayload.DatabaseCredential(
            engine = optional(::secret),
            host = optional(::secret),
            port = optional(::int),
            database = optional(::secret),
            user = optional(::secret),
            password = optional(::secret),
            uri = optional(::secret),
        )
    }
    VaultItemType.SERVER_CREDENTIAL -> {
        array(6)
        ItemPayload.ServerCredential(
            host = optional(::secret),
            port = optional(::int),
            protocol = optional(::secret),
            user = optional(::secret),
            password = optional(::secret),
            sshItem = optional(::credentialId),
        )
    }
    VaultItemType.LICENSE_KEY -> {
        array(4)
        ItemPayload.LicenseKey(
            product = optional(::secret),
            license = optional(::secret),
            owner = optional(::secret),
            seats = optional(::int),
        )
    }
    VaultItemType.RECOVERY_CODES -> {
        array(2)
        ItemPayload.RecoveryCodes(
            service = optional(::secret),
            codes = list(::code),
        )
    }
    VaultItemType.BANK_ACCOUNT -> {
        array(6)
        ItemPayload.BankAccount(
            holder = optional(::secret),
            bank = optional(::secret),
            account = optional(::secret),
            routing = optional(::secret),
            iban = optional(::secret),
            bic = optional(::secret),
        )
    }
    VaultItemType.ENCRYPTED_FILE -> {
        array(1)
        ItemPayload.EncryptedFile(
            files = list(::attachmentId),
        )
    }
    VaultItemType.CERTIFICATE -> {
        array(5)
        ItemPayload.Certificate(
            chainPem = optional(::secret),
            privatePem = optional(::secret),
            hardwareRef = optional(::secret),
            issuer = optional(::secret),
            serial = optional(::secret),
        )
    }
    VaultItemType.CUSTOM_TEMPLATE -> {
        array(2)
        ItemPayload.CustomTemplate(
            templateId = text(),
            templateRevision = text(),
        )
    }
}

private fun ItemWriter.int(value: Int) = integer(value.toLong())
private fun ItemWriter.credentialId(value: CredentialId) = text(value.value)
private fun ItemReader.credentialId() = CredentialId(text())
private fun ItemWriter.attachmentId(value: AttachmentId) = text(value.value)
private fun ItemReader.attachmentId() = AttachmentId(text())

private fun ItemWriter.otp(value: TotpConfiguration) {
    array(6)
    secret(value.secret)
    optional(value.issuer, ::text)
    optional(value.accountName, ::text)
    text(value.algorithm.name)
    int(value.digits)
    int(value.periodSeconds)
}

private fun ItemReader.otp(): TotpConfiguration {
    array(6)
    return TotpConfiguration(secret(), optional(::text), optional(::text), TotpAlgorithm.valueOf(text()), int(), int())
}

private fun ItemWriter.card(value: CardDetails) {
    array(7)
    optional(value.holder, ::secret)
    optional(value.number, ::secret)
    optional(value.month, ::int)
    optional(value.year, ::int)
    optional(value.cvv, ::secret)
    optional(value.pin, ::secret)
    optional(value.issuer, ::secret)
}

private fun ItemReader.card(): CardDetails {
    array(7)
    return CardDetails(
        optional(::secret), optional(::secret), optional(::int), optional(::int),
        optional(::secret), optional(::secret), optional(::secret),
    )
}

private fun ItemWriter.code(value: RecoveryCode) {
    array(2)
    secret(value.value)
    optional(value.usedAt) { integer(it.toEpochMilliseconds()) }
}

private fun ItemReader.code(): RecoveryCode {
    array(2)
    return RecoveryCode(secret(), optional { Instant.fromEpochMilliseconds(integer()) })
}
