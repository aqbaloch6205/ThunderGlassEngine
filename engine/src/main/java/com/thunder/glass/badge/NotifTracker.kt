package com.thunder.glass.badge

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.thunder.glass.internal.call
import com.thunder.glass.internal.field
import java.util.concurrent.ConcurrentHashMap

/**
 * OEM style unread badge built from notifications, but sticky: a notification that the user swipes away (or clears all)
 * keeps counting. It stops counting when the app cancels it (chat read), the user taps it, or the user opens the app
 * from the launcher (onIconClick). The total per app is published through [BadgeStore] (persisted + live refresh).
 *
 * Per app: max( sum of normal notifications, number written in a group summary such as "25 new messages" ).
 */
internal object NotifTracker {

    private class Entry(val summary: Boolean, val value: Int)

    // "pkg|user" -> (sbn key -> entry)
    private val apps = ConcurrentHashMap<String, ConcurrentHashMap<String, Entry>>()

    private val msgRegex = Regex("(\\d{1,4})\\s*\\+?\\s*(?:new\\s+|unread\\s+)?(?:messages?|msgs?)", RegexOption.IGNORE_CASE)
    private val anyRegex = Regex("(\\d{1,4})\\s*\\+?\\s*(?:new\\s+|unread\\s+)?(?:chats?|conversations?)", RegexOption.IGNORE_CASE)

    // NotificationListenerService.REASON_* that mean "the user only swept it away": keep counting
    private val keepReasons = setOf(2 /*CANCEL*/, 3 /*CANCEL_ALL*/, 10 /*LISTENER_CANCEL*/, 11 /*LISTENER_CANCEL_ALL*/)

    private fun key(pkg: String, user: Int) = "$pkg|$user"

    private fun ignored(n: Notification) =
        n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE) != 0

    private fun perNotification(n: Notification): Int {
        if (n.number > 0) return n.number
        val msgs = n.extras?.getParcelableArray("android.messages")
        return if (msgs != null && msgs.size > 1) msgs.size else 1
    }

    private fun parseSummary(n: Notification): Int {
        val e = n.extras ?: return 0
        val texts = listOf("android.text", "android.title", "android.summaryText", "android.bigText", "android.subText")
            .mapNotNull { e.getCharSequence(it)?.toString() }
        for (t in texts) msgRegex.find(t)?.let { return it.groupValues[1].toIntOrNull() ?: 0 }
        for (t in texts) anyRegex.find(t)?.let { return it.groupValues[1].toIntOrNull() ?: 0 }
        return 0
    }

    private fun put(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        if (ignored(n)) return
        val isSummary = n.flags and Notification.FLAG_GROUP_SUMMARY != 0
        val v = if (isSummary) parseSummary(n) else perNotification(n)
        apps.getOrPut(key(sbn.packageName, sbn.user.hashCode())) { ConcurrentHashMap() }[sbn.key] = Entry(isSummary, v)
    }

    private fun total(k: String): Int {
        val m = apps[k] ?: return 0
        var sum = 0
        var summary = 0
        for (e in m.values) if (e.summary) summary = maxOf(summary, e.value) else sum += e.value
        return maxOf(sum, summary)
    }

    private fun publish(ctx: Context, pkg: String, user: Int) {
        BadgeStore.set(ctx, pkg, user, total(key(pkg, user)))
    }

    /** Listener connected: seed from what is in the shade (only ever raises a count, never lowers a sticky one). */
    fun onConnected(service: NotificationListenerService) {
        val list = try { service.activeNotifications } catch (_: Throwable) { null } ?: return
        for (sbn in list) put(sbn)
        val done = HashSet<String>()
        for (sbn in list) {
            val u = sbn.user.hashCode()
            val k = key(sbn.packageName, u)
            if (!done.add(k)) continue
            val have = BadgeStore.get(service, sbn.packageName, u) ?: 0
            if (total(k) > have) publish(service, sbn.packageName, u)
        }
    }

    fun onPosted(ctx: Context, sbn: StatusBarNotification) {
        put(sbn)
        publish(ctx, sbn.packageName, sbn.user.hashCode())
    }

    fun onRemoved(ctx: Context, sbn: StatusBarNotification, reason: Int) {
        if (reason in keepReasons) return
        val k = key(sbn.packageName, sbn.user.hashCode())
        val m = apps[k] ?: return
        if (m.remove(sbn.key) == null) return
        publish(ctx, sbn.packageName, sbn.user.hashCode())
    }

    /** The user opened the app from the launcher: it counts as read. */
    fun clear(ctx: Context, pkg: String, user: Int) {
        apps.remove(key(pkg, user))
        if ((BadgeStore.get(ctx, pkg, user) ?: 0) != 0) BadgeStore.set(ctx, pkg, user, 0)
    }

    /** BubbleTextView.performClick: [view] is the tapped icon. */
    fun onIconClick(view: android.view.View) {
        val info = view.call("getTag") ?: return
        if (info.field("itemType") != 0) return
        val pkg = (info.call("getTargetComponent") as? android.content.ComponentName)?.packageName ?: return
        val user = (info.field("user") as? android.os.UserHandle)?.hashCode() ?: return
        clear(view.context, pkg, user)
    }
}
