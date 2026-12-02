package com.passvault.core.domain.item

import com.passvault.core.domain.model.CustomField
import com.passvault.core.domain.model.CustomFieldId
import com.passvault.core.domain.model.SensitiveText
import com.passvault.core.domain.model.UrlValue

enum class TemplateFieldKind { TEXT, SECRET, DATE, INTEGER, URL, BOOLEAN }

class TemplateFieldDefinition(
    val id: String,
    val label: SensitiveText,
    val kind: TemplateFieldKind,
    val hidden: Boolean,
    val required: Boolean,
) {
    override fun toString(): String = "TemplateFieldDefinition([REDACTED])"
}

data class ItemTemplate(
    val id: String,
    val revision: String,
    val name: SensitiveText,
    val baseType: VaultItemType,
    val fields: List<TemplateFieldDefinition>,
    val createdAt: Long,
    val updatedAt: Long,
) {
    init {
        require(fields.map { it.id }.distinct().size == fields.size)
    }

    fun instantiate() = ItemPayload.CustomTemplate(id, revision)

    /** Values stay textual, including leading zeroes in integer identifiers. */
    fun instantiateFields(values: Map<String, SensitiveText>): List<CustomField> {
        require(values.keys.all { id -> fields.any { it.id == id } })
        return fields.mapNotNull { spec ->
            val value = values[spec.id]
            require(!spec.required || value?.isNotEmpty() == true) { "Required template field is missing" }
            value?.let {
                require(validValue(spec.kind, it)) { "Invalid template field" }
                CustomField(
                    CustomFieldId(spec.id), spec.label.toStringUnsafe(), it,
                    spec.hidden || spec.kind == TemplateFieldKind.SECRET,
                )
            }
        }
    }

    private fun validValue(kind: TemplateFieldKind, value: SensitiveText): Boolean {
        if (value.isEmpty()) return true
        return when (kind) {
            TemplateFieldKind.TEXT, TemplateFieldKind.SECRET -> value.hasWellFormedUnicode()
            TemplateFieldKind.INTEGER -> value.withExposed { chars ->
                val start = if (chars.first() == '-') 1 else 0
                chars.size > start && (start until chars.size).all { chars[it] in '0'..'9' }
            }
            TemplateFieldKind.URL -> UrlValue(value.toStringUnsafe()).host() != null
            TemplateFieldKind.BOOLEAN -> value.toStringUnsafe() in setOf("true", "false")
            TemplateFieldKind.DATE -> value.toStringUnsafe().let { date ->
                date.length == 10 && runCatching { kotlin.time.Instant.parse(date + "T00:00:00Z") }.isSuccess
            }
        }
    }

    override fun toString(): String = "ItemTemplate([REDACTED])"
}
