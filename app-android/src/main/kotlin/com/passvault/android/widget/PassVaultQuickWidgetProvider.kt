package com.passvault.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.passvault.android.ShortcutActivity
import com.passvault.android.R
import com.passvault.core.domain.repository.VaultRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class PassVaultQuickWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        manager.updateAppWidget(appWidgetIds, views(context))
    }

    companion object {
        internal val clickActivity = ShortcutActivity::class.java

        private var badge = WidgetPresentationPolicy.LOCKED

        internal fun observe(context: Context, repository: VaultRepository, scope: CoroutineScope) {
            scope.launch(Dispatchers.Main.immediate) {
                try {
                    repository.getSessionState()
                        .map(WidgetPresentationPolicy::fromSession)
                        .distinctUntilChanged()
                        .catch { emit(WidgetPresentationPolicy.LOCKED) }
                        .collect { publish(context, it) }
                } finally {
                    publish(context, WidgetPresentationPolicy.LOCKED)
                }
            }
        }

        private fun publish(context: Context, state: WidgetPresentationPolicy) {
            badge = state
            val manager = AppWidgetManager.getInstance(context)
            val provider = ComponentName(context, PassVaultQuickWidgetProvider::class.java)
            if (manager.getAppWidgetIds(provider).isNotEmpty()) {
                manager.updateAppWidget(provider, views(context))
            }
        }

        private fun views(context: Context) = RemoteViews(context.packageName, R.layout.widget_passvault_quick).apply {
            val label = when (badge) {
                WidgetPresentationPolicy.LOCKED -> R.string.widget_locked
                WidgetPresentationPolicy.UNLOCKED -> R.string.widget_unlocked
            }
            setTextViewText(R.id.widget_status, context.getString(label))
            mapOf(
                R.id.widget_search to WidgetAction.ACTION_QUICK_SEARCH,
                R.id.widget_generator to WidgetAction.ACTION_QUICK_GENERATOR,
                R.id.widget_lock to WidgetAction.ACTION_LOCK_VAULT,
            ).forEach { (id, action) ->
                val intent = Intent(context, clickActivity)
                    .setAction(action.wireName)
                    .putExtra(WidgetAction.EXTRA, action.wireName)
                val click = PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE)
                setOnClickPendingIntent(id, click)
            }
        }
    }
}
