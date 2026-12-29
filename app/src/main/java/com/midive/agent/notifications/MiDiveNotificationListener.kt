package com.midive.agent.notifications

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.midive.agent.accessibility.ExecutionResult

data class NotificationItem(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val postTimeMs: Long,
    val canReply: Boolean,
    val replyAction: Notification.Action? = null
)

/**
 * Opt-in NotificationListenerService for reading, replying to, and dismissing
 * notifications cleanly. Notification content is treated strictly as untrusted data.
 */
class MiDiveNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        instance = null
        super.onListenerDisconnected()
    }

    fun listActive(limit: Int = 12, appFilter: String = ""): List<NotificationItem> {
        val filter = appFilter.trim().lowercase()
        val pm = packageManager
        val active = runCatching { activeNotifications }.getOrNull().orEmpty()
        return active
            .asSequence()
            .filter { sbn ->
                sbn.packageName != packageName &&
                    !sbn.isOngoing &&
                    (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0
            }
            .map { sbn -> toItem(sbn, pm) }
            .filter { item ->
                (item.title.isNotBlank() || item.text.isNotBlank()) &&
                    (filter.isEmpty() || item.appLabel.lowercase().contains(filter) || item.packageName.lowercase().contains(filter))
            }
            .sortedByDescending { it.postTimeMs }
            .take(limit.coerceIn(1, 25))
            .toList()
    }

    fun reply(keyOrApp: String, message: String): ExecutionResult {
        val match = findMatching(keyOrApp)
            ?: return ExecutionResult(false, "Notification not found for \"$keyOrApp\"", method = "notif_reply")
        val action = match.replyAction
            ?: return ExecutionResult(false, "${match.appLabel} notification does not support quick reply", method = "notif_reply")
        val remoteInput = action.remoteInputs?.firstOrNull()
            ?: return ExecutionResult(false, "No reply input on notification", method = "notif_reply")

        return runCatching {
            val intent = Intent()
            val bundle = Bundle().apply {
                putCharSequence(remoteInput.resultKey, message)
            }
            RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, bundle)
            action.actionIntent.send(this, 0, intent)
            ExecutionResult(true, "Replied to ${match.title.ifBlank { match.appLabel }}", method = "notif_reply")
        }.getOrElse { err ->
            val msg = if (err is PendingIntent.CanceledException) "Notification expired" else "Reply failed"
            ExecutionResult(false, msg, method = "notif_reply")
        }
    }

    fun dismiss(keyOrApp: String): ExecutionResult {
        val match = findMatching(keyOrApp)
            ?: return ExecutionResult(false, "Notification not found for \"$keyOrApp\"", method = "notif_dismiss")
        return runCatching {
            cancelNotification(match.key)
            ExecutionResult(true, "Dismissed notification from ${match.appLabel}", method = "notif_dismiss")
        }.getOrElse {
            ExecutionResult(false, "Could not dismiss notification", method = "notif_dismiss")
        }
    }

    private fun findMatching(query: String): NotificationItem? {
        val items = listActive(limit = 25)
        val q = query.trim().lowercase()
        return items.firstOrNull { it.key == query }
            ?: items.firstOrNull { it.title.equals(query, true) || it.appLabel.equals(query, true) }
            ?: items.firstOrNull { it.title.lowercase().contains(q) || it.appLabel.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
    }

    private fun toItem(sbn: StatusBarNotification, pm: android.content.pm.PackageManager): NotificationItem {
        val extras = sbn.notification.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty().take(80)
        val text = (extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras?.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.trim().orEmpty().take(180)
        val appLabel = runCatching {
            val ai = pm.getApplicationInfo(sbn.packageName, 0)
            pm.getApplicationLabel(ai).toString()
        }.getOrDefault(sbn.packageName.substringAfterLast('.'))
        val replyAction = sbn.notification.actions?.firstOrNull { a ->
            !a.remoteInputs.isNullOrEmpty() && a.actionIntent != null
        }
        return NotificationItem(
            key = sbn.key,
            packageName = sbn.packageName,
            appLabel = appLabel,
            title = title,
            text = text,
            postTimeMs = sbn.postTime,
            canReply = replyAction != null,
            replyAction = replyAction
        )
    }

    companion object {
        @Volatile
        var instance: MiDiveNotificationListener? = null
            private set
    }
}
