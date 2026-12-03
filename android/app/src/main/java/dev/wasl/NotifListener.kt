package dev.wasl

import android.app.Notification
import android.app.NotificationManager
import android.media.AudioManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/** Mirrors the phone's notifications to the Mac. The system binds it once notification access is granted. */
class NotifListener : NotificationListenerService() {
    /** Title+text last sent per notification, to tell real changes from re-posts. */
    private val sent = HashMap<String, String>()
    /** Chat message count last seen per notification, for telling a new message from an edit on full silent. */
    private val lastMessages = HashMap<String, Int>()

    override fun onListenerConnected() {
        instance = this
        SyncService.instance?.send(snapshot())
    }

    override fun onListenerDisconnected() {
        instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) {
        val json = toJson(sbn) ?: return
        val content = json.getString("title") + "\n" + json.getString("text")
        val previous = sent.put(sbn.key, content)
        val alert = alerts(sbn, rankingMap, isNew = previous == null, changed = previous != content)
        lastMessages[sbn.key] = messages(sbn)
        json.put("t", "notif").put("alert", alert)
        SyncService.instance?.send(json)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        sent.remove(sbn.key)
        lastMessages.remove(sbn.key)
        SyncService.instance?.send(JSONObject().put("t", "notif_removed").put("id", sbn.key))
    }

    /**
     * Whether the Mac should banner for this post. A new notification alerts when its channel is loud enough
     * and Do Not Disturb lets it through (so a phone on silent still gets Mac banners). An update to one that's
     * already showing (battery levels, progress, Telegram re-posts) alerts only when the phone itself rang or
     * buzzed for it; on full silent, the phone can't tell us, so only a chat that gained a message counts.
     */
    private fun alerts(sbn: StatusBarNotification, rankingMap: RankingMap, isNew: Boolean, changed: Boolean): Boolean {
        val r = Ranking()
        if (!rankingMap.getRanking(sbn.key, r)) return isNew
        if (r.importance < NotificationManager.IMPORTANCE_DEFAULT || !r.matchesInterruptionFilter()) return false
        if (isNew) return true
        if (!changed || sbn.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0) return false
        // Android sets this just before telling listeners, so it's at or after postTime when this post made noise.
        if (r.lastAudiblyAlertedMillis >= sbn.postTime) return true
        val ringer = getSystemService(AudioManager::class.java).ringerMode
        return ringer == AudioManager.RINGER_MODE_SILENT && messages(sbn) > (lastMessages[sbn.key] ?: 0)
    }

    private fun messages(sbn: StatusBarNotification): Int =
        sbn.notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.size ?: 0

    /** Everything currently showing; the Mac uses it to catch up after (re)connecting. */
    fun snapshot(): JSONObject = JSONObject().put("t", "notifs")
        .put("items", JSONArray(runCatching { activeNotifications }.getOrNull().orEmpty().mapNotNull { sbn ->
            // Remember what's already showing, so later re-posts of it count as updates, not new.
            toJson(sbn)?.also {
                sent[sbn.key] = it.getString("title") + "\n" + it.getString("text")
                lastMessages[sbn.key] = messages(sbn)
            }
        }))

    private fun toJson(sbn: StatusBarNotification): JSONObject? {
        val n = sbn.notification
        // Skip ongoing (music, downloads), our own, and group summaries (their children carry the content).
        if (!sbn.isClearable || sbn.packageName == packageName || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val e = n.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return null
        val app = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        return JSONObject().put("id", sbn.key).put("app", app).put("title", title).put("text", text).put("time", sbn.postTime)
    }

    companion object {
        var instance: NotifListener? = null
    }
}
