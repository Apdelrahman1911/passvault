package com.passvault.android.autofill

import android.app.assist.AssistStructure
import android.os.Build
import android.text.InputType
import android.view.View
import android.view.autofill.AutofillId
import androidx.annotation.RequiresApi

internal enum class FieldRole { USERNAME, EMAIL, CURRENT_PASSWORD, NEW_PASSWORD, CONFIRM_PASSWORD, OTP }

internal data class ParsedForm(
    val fields: Map<FieldRole, AutofillId>,
    val origins: Set<String>,
    val topLevelOrigin: String?,
) {
    override fun toString() = "ParsedForm([redacted])"
}

@RequiresApi(26)
internal object StructureParser {
    private const val MAX_DEPTH = 32
    private const val MAX_NODES = 4096
    private val roles = mapOf(
        "username" to FieldRole.USERNAME, "newusername" to FieldRole.USERNAME,
        "email" to FieldRole.EMAIL, "emailaddress" to FieldRole.EMAIL,
        "password" to FieldRole.CURRENT_PASSWORD, "current-password" to FieldRole.CURRENT_PASSWORD,
        "newpassword" to FieldRole.NEW_PASSWORD, "new-password" to FieldRole.NEW_PASSWORD,
        "confirmpassword" to FieldRole.CONFIRM_PASSWORD, "confirm-password" to FieldRole.CONFIRM_PASSWORD,
        "one-time-code" to FieldRole.OTP, "totp" to FieldRole.OTP,
    )

    fun parse(
        structure: AssistStructure,
        onField: (FieldRole, AssistStructure.ViewNode) -> Unit = { _, _ -> },
    ): ParsedForm? {
        if (structure.windowNodeCount != 1) return null
        return try {
            parseWindow(structure.getWindowNodeAt(0).rootViewNode, onField)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private data class Position(val node: AssistStructure.ViewNode, val depth: Int, val insideDocument: Boolean) {
        override fun toString() = "Position([redacted])"
    }

    private fun parseWindow(
        root: AssistStructure.ViewNode,
        onField: (FieldRole, AssistStructure.ViewNode) -> Unit,
    ): ParsedForm? {
        val fields = mutableMapOf<FieldRole, AutofillId>()
        val origins = mutableSetOf<String>()
        val fieldOrigins = mutableSetOf<String?>()
        val pending = ArrayDeque<Position>()
        pending.add(Position(root, 0, false))
        var seen = 0
        val document = DocumentState(root)
        while (pending.isNotEmpty()) {
            val (node, depth, insideDocument) = pending.removeLast()
            checkBounds(depth, ++seen, pending.size, node.childCount)
            val (origin, startsDocument) = document.observe(node, insideDocument)
            if (origin != null) origins.add(origin)
            require(origins.size <= 1)
            val importance = importance(node)
            val attributes = attributes(node)
            if (subtreeVisible(node, attributes) && importance != View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS) {
                enqueueChildren(pending, node, depth, insideDocument || startsDocument, importance)
                val role = fieldRole(node, importance, attributes)
                if (role != null) {
                    onField(addField(fields, role, requireNotNull(node.autofillId)), node)
                    require(origin == null || insideDocument)
                    fieldOrigins.add(origin)
                }
            }
        }
        require(!document.hasWebContent || document.topLevelOrigin != null)
        require(FieldRole.CONFIRM_PASSWORD !in fields || FieldRole.NEW_PASSWORD in fields)
        require(fieldOrigins.size <= 1 && fieldOrigins.filterNotNull().toSet() == origins)
        return ParsedForm(fields, fieldOrigins.filterNotNull().toSet(), document.topLevelOrigin)
            .takeIf { fields.isNotEmpty() }
    }

    private class DocumentState(private val root: AssistStructure.ViewNode) {
        private var forms = 0
        var topLevelOrigin: String? = null
            private set
        var hasWebContent = false
            private set

        fun observe(node: AssistStructure.ViewNode, insideDocument: Boolean): Pair<String?, Boolean> {
            val tag = node.htmlInfo?.tag?.lowercase()
            if (tag != null || node.className == "android.webkit.WebView") hasWebContent = true
            require(tag !in setOf("iframe", "frame"))
            if (tag == "form") require(++forms == 1)
            val origin = reportedOrigin(node)
            val isDocument = !insideDocument && isDocumentNode(node, tag)
            val startsDocument = isDocument && origin != null
            if (!insideDocument && (node.className == "android.webkit.WebView" || tag != null)) {
                require(startsDocument)
            }
            if (startsDocument) {
                require(topLevelOrigin == null)
                topLevelOrigin = origin
            }
            return origin to startsDocument
        }

        private fun isDocumentNode(node: AssistStructure.ViewNode, tag: String?): Boolean {
            if (node.autofillType == View.AUTOFILL_TYPE_TEXT || (tag != null && tag != "html")) return false
            return node === root || node.className == "android.webkit.WebView"
        }
    }

    private fun enqueueChildren(
        pending: ArrayDeque<Position>,
        node: AssistStructure.ViewNode,
        depth: Int,
        insideDocument: Boolean,
        importance: Int,
    ) {
        if (importance != View.IMPORTANT_FOR_AUTOFILL_YES_EXCLUDE_DESCENDANTS) {
            for (i in node.childCount - 1 downTo 0) pending.add(Position(node.getChildAt(i), depth + 1, insideDocument))
        }
    }

    internal fun checkBounds(depth: Int, seen: Int, pending: Int, children: Int) {
        require(depth <= MAX_DEPTH && seen <= MAX_NODES)
        require(children in 0..(MAX_NODES - seen - pending))
    }

    internal fun <T> addField(fields: MutableMap<FieldRole, T>, role: FieldRole, id: T): FieldRole {
        val next = if (role == FieldRole.NEW_PASSWORD && role in fields) FieldRole.CONFIRM_PASSWORD else role
        require(next !in fields && id !in fields.values)
        fields[next] = id
        return next
    }

    private fun reportedOrigin(node: AssistStructure.ViewNode): String? {
        val authority = node.webDomain ?: return null
        require(Build.VERSION.SDK_INT >= 28 && node.webScheme == "https")
        return requireNotNull(AndroidTargetVerifier.canonicalOrigin("https://$authority"))
    }

    private fun subtreeVisible(node: AssistStructure.ViewNode, attrs: Map<String, String>): Boolean {
        val visible = node.visibility == View.VISIBLE && node.alpha > 0f
        val excluded = attrs.keys.any { it in excludedAttributes } || attrs["autocomplete"] == "off"
        return visible && node.isEnabled && !node.isAssistBlocked && !excluded
    }

    private val excludedAttributes = setOf("readonly", "disabled", "hidden")

    private fun attributes(node: AssistStructure.ViewNode): Map<String, String> {
        val attributes = node.htmlInfo?.attributes.orEmpty()
        require(attributes.size <= 128)
        val parsed = attributes.associate {
            require(it.first.length <= 128 && it.second.length <= 4096)
            it.first.lowercase() to it.second.lowercase()
        }
        require(parsed.size == attributes.size)
        return parsed
    }

    private fun importance(node: AssistStructure.ViewNode) =
        if (Build.VERSION.SDK_INT >= 28) node.importantForAutofill else View.IMPORTANT_FOR_AUTOFILL_AUTO

    private fun fieldRole(node: AssistStructure.ViewNode, importance: Int, attrs: Map<String, String>): FieldRole? {
        if (importance == View.IMPORTANT_FOR_AUTOFILL_NO || node.autofillType != View.AUTOFILL_TYPE_TEXT) return null
        require(node.autofillHints.orEmpty().size <= 32)
        val hints = node.autofillHints.orEmpty().map { it.lowercase() } + attrs["autocomplete"].orEmpty().split(' ')
        return classify(attrs, hints, node.inputType)
    }

    internal fun classify(attrs: Map<String, String>, hints: List<String>, input: Int): FieldRole? {
        val excluded = attrs.keys.any { it in excludedAttributes } || attrs["type"] == "hidden"
        if (excluded || "off" in hints || hints.any { "sms" in it }) return null
        val explicit = hints.mapNotNull(roles::get).distinct()
        require(explicit.size <= 1)
        return explicit.firstOrNull() ?: when (attrs["type"]) {
            "email" -> FieldRole.EMAIL
            "password" -> FieldRole.CURRENT_PASSWORD
            else -> inputRole(input)
        }
    }

    private fun inputRole(input: Int): FieldRole? {
        if ((input and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return null
        return when (input and InputType.TYPE_MASK_VARIATION) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> FieldRole.CURRENT_PASSWORD
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> FieldRole.EMAIL
            else -> null
        }
    }
}
