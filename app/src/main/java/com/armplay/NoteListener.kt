package com.armplay

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.Canvas
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Mini notifications: while you're playing, a new notification shows as a tiny pill in the top-right corner (the app,
 * and one line) instead of a full banner over the game. Needs Notification access (Settings > Phone > Mini notifications).
 * Nothing is kept or sent anywhere: it's only shown, then forgotten.
 */
class NoteListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        Prefs.init(this)
        if (!Prefs.miniNotes || Sessions.liveId() == null) return               // only while a game is going
        if (n.packageName == packageName || n.isOngoing || !n.isClearable) return
        val nt = n.notification
        if ((nt.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (nt.category == Notification.CATEGORY_PROGRESS || nt.category == Notification.CATEGORY_TRANSPORT) return   // downloads, music controls
        val ex = nt.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return
        val pm = packageManager
        val app = try { pm.getApplicationLabel(pm.getApplicationInfo(n.packageName, 0)).toString() } catch (_: Exception) { n.packageName }
        val icon = try {
            val d = pm.getApplicationIcon(n.packageName); val b = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888)
            val c = Canvas(b); d.setBounds(0, 0, 72, 72); d.draw(c); b
        } catch (_: Exception) { null }
        val line = if (title.isNotEmpty() && text.isNotEmpty()) "$title: $text" else title + text
        HomeButtonService.instance?.miniNote(app, line.replace('\n', ' '), icon)
    }
}
