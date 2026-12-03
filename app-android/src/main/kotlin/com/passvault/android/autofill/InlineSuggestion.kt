package com.passvault.android.autofill

import android.app.PendingIntent
import android.app.slice.Slice
import android.app.slice.SliceSpec
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.service.autofill.FillRequest
import android.service.autofill.InlinePresentation
import androidx.annotation.RequiresApi
import com.passvault.android.MainActivity

@RequiresApi(30)
@Suppress("DEPRECATION")
internal fun Context.inlineSuggestion(request: FillRequest, index: Int, title: String): InlinePresentation? {
    val inline = request.inlineSuggestionsRequest
    return inline?.let { buildInline(it, index, title) }
}

@RequiresApi(30)
@Suppress("DEPRECATION")
private fun Context.buildInline(
    inline: android.view.inputmethod.InlineSuggestionsRequest, index: Int, title: String,
): InlinePresentation? {
    val specs = inline.inlinePresentationSpecs
    if (index >= inline.maxSuggestionCount || specs.isEmpty()) return null
    val builder = Slice.Builder(Uri.parse("inline.slice"), SliceSpec("androidx.autofill.inline.ui.version:v1", 1))
    val attribution = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )
    builder.addText(title, null, listOf("inline_title"))
    builder.addAction(attribution, Slice.Builder(builder).addHints(listOf("inline_attribution")).build(), null)
    return InlinePresentation(builder.build(), specs[index.coerceAtMost(specs.lastIndex)], false)
}
