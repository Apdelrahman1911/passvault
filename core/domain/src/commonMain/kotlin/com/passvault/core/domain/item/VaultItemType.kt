package com.passvault.core.domain.item

/** Stable on-disk identifiers. Unknown IDs belong to opaque, read-only records. */
enum class VaultItemType(val wireId: Int) {
    LOGIN(1),
    CREDIT_CARD(2),
    DEBIT_CARD(3),
    SECURE_NOTE(4),
    IDENTITY(5),
    PASSPORT(6),
    DRIVERS_LICENSE(7),
    SSH_KEY(8),
    API_KEY(9),
    WIFI_CREDENTIAL(10),
    DATABASE_CREDENTIAL(11),
    SERVER_CREDENTIAL(12),
    LICENSE_KEY(13),
    RECOVERY_CODES(14),
    BANK_ACCOUNT(15),
    ENCRYPTED_FILE(16),
    CERTIFICATE(17),
    CUSTOM_TEMPLATE(18);

    companion object {
        fun fromWireId(id: Int): VaultItemType? = entries.firstOrNull { it.wireId == id }
    }
}
