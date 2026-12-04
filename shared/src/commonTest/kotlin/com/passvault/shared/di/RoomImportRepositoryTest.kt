package com.passvault.shared.di

import com.passvault.core.domain.item.ItemPayload
import com.passvault.core.domain.item.VaultItemType
import com.passvault.core.domain.model.TagId
import com.passvault.core.interchange.StoredItem
import com.passvault.core.interchange.model.InterchangeAttachment
import com.passvault.core.interchange.model.InterchangeCustomField
import com.passvault.core.interchange.model.InterchangeItem
import com.passvault.core.otp.StandardTotpService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class RoomImportRepositoryTest {
    @Test
    fun everyTypedKindIsAdmitted() {
        val otp = StandardTotpService()
        for (type in VaultItemType.entries) {
            val received = StoredItem("local", InterchangeItem("Test title", type.importType())).toVaultItem(otp, null)
            try {
                assertEquals(type, received.body.type)
            } finally {
                received.clearSensitiveValues()
            }
        }
    }

    @Test
    fun preservesPayloadFieldAndExistingTagOnCreate() {
        val source = InterchangeItem(
            "Example credit card", VaultItemType.CREDIT_CARD.importType(),
            metadata = buildJsonObject {
                put(PAYLOAD_METADATA, buildJsonObject { put("number", "0001"); put("pin", "0019") })
            },
            tags = listOf(" Example "),
            expiresAt = 24,
            customFields = listOf(InterchangeCustomField("Private", "secret", hidden = true)),
        )
        val tag = TagId("destination-tag")
        val item = StoredItem("destination-item", source).toVaultItem(
            StandardTotpService(), null, mapOf("example" to tag),
        )
        try {
            val card = assertIs<ItemPayload.CreditCard>(item.body).card
            assertEquals("0001", card.number?.toStringUnsafe())
            assertEquals("0019", card.pin?.toStringUnsafe())
            assertEquals(setOf(tag), item.tags)
            assertEquals(24L, item.expiresAt)
            assertEquals("Private", item.fields.single().name)
            val exported = item.exportItem(null).metadata.getValue(PAYLOAD_METADATA).jsonObject
            assertEquals("0001", exported.getValue("number").jsonPrimitive.content)
            assertEquals("0019", exported.getValue("pin").jsonPrimitive.content)
        } finally {
            item.clearSensitiveValues()
        }
    }

    @Test
    fun attachmentImportFailsBeforeItCanDiscardContent() {
        val input = InterchangeItem("Photo", attachments = listOf(InterchangeAttachment("a.png", "AAA=")))
        assertFailsWith<IllegalArgumentException> {
            StoredItem("local", input).toVaultItem(StandardTotpService(), null)
        }
    }
}
