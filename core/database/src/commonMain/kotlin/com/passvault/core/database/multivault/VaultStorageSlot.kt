@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package com.passvault.core.database.multivault

import kotlin.uuid.Uuid

/** Only locally allocated slots are accepted by database path factories. */
class VaultStorageSlot private constructor(internal val directoryName: String?) {
    companion object {
        val Legacy = VaultStorageSlot(null)

        fun allocate(): VaultStorageSlot = restore(Uuid.random().toString())

        fun restore(localHandle: String): VaultStorageSlot {
            require(Uuid.parse(localHandle).toString() == localHandle)
            return VaultStorageSlot("vault-$localHandle")
        }
    }
}
